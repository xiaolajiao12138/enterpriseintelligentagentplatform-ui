from datetime import datetime, timezone
from hashlib import md5
import json
from time import time_ns
from urllib.parse import urlsplit

import httpx

from service.external_identity import invalid_response, parse_identity, parse_subject, parse_verified_ticket
from service.local_session import SessionError


def uses_cookie(config):
    return config['code'] == 'investment' and urlsplit(config['verify_url']).path.endswith('/rest/getTokenCode')


def origin(url):
    parsed = urlsplit(url)
    if parsed.scheme not in ('http', 'https') or not parsed.hostname or parsed.username is not None or parsed.fragment:
        raise SessionError(400, 'AUTH_VERIFY_URL_INVALID', '投资票据校验地址必须与已配置的 GIMS 地址同源')
    return parsed.scheme, parsed.hostname, parsed.port or (443 if parsed.scheme == 'https' else 80)


class InvestmentAuth:
    """投资专属协议，凭证仅从显式注入提供者读取。"""

    def __init__(self, base_url, credentials):
        self.base_url, self.credentials = base_url, credentials

    def __call__(self, config, request_id, ticket):
        target = config['verify_url']
        if not self.base_url or self.credentials is None:
            raise SessionError(503, 'AUTH_CREDENTIAL_UNAVAILABLE', 'GIMS 现有接口鉴权尚未配置')
        if origin(self.base_url) != origin(target):
            raise SessionError(400, 'AUTH_VERIFY_URL_INVALID', '投资票据校验地址必须与已配置的 GIMS 地址同源')
        ak, sk = self.credentials()
        if any(not isinstance(value, str) or not value.strip() or '\r' in value or '\n' in value for value in (ak, sk)):
            raise SessionError(503, 'AUTH_CREDENTIAL_UNAVAILABLE', 'GIMS 现有接口鉴权尚未配置')
        timestamp = str(time_ns() // 1_000_000)
        instant = datetime.now(timezone.utc).isoformat().replace('+00:00', 'Z')
        headers = {'Accept': 'application/json', 'X-Request-Id': request_id, 'X-Protocol-Version': '1', 'X-Timestamp': instant,
                   'ak': ak, 'timestamp': timestamp, 'signature': md5((ak + sk + timestamp).encode()).hexdigest()}
        cookie = uses_cookie(config)
        if cookie:
            cookies = '; '.join(part for raw in ticket.split(';') if (part := raw.strip()) and not part.startswith('NP_SESSION='))
            if not cookies:
                raise SessionError(401, 'AUTH_TICKET_INVALID', '缺少投资登录 Cookie，请先登录投资系统')
            headers['Cookie'] = cookies
            body = None
        else:
            body = {'schemaVersion': '1', 'ticket': ticket, 'audience': 'agent-platform',
                    'entryCode': config['entry'], 'requestId': request_id, 'requestedAt': instant}
        try:
            with httpx.Client(timeout=config['timeout_seconds'], follow_redirects=False, trust_env=False) as client:
                with client.stream('GET' if cookie else 'POST', target, headers=headers, json=body) as response:
                    if not response.is_success:
                        raise SessionError(502, 'AUTH_UPSTREAM_UNAVAILABLE', '业务系统认证接口返回失败状态')
                    data = bytearray()
                    for chunk in response.iter_bytes():
                        data.extend(chunk)
                        if len(data) > 256 * 1024:
                            raise SessionError(502, 'AUTH_UPSTREAM_UNAVAILABLE', '业务系统认证接口不可用或超时')
        except (httpx.RequestError, ValueError):
            raise SessionError(502, 'AUTH_UPSTREAM_UNAVAILABLE', '业务系统认证接口不可用或超时') from None
        if not data:
            raise SessionError(502, 'AUTH_RESPONSE_INVALID', '业务系统认证接口返回空响应')
        try:
            payload = json.loads(data)
        except ValueError:
            raise SessionError(502, 'AUTH_UPSTREAM_UNAVAILABLE', '业务系统认证接口不可用或超时') from None
        if not isinstance(payload, dict):
            raise SessionError(502, 'AUTH_RESPONSE_INVALID', '业务系统认证响应必须为JSON对象')
        return self.parse_cookie(payload) if cookie else parse_verified_ticket(payload)

    @staticmethod
    def parse_cookie(payload):
        code = payload.get('code')
        if type(code) not in (int, float):
            raise invalid_response()
        if int(code) != 200:
            raise SessionError(401, 'AUTH_TICKET_INVALID', '投资登录会话无效，请重新登录投资系统')
        data = payload.get('data')
        if not isinstance(data, dict) or not isinstance(data.get('subject'), dict):
            raise invalid_response()
        subject = {'enabled': True, **data['subject'], 'id': data['subject'].get('loginName')}
        paths = []
        for path in data.get('organizationPaths') or []:
            nodes = path.get('path') if isinstance(path, dict) else None
            if not isinstance(nodes, list) or not nodes or any(not isinstance(node, dict) for node in nodes):
                raise SessionError(502, 'AUTH_ORGANIZATION_INVALID', '业务系统组织链断裂、重复、停用或存在冲突')
            chain = [{'enabled': True, **node} for node in reversed(nodes)]
            paths.append({'primary': not paths, 'currentOrgId': chain[-1].get('id'), 'path': chain})
        return parse_identity(parse_subject(subject), paths, None)
