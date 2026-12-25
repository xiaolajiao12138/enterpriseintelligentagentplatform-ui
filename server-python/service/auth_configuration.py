import json
import re
from uuid import uuid4
from urllib.parse import urlsplit

from repository.auth_configuration import business_systems, configuration_page, save_connector, save_entry
from service.local_session import SessionError


def read_configuration(engine, kind, page, size, query, connector, outcome):
    if kind == 'metadata':
        return {'businessSystems': business_systems(engine), 'protocol': 'TICKET_VERIFY'}
    if kind == 'login-events' and outcome.strip() and outcome not in {'SUCCESS', 'FAILED', 'REUSED'}:
        raise SessionError(400, 'VALIDATION_FAILED', '登录结果筛选无效')
    if page < 1 or size < 1 or size > 100 or (page - 1) * size > 2147483647:
        raise SessionError(400, 'VALIDATION_FAILED', '页码须大于0，每页条数须在1到100之间')
    return configuration_page(engine, kind, page, size, query if query.strip() else None,
                              connector if connector.strip() else None, outcome if outcome.strip() else None)


def update_entry(engine, actor, identifier, body):
    def invalid(message):
        raise SessionError(400, 'VALIDATION_FAILED', message)

    def field(key, limit):
        value = body.get(key)
        if value is None:
            value = ''
        if not isinstance(value, str) or len(value) > limit or '\r' in value or '\n' in value:
            invalid(key + '格式无效')
        if not value or value != value.strip():
            invalid(key + '不能为空或带首尾空白')
        return value

    def validate_target(value):
        if (not re.fullmatch(r'/[A-Za-z0-9_/-]*', value) or '//' in value
                or value in {'/api', '/auth'} or value.startswith(('/api/', '/auth/'))):
            invalid('目标必须为不含查询参数的站内页面路径')

    if not re.fullmatch(r'[a-z][a-z0-9-]{0,79}', identifier):
        invalid('业务标识须为小写字母、数字或短横线')
    connector = field('connectorId', 80)
    enabled = body.get('enabled')
    if not isinstance(enabled, bool):
        invalid('enabled必须为布尔值')
    location = field('credentialLocation', 80)
    if location not in {'QUERY', 'HEADER', 'COOKIE', 'FORM', 'JSON'}:
        invalid('credentialLocation取值不支持')
    name = field('credentialName', 80)
    if not re.fullmatch(r'[A-Za-z_][A-Za-z0-9_-]{0,79}', name):
        invalid('参数名称无效')
    if location == 'QUERY' and name == 'target':
        invalid('target是站内目标保留参数，不能用作查询票据字段')
    if name.upper() == 'NP_SESSION':
        invalid('平台会话不能作为外部票据')
    target = field('defaultTarget', 500)
    validate_target(target)
    allowlist = body.get('targetAllowlist')
    if allowlist is not None and not isinstance(allowlist, list):
        invalid('targetAllowlist 必须为数组')
    if not allowlist or len(allowlist) > 30:
        invalid('目标白名单须有1至30项')
    for pattern in allowlist:
        if not isinstance(pattern, str):
            invalid('目标必须为不含查询参数的站内页面路径')
        validate_target(pattern[:-2] if pattern.endswith('/*') else pattern)
    if not any(pattern == target or pattern.endswith('/*') and target.startswith(pattern[:-1])
               for pattern in allowlist):
        invalid('默认目标必须属于站内白名单')
    version = number(body, 'version', -1)
    failure, saved = save_entry(engine, actor['userId'], {
        'id': identifier, 'connector': connector, 'enabled': enabled, 'location': location,
        'name': name, 'target': target, 'allowlist': json.dumps(allowlist), 'event': str(uuid4()),
    }, version)
    if failure == 'version':
        raise SessionError(409, 'VERSION_CONFLICT', '配置已变化，请刷新后重试')
    if failure == 'connector':
        invalid('认证连接器不存在')
    if failure == 'binding':
        invalid('既有入口不能切换业务系统，请新建入口')
    return saved


