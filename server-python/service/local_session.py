from datetime import datetime, timedelta, timezone
from hashlib import sha256
from secrets import compare_digest, token_urlsafe

from sqlalchemy import text
from sqlalchemy.orm import Session

from repository.identity import IdentityRepository, LoginSession
from repository.bootstrap import assign_initial_roles, initialize_local_profile


class SessionError(Exception):
    def __init__(self, status, code, message):
        self.status, self.code, self.message = status, code, message


class LocalSessionService:
    def __init__(self, engine, mode, directory=None):
        self.engine, self.mode = engine, mode
        self.directory = directory

    def actor(self, db, request_id='', *, user_id='star'):
        repository = IdentityRepository(db)
        user = repository.find_user_profile(user_id)
        if user is None or user.status_cd != 'VALID' or (user.profile_synced_at is None and user.profile_source != 'AUTH_CONNECTOR'):
            raise SessionError(401, 'UNAUTHENTICATED', '真实人员尚未同步或不存在')
        if not user.enabled:
            raise SessionError(403, 'USER_DISABLED', '人员当前不可用，请刷新人员状态')
        if user.profile_source == 'AUTH_CONNECTOR' and not repository.user_source_enabled(user.id):
            raise SessionError(403, 'AUTH_CONNECTOR_DISABLED', '外部认证用户来源已停用')
        params = {'user_id': user.id}
        org_ids = db.execute(text('''
            SELECT m.org_id FROM newplatform.iam_user_org m
            JOIN newplatform.iam_org o ON o.id = m.org_id
            WHERE m.user_id = :user_id AND m.status_cd = 'VALID'
              AND o.enabled AND o.directory_present AND o.synced_at IS NOT NULL AND o.status_cd = 'VALID'
            ORDER BY m.ordinal, m.org_id
        '''), params).scalars().all()
        roles = db.execute(text('''
            WITH RECURSIVE ancestors(id, parent_id, path) AS (
                SELECT o.id::text, o.parent_id::text, ARRAY[o.id::text]
                FROM newplatform.iam_user_org m JOIN newplatform.iam_org o ON o.id = m.org_id
                WHERE m.user_id = :user_id AND m.status_cd = 'VALID'
                  AND o.enabled AND o.directory_present AND o.synced_at IS NOT NULL AND o.status_cd = 'VALID'
                UNION ALL
                SELECT o.id::text, o.parent_id::text, a.path || o.id::text
                FROM ancestors a JOIN newplatform.iam_org o ON o.id = a.parent_id
                WHERE o.enabled AND o.directory_present AND o.synced_at IS NOT NULL AND o.status_cd = 'VALID'
                  AND NOT o.id::text = ANY(a.path)
            )
            SELECT r.code, r.name, r.system_role,
                   ARRAY(SELECT c.capability FROM newplatform.auth_role_capability c
                         WHERE c.role_id = r.id AND c.status_cd = 'VALID') AS capabilities
            FROM newplatform.auth_role r
            WHERE r.status_cd = 'VALID' AND r.enabled AND EXISTS (
                SELECT 1 FROM newplatform.auth_role_assignment a
                WHERE a.role_id = r.id AND a.status_cd = 'VALID' AND (
                    (a.subject_type = 'USER' AND a.subject_user_id = :user_id)
                    OR (a.subject_type = 'ORG' AND EXISTS (
                        SELECT 1 FROM ancestors o WHERE o.id = a.subject_org_id
                          AND (a.org_scope = 'SUBTREE' OR array_length(o.path, 1) = 1)
                    ))
                )
            )
        '''), params).all()
        return {
            'userId': user.id, 'displayName': user.display_name, 'orgIds': org_ids,
            'roles': [row.code for row in roles],
            'capabilities': [value for row in roles for value in row.capabilities],
            'platformAdmin': any(row.system_role == 'PLATFORM_ADMIN' for row in roles),
            'roleNames': {row.code: row.name for row in roles},
            'apiKeyId': '', 'requestId': request_id,
        }

    def login(self, body):
        if self.mode != 'simulated':
            raise SessionError(503, 'LOGIN_DISABLED', '当前登录入口已停用')
        fields = [body.get(name) for name in ('userId', 'userName')]
        if any(value is not None and not isinstance(value, str) for value in fields):
            raise SessionError(400, 'VALIDATION_FAILED', '登录标识必须是字符串')
        password = body.get('password')
        if not isinstance(password, str) or not password.strip():
            raise SessionError(400, 'VALIDATION_FAILED', '请输入登录密码，密码必须是非空字符串')
        identifiers = [value.strip() for value in fields if value and value.strip()]
        if len(identifiers) != 1:
            raise SessionError(400, 'VALIDATION_FAILED', '请提供真实用户ID或用户账号中的一项')
        identifier = identifiers[0]
        if identifier == 'star':
            user_id, username = identifier, identifier
        elif self.directory is None:
            raise SessionError(503, 'LOGIN_SOURCE_UNAVAILABLE', '当前候选服务尚未配置用户中心')
        else:
            field = 'userId' if fields[0] and fields[0].strip() else 'userName'
            user_id, username = self.directory.resolve(field, identifier)
        if not username or not compare_digest(password.encode(), (username + 'agent').encode()):
            raise SessionError(401, 'INVALID_CREDENTIALS', '用户名或密码错误')
        with Session(self.engine) as db, db.begin():
            if user_id == 'star' and IdentityRepository(db).find_user_profile(user_id) is None:
                initialize_local_profile(db)
            actor = self.actor(db, user_id=user_id)
            if assign_initial_roles(db, not actor['roles'], user_id, administrator=user_id == 'star'):
                actor = self.actor(db, user_id=user_id)
            token = self.create_session(db, user_id, 28800)
        return actor, token

    @staticmethod
    def create_session(db, user_id, lifetime_seconds, *, connector=None, entry=None, identity=None):
        token = token_urlsafe(32)
        db.add(LoginSession(id=sha256(token.encode()).hexdigest(), user_id=user_id,
                            session_kind='BROWSER', status_cd='VALID',
                            expires_at=datetime.now(timezone.utc) + timedelta(seconds=lifetime_seconds),
                            auth_connector_id=connector, auth_entry_id=entry, external_identity_id=identity))
        return token

    def access(self, token, request_id, logout=False):
        if not token or not token.strip():
            raise SessionError(401, 'UNAUTHENTICATED', '请先登录')
        with Session(self.engine) as db, db.begin():
            repository = IdentityRepository(db)
            record = repository.find_session_record(sha256(token.encode()).hexdigest())
            if record is None:
                raise SessionError(401, 'SESSION_EXPIRED', '登录已失效')
            if not repository.session_source_enabled(record):
                raise SessionError(401, 'SESSION_EXPIRED', '登录来源已停用，请重新登录')
            if record.user_id.startswith('api-key:'):
                raise SessionError(401, 'API_KEY_INVALID', '服务身份必须使用平台API Key凭证')
            if record.expires_at <= datetime.now(timezone.utc):
                raise SessionError(401, 'SESSION_EXPIRED', '登录已过期')
            actor = self.actor(db, request_id, user_id=record.user_id)
            if logout:
                db.execute(text("UPDATE newplatform.iam_login_session SET status_cd='DELETED', "
                                "row_version=row_version+1, updated_at=CURRENT_TIMESTAMP "
                                "WHERE id=:id AND status_cd='VALID'"), {'id': record.id})
                return {'loggedOut': True}
            return actor
