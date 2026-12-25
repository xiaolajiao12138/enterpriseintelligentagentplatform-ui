from urllib.parse import urlsplit

import httpx

from service.local_session import SessionError


USER_FIELDS = set('userId userName displayName phone email workNo departmentIds departmentNames positionIds positionNames companyIds companyNames roleIds roleCodes roleNames state page size'.split())
DEPARTMENT_FIELDS = set('id name code companyId parentId level isLeaf state deleted'.split())


def integer(value):
    return type(value) is int and -(2**63) <= value < 2**63


def invalid_response():
    return SessionError(502, 'USERHUB_INVALID_RESPONSE', '用户中心返回数据不符合接口约定')


class UserHubHttp:
    def __init__(self, base_url, *, authentication='none', token_provider=None, timeout=15):
        parsed = urlsplit(base_url)
        if (parsed.scheme not in ('http', 'https') or not parsed.hostname or parsed.username is not None
                or parsed.query or parsed.fragment or authentication not in ('none', 'bearer')):
            raise SessionError(424, 'USERHUB_NOT_CONFIGURED', '请配置用户中心服务地址、认证方式及数据库凭证引用')
        self.base_url = base_url.rstrip('/')
        self.authentication, self.token_provider, self.timeout = authentication, token_provider, timeout

    def __call__(self, field, identifier, page, size):
        return self.users({field: identifier, 'page': page, 'size': size})

    def users(self, query):
        data = self._post('selectPageQuery', self._query(query, True))
        envelope = self._envelope(data)
        rows = self._rows(envelope.get('data'))
        total = envelope.get('total')
        if not integer(total) or total < len(rows):
            raise invalid_response()
        return total, rows

    def departments(self, query):
        data = self._post('queryDepartment', self._query(query, False))
        return self._rows(data if isinstance(data, list) else self._envelope(data).get('data'))

    @staticmethod
    def _query(query, users):
        result = {}
        for field, value in query.items():
            if field not in (USER_FIELDS if users else DEPARTMENT_FIELDS):
                break
            if value is None:
                continue
            if users and field in ('page', 'size'):
                valid = integer(value) and 1 <= value <= (100 if field == 'size' else 2**31 - 1)
            elif not users and field in ('level', 'isLeaf', 'deleted'):
                valid = integer(value)
            elif not users and field in ('id', 'companyId', 'parentId'):
                valid = isinstance(value, str) or integer(value)
            else:
                valid = isinstance(value, str)
            if not valid:
                break
            result[field] = value
        else:
            if not users or {'page', 'size'} <= result.keys():
                return result
        raise SessionError(400, 'USERHUB_INVALID_QUERY', '用户中心查询参数或分页无效')

    @staticmethod
    def _envelope(data):
        if not isinstance(data, dict) or data.get('success') is not True or not integer(data.get('code')) or data['code'] != 200:
            raise invalid_response()
        return data

    @staticmethod
    def _rows(data):
        if not isinstance(data, list) or any(not isinstance(item, dict) for item in data):
            raise invalid_response()
        return data

    def _post(self, endpoint, query):
        headers = {'Accept': 'application/json'}
        if self.authentication == 'bearer':
            try:
                token = self.token_provider() if self.token_provider else None
            except SessionError:
                raise
            except Exception:
                raise SessionError(503, 'USERHUB_CREDENTIAL_UNAVAILABLE', '用户中心访问凭证暂不可用') from None
            if not isinstance(token, str) or not token.strip() or '\r' in token or '\n' in token:
                raise SessionError(424, 'USERHUB_NOT_CONFIGURED', '请配置用户中心服务地址、认证方式及数据库凭证引用')
            headers['Authorization'] = 'Bearer ' + token
        try:
            with httpx.Client(timeout=self.timeout, follow_redirects=False, trust_env=False) as client:
                response = client.post(f'{self.base_url}/userhub/rest/{endpoint}', json=query, headers=headers)
        except httpx.TimeoutException:
            raise SessionError(504, 'USERHUB_TIMEOUT', '用户中心请求超时') from None
        except httpx.RequestError:
            raise SessionError(503, 'USERHUB_UNAVAILABLE', '用户中心暂不可用') from None
        if not response.is_success:
            status = response.status_code if response.status_code in (503, 504) else 502
            raise SessionError(status, 'USERHUB_HTTP_FAILED', '用户中心返回失败状态')
        try:
            return response.json()
        except ValueError:
            raise invalid_response() from None
