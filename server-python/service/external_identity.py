from dataclasses import dataclass
from datetime import datetime, timedelta, timezone
import re

from service.local_session import SessionError


@dataclass(frozen=True)
class ExternalSubject:
    identifier: str
    login_name: str
    display_name: str


@dataclass(frozen=True)
class OrganizationNode:
    identifier: str
    name: str
    parent: str


@dataclass(frozen=True)
class OrganizationPath:
    primary: bool
    current: str
    nodes: tuple[OrganizationNode, ...]


@dataclass(frozen=True)
class VerifiedIdentity:
    subject: ExternalSubject
    paths: tuple[OrganizationPath, ...]
    expires_at: datetime | None


def invalid_response():
    return SessionError(502, 'AUTH_RESPONSE_INVALID', '业务系统认证响应不符合约定')


def invalid_organization():
    return SessionError(502, 'AUTH_ORGANIZATION_INVALID', '业务系统组织链断裂、重复、停用或存在冲突')


def field(obj, key, limit):
    value = obj.get(key) if isinstance(obj, dict) else None
    if (not isinstance(value, str) or not value.strip() or value != value.strip()
            or re.search(r'[\x00-\x1f\x7f-\x9f]', value) or len(value.encode('utf-16-le')) > limit * 2):
        raise invalid_response()
    return value


def instant(value):
    if not isinstance(value, str) or not re.fullmatch(r'\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}(?:\.\d{1,9})?(?:Z|[+-]\d{2}:\d{2})', value):
        raise invalid_response()
    try:
        return datetime.fromisoformat(value)
    except ValueError:
        raise invalid_response() from None


def parse_verified_ticket(response, *, now=None):
    if not isinstance(response, dict) or response.get('schemaVersion') != '1' or type(response.get('valid')) is not bool:
        raise invalid_response()
    if not response['valid']:
        code = 'AUTH_USER_DISABLED' if response.get('errorCode') == 'AUTH_USER_DISABLED' else 'AUTH_TICKET_INVALID'
        raise SessionError(401, code, '业务系统未确认有效登录，请从业务系统重新进入')
    subject = parse_subject(response.get('subject'))
    verified, expires = instant(response.get('verifiedAt')), instant(response.get('expiresAt'))
    now = now if now is not None else datetime.now(timezone.utc)
    if expires <= now or expires <= verified or verified > now + timedelta(seconds=60):
        raise SessionError(401, 'AUTH_TICKET_INVALID', '认证结果已过期或时间无效')
    return parse_identity(subject, response.get('organizationPaths'), expires)


def parse_subject(user):
    if not isinstance(user, dict) or type(user.get('enabled')) is not bool:
        raise invalid_response()
    if not user['enabled']:
        raise SessionError(403, 'AUTH_USER_DISABLED', '业务系统用户当前不可用')
    return ExternalSubject(field(user, 'id', 240), field(user, 'loginName', 160), field(user, 'displayName', 160))


def parse_identity(subject, raw_paths, expires):
    if not isinstance(raw_paths, list) or not raw_paths:
        raise SessionError(502, 'AUTH_ORGANIZATION_REQUIRED', '业务系统未返回完整组织链')
    if len(raw_paths) > 20:
        raise invalid_organization()
    paths, known, currents = [], {}, set()
    for item in raw_paths:
        current = field(item, 'currentOrgId', 240)
        primary, nodes = item.get('primary'), item.get('path')
        if type(primary) is not bool or current in currents or not isinstance(nodes, list) or not 1 <= len(nodes) <= 64:
            raise invalid_organization()
        currents.add(current)
        chain, visited, parent = [], set(), '0'
        for raw in nodes:
            node = OrganizationNode(field(raw, 'id', 240), field(raw, 'name', 160), field(raw, 'parentId', 240))
            if (raw.get('enabled') is not True or node.identifier in visited or node.identifier == '0'
                    or node.parent != parent or known.setdefault(node.identifier, node) != node):
                raise invalid_organization()
            chain.append(node)
            visited.add(node.identifier)
            parent = node.identifier
        if parent != current or (paths and paths[0].nodes[0].identifier != chain[0].identifier):
            raise invalid_organization()
        paths.append(OrganizationPath(primary, current, tuple(chain)))
    if sum(path.primary for path in paths) != 1:
        raise invalid_organization()
    return VerifiedIdentity(subject, tuple(paths), expires)