def update_connector(engine, actor, identifier, body, adapters):
    def invalid(message):
        raise SessionError(400, 'VALIDATION_FAILED', message)

    def field(key, limit):
        value = body.get(key)
        if value is None:
            value = ''
        if not isinstance(value, str) or len(value) > limit or '\r' in value or '\n' in value:
            invalid(key + '格式无效')
        if not value or value != value.strip():
            invalid(key + '不能为空或带首尾空白')
        return value

    if not re.fullmatch(r'[a-z][a-z0-9-]{0,79}', identifier):
        invalid('业务标识须为小写字母、数字或短横线')
    if body.keys() & {'httpMethod', 'serviceAuth', 'credentialRef', 'authHeader', 'authPrefix',
                      'adapterType', 'requestLocation', 'ticketField', 'requestFields',
                      'responseMapping', 'boundExternalOrgId'}:
        invalid('鉴权及协议参数由业务接入代码维护，请刷新页面后重试')
    name = field('name', 160)
    enabled = body.get('enabled')
    if not isinstance(enabled, bool):
        invalid('enabled必须为布尔值')
    url = field('verifyUrl', 2000)
    try:
        uri = urlsplit(url)
        host, port = uri.hostname, uri.port
        if re.search(r'[\s\\<>"{}|^`]|%(?![0-9a-fA-F]{2})', url):
            raise ValueError()
    except ValueError:
        invalid('校验接口地址无效')
    if (not host or uri.username is not None or '?' in url or '#' in url
            or not (url.startswith('https://') or url.startswith('http://')
                    and host in {'localhost', '127.0.0.1', '::1'})):
        invalid('校验地址须为HTTPS且不含用户信息、查询参数或片段；仅本机联调允许HTTP')
    timeout = number(body, 'timeoutSeconds', 10)
    if not 1 <= timeout <= 30:
        invalid('超时须为1至30秒')
    mode = field('organizationBindingMode', 80) if 'organizationBindingMode' in body else 'NEW_ROOT'
    if mode not in {'EXISTING_ORG', 'NEW_ROOT'}:
        invalid('organizationBindingMode取值不支持')
    root = field('rootOrgId', 240) if mode == 'EXISTING_ORG' else 'ext-org:' + str(uuid4())
    failure, result = save_connector(engine, actor['userId'], {
        'id': identifier, 'name': name, 'enabled': enabled, 'url': url, 'timeout': timeout,
        'mode': mode, 'root': root, 'event': str(uuid4()),
    }, number(body, 'version', -1), identifier in adapters)
    failures = {
        'unregistered': (400, 'VALIDATION_FAILED', '请从已登记的业务系统中选择，不能新增业务标识'),
        'adapter': (503, 'AUTH_ADAPTER_UNAVAILABLE', '该业务系统尚未完成认证接入，暂不能启用或登录'),
        'version': (409, 'VERSION_CONFLICT', '配置已变化，请刷新后重试'),
        'mapping': (400, 'VALIDATION_FAILED', '该连接器已有组织映射，不能直接修改根绑定'),
        'duplicate': (409, 'AUTH_ORGANIZATION_BINDING_CONFLICT', '此顶级组织已绑定其他启用连接器'),
        'missing-root': (409, 'AUTH_ORGANIZATION_BINDING_INVALID', '绑定顶级组织不存在或已停用'),
        'not-root': (409, 'AUTH_ORGANIZATION_BINDING_INVALID', '只能绑定已有顶级组织'),
    }
    if failure:
        raise SessionError(*failures[failure])
    return result


def number(body, key, default):
    value = body.get(key)
    if value is None:
        return default
    if isinstance(value, (int, float)) and not isinstance(value, bool):
        return int(value)
    if isinstance(value, str) and re.fullmatch(r'[+-]?\d{1,19}', value):
        parsed = int(value)
        if -(2 ** 63) <= parsed < 2 ** 63:
            return parsed
    raise SessionError(400, 'VALIDATION_FAILED', key + ' 必须为整数')
