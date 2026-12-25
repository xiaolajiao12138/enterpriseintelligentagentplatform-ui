from hashlib import sha256
import re
from secrets import compare_digest

from sqlalchemy.orm import Session

from repository.bootstrap import assign_initial_roles, initialize_local_profile
from repository.identity import IdentityRepository
from service.local_session import SessionError


class MaintenanceLogin:
    def __init__(self, sessions, accounts, *, local_profile=False, secret_resolver=None):
        self.sessions = sessions
        self.accounts = accounts
        self.local_profile = local_profile
        self.secret_resolver = secret_resolver

    def _resolve_digest(self, raw_digest):
        if isinstance(raw_digest, str) and raw_digest.startswith('DB:'):
            if self.secret_resolver is None:
                return ''
            resolved = self.secret_resolver(raw_digest) or ''
            return resolved.strip()
        return raw_digest if isinstance(raw_digest, str) else ''

    def login(self, body, *, https, loopback, host, authorization):
        if not self.accounts:
            raise SessionError(404, 'NOT_FOUND', '应急登录入口未启用')
        if authorization.startswith('Bearer npk_'):
            raise SessionError(403, 'PERMISSION_DENIED', 'API Key不能调用真人登录接口')
        norm_host = (host or '').lower()
        if not https and not (self.local_profile and loopback and norm_host in ('localhost', '127.0.0.1', '::1', '[::1]')):
            raise SessionError(403, 'HTTPS_REQUIRED', '请通过 HTTPS 使用应急登录入口')
        selection, password = body.get('userName', 'star'), body.get('password')
        account = self.accounts.get(selection) if isinstance(selection, str) else None
        expected_digest = self._resolve_digest(account[1]) if account is not None else ''
        if (account is None or not re.fullmatch(r'[0-9a-f]{64}', expected_digest)
                or not isinstance(password, str) or not re.fullmatch(r'[0-9a-f]{64}', password)
                or not compare_digest(expected_digest, sha256(password.encode()).hexdigest())):
            raise SessionError(401, 'INVALID_CREDENTIALS', '应急账号或口令错误')
        user_id = account[0]
        with Session(self.sessions.engine) as db, db.begin():
            if selection == 'star':
                user_id = 'star'
                if IdentityRepository(db).find_user_profile(user_id) is None:
                    initialize_local_profile(db)
                assign_initial_roles(db, False, user_id)
            actor = self.sessions.actor(db, user_id=user_id)
            if selection == 'star' and not actor['platformAdmin']:
                raise SessionError(403, 'PERMISSION_DENIED', 'star 当前没有平台管理员权限')
            token = self.sessions.create_session(db, user_id, 3600)
        return actor, token
