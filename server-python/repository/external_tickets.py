from hashlib import sha256

from sqlalchemy import text

from service.local_session import SessionError


def claim_ticket(db, connector_id, ticket, expires_at):
    """在签发事务内消费一次性票据。失败回滚时，同一票据仍可安全重试。"""
    digest = sha256(ticket.encode('utf-8')).hexdigest()
    inserted = db.execute(text('''
        INSERT INTO newplatform.auth_ticket_use (connector_id,ticket_digest,expires_at)
        SELECT :connector,:digest,:expires WHERE :expires > CURRENT_TIMESTAMP
        ON CONFLICT (connector_id,ticket_digest) DO NOTHING
        RETURNING ticket_digest
    '''), {'connector': connector_id, 'digest': digest, 'expires': expires_at}).scalar_one_or_none()
    if inserted is not None:
        return
    if db.execute(text('SELECT :expires > CURRENT_TIMESTAMP'), {'expires': expires_at}).scalar_one():
        raise SessionError(401, 'AUTH_TICKET_REPLAYED', '登录票据已使用，请从业务系统重新进入')
    raise SessionError(401, 'AUTH_TICKET_INVALID', '认证结果已过期或时间无效')
