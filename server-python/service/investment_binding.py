import re

from sqlalchemy.exc import SQLAlchemyError

from repository.investment_binding import bind_identities
from service.directory_management import audit
from service.local_session import SessionError


ACTION = 'INVESTMENT_IDENTITY_BIND'
MODULE = 'AUTH_CONNECTOR'


def invalid_identifier(value, limit):
    return (not isinstance(value, str) or not value or value != value.strip()
            or len(value.encode('utf-16-le')) // 2 > limit or re.search(r'[\x00-\x1f\x7f-\x9f]', value))


def bind_investment(engine, actor, body):
    try:
        if not actor['platformAdmin']:
            raise SessionError(403, 'PERMISSION_DENIED', '仅平台管理员可管理认证接入和查看登录审计')
        bindings = body.get('bindings') if isinstance(body, dict) else None
        if not isinstance(bindings, list) or not 1 <= len(bindings) <= 100:
            raise SessionError(400, 'VALIDATION_FAILED', '每次提交 1 至 100 个投资账号')
        requested, names = [], set()
        for item in bindings:
            name = item.get('investmentLoginName') if isinstance(item, dict) else None
            user = item.get('userHubUserId') if isinstance(item, dict) else None
            if invalid_identifier(name, 160) or (user is not None and invalid_identifier(user, 240)):
                raise SessionError(400, 'VALIDATION_FAILED', '投资登录名或用户中心 ID 格式不正确')
            if name in names:
                raise SessionError(400, 'VALIDATION_FAILED', '同一批次的投资登录名不能重复')
            names.add(name)
            requested.append({'login_name': name, 'userhub_user_id': user})
        failure, items = bind_identities(engine, requested)
        if failure == 'disabled':
            raise SessionError(409, 'AUTH_CONNECTOR_DISABLED', '请先启用投资认证连接器')
        if failure == 'protocol':
            raise SessionError(409, 'AUTH_CONFIGURATION_CHANGED', '投资账号绑定须使用投资 Cookie 查人协议')
    except SessionError as exc:
        audit(engine, actor, ACTION, (MODULE, None, None), exc)
        raise
    except SQLAlchemyError:
        audit(engine, actor, ACTION, (MODULE, None, None), SessionError(500, 'INTERNAL_ERROR', ''))
        raise
    audit(engine, actor, ACTION, (MODULE, 'investment', '投资账号批量绑定'), None, name_source='BUSINESS_RECORD')
    bound = sum(item['outcome'] == 'BOUND' for item in items)
    already = sum(item['outcome'] == 'ALREADY_BOUND' for item in items)
    return {'boundCount': bound, 'alreadyBoundCount': already, 'skippedCount': len(items) - bound - already,
            'items': items}
