from hashlib import sha256
import json
import re
from time import monotonic
from uuid import uuid4

from sqlalchemy import text
from sqlalchemy.orm import Session

from repository.bootstrap import assign_initial_roles, lock
from repository.external_tickets import claim_ticket
from repository.investment_auth import uses_cookie
from service.external_identity import VerifiedIdentity, parse_verified_ticket
from service.local_session import SessionError


ENTRY = re.compile(r'[a-z][a-z0-9-]{0,79}')


class ExternalLogin:
    def __init__(self, sessions, adapters):
        self.sessions, self.adapters = sessions, dict(adapters)

    @staticmethod
    def configuration(db, entry):
        return db.execute(text('''SELECT e.id AS entry,e.enabled AS entry_enabled,e.status_cd AS entry_status,
            e.row_version AS entry_version,e.credential_location,e.credential_name,e.default_target,e.target_allowlist_json,
            c.id AS connector,c.code,c.verify_url,c.timeout_seconds,c.root_org_id,c.enabled,c.status_cd,c.row_version
            FROM newplatform.auth_entry e JOIN newplatform.auth_connector c ON c.id=e.connector_id WHERE e.id=:id'''),
            {'id': entry}).mappings().one_or_none()

    def resolve(self, entry, requested):
        with self.sessions.engine.connect() as db:
            config = self.configuration(db, entry) if ENTRY.fullmatch(entry) else None
        if config is None:
            raise SessionError(404, 'AUTH_ENTRY_NOT_FOUND', '认证入口不存在')
        if not config['entry_enabled'] or not config['enabled'] or config['entry_status'] != 'VALID' or config['status_cd'] != 'VALID':
            raise SessionError(403, 'AUTH_CONNECTOR_DISABLED', '认证入口或连接器已停用')
        target = config['default_target'] if requested is None else requested
        if (not re.fullmatch(r'/[A-Za-z0-9_/-]*', target) or '//' in target
                or target in ('/api', '/auth') or target.startswith(('/api/', '/auth/'))):
            raise SessionError(400, 'VALIDATION_FAILED', '目标必须为不含查询参数的站内页面路径')
        patterns = json.loads(config['target_allowlist_json'])
        if not any(pattern == target or (pattern.endswith('/*') and target.startswith(pattern[:-1])) for pattern in patterns):
            raise SessionError(400, 'AUTH_TARGET_INVALID', '目标页面不在入口白名单内')
        return config, target

    def reuse(self, config, token, request_id, trace_id, started):
        if not token or not token.strip():
            return False
        try:
            actor = self.sessions.access(token, request_id)
        except SessionError as exc:
            if exc.status == 401:
                return False
            raise
        with self.sessions.engine.begin() as db:
            self.event(db, config['entry'], config['connector'], actor['userId'], sha256(token.encode()).hexdigest(),
                       'REUSED', '', request_id, trace_id, started)
        return True

    def login(self, config, ticket, request_id, trace_id, started):
        if not ticket or not ticket.strip() or len(ticket.encode('utf-16-le')) > 16384 or re.search(r'[\x00-\x1f\x7f-\x9f]', ticket):
            raise SessionError(401, 'AUTH_TICKET_INVALID', '登录票据缺失或格式无效')
        adapter = self.adapters.get(config['code'])
        if adapter is None:
            raise SessionError(503, 'AUTH_ADAPTER_UNAVAILABLE', '该业务系统尚未完成认证接入，暂不能启用或登录')
        cookie_session = uses_cookie(config)
        if cookie_session and (config['credential_location'] != 'HEADER' or config['credential_name'].lower() != 'cookie'):
            raise SessionError(409, 'AUTH_CONFIGURATION_CHANGED', '投资 Cookie 认证入口须配置 HEADER 和 Cookie 请求头')
        result = adapter(config, request_id, ticket)
        verified = result if isinstance(result, VerifiedIdentity) else parse_verified_ticket(result)
        with Session(self.sessions.engine) as db, db.begin():
            connector = config['connector']
            lock(db, 'external-auth:connector:' + connector)
            current = self.configuration(db, config['entry'])
            if current != config:
                raise SessionError(409, 'AUTH_CONFIGURATION_CHANGED', '认证配置已变化，请重新进入')
            root = config['root_org_id']
            root_org = db.execute(text("""SELECT parent_id FROM newplatform.iam_org WHERE id=:id
                AND enabled AND directory_present AND synced_at IS NOT NULL AND status_cd='VALID'"""), {'id': root}).one_or_none()
            if root_org is None or root_org.parent_id is not None:
                raise SessionError(409, 'AUTH_ORGANIZATION_BINDING_INVALID', '绑定顶级组织不存在、已停用或不在顶级')
            root_mapping = db.execute(text('''SELECT external_org_id,status_cd FROM newplatform.auth_external_org
                WHERE connector_id=:connector AND platform_org_id=:root'''), {'connector': connector, 'root': root}).one_or_none()
            if root_mapping and (root_mapping.status_cd != 'VALID' or root_mapping.external_org_id != verified.paths[0].nodes[0].identifier):
                raise SessionError(403, 'AUTH_ORGANIZATION_BINDING_INVALID', '外部根组织与首次认证确定的根不一致')
            if not cookie_session:
                if verified.expires_at is None:
                    raise SessionError(502, 'AUTH_RESPONSE_INVALID', '业务系统认证响应不符合约定')
                claim_ticket(db, connector, ticket, verified.expires_at)
            orgs = self.organizations(db, connector, root, verified)
            identity, user = self.save_identity(db, connector, config, verified.subject, orgs)
            token = self.sessions.create_session(db, user, 28800, connector=connector, entry=config['entry'], identity=identity)
            self.event(db, config['entry'], connector, user, sha256(token.encode()).hexdigest(), 'SUCCESS', '', request_id, trace_id, started)
        return token

    @staticmethod
    def organizations(db, connector, root, verified):
        organizations, resolved = [], {}
        for chain in sorted(verified.paths, key=lambda path: not path.primary):
            parent = None
            for node in chain.nodes:
                if node.identifier in resolved:
                    parent = resolved[node.identifier]
                    continue
                params = {'connector': connector, 'external': node.identifier, 'name': node.name, 'parent': parent}
                mapping = db.execute(text('''SELECT platform_org_id,status_cd FROM newplatform.auth_external_org
                    WHERE connector_id=:connector AND external_org_id=:external'''), params).one_or_none()
                local = root if parent is None else mapping.platform_org_id if mapping else 'ext-org:' + str(uuid4())
                params['local'] = local
                if mapping and (mapping.status_cd != 'VALID' or mapping.platform_org_id != local):
                    raise SessionError(409, 'AUTH_ORGANIZATION_BINDING_INVALID', '外部组织映射不可用')
                if parent is not None:
                    if mapping:
                        updated = db.execute(text('''UPDATE newplatform.iam_org SET name=:name,parent_id=:parent,
                            synced_at=CURRENT_TIMESTAMP,row_version=row_version+1,updated_at=CURRENT_TIMESTAMP
                            WHERE id=:local AND directory_source='AUTH_CONNECTOR' AND status_cd='VALID'
                            AND enabled AND directory_present AND synced_at IS NOT NULL'''), params)
                        if updated.rowcount != 1:
                            raise SessionError(403, 'AUTH_ORGANIZATION_INVALID', '平台组织已停用，不能通过外部登录恢复')
                    else:
                        db.execute(text('''INSERT INTO newplatform.iam_org
                            (id,parent_id,name,org_type,directory_source,enabled,directory_present,synced_at,created_at,updated_at)
                            VALUES (:local,:parent,:name,'DEPARTMENT','AUTH_CONNECTOR',TRUE,TRUE,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)'''), params)
                if not mapping:
                    db.execute(text('''INSERT INTO newplatform.auth_external_org
                        (id,connector_id,external_org_id,platform_org_id,created_at,updated_at)
                        VALUES (:id,:connector,:external,:local,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)'''), {**params, 'id': str(uuid4())})
                resolved[node.identifier] = local
                parent = local
            organizations.append(parent)
        return list(dict.fromkeys(organizations))

    def save_identity(self, db, connector, config, subject, organizations):
        params = {'connector': connector, 'subject': subject.identifier, 'entry': config['entry'],
                  'name': subject.display_name, 'login': subject.login_name}
        mapping = db.execute(text('''SELECT id,platform_user_id,enabled,status_cd,last_login_at=TIMESTAMPTZ '-infinity' AS pending
            FROM newplatform.auth_external_identity
            WHERE connector_id=:connector AND external_subject_id=:subject'''), params).one_or_none()
        if mapping and (not mapping.enabled or mapping.status_cd != 'VALID'):
            raise SessionError(403, 'AUTH_IDENTITY_DISABLED', '外部身份映射已停用')
        identity, user = (mapping.id, mapping.platform_user_id) if mapping else (str(uuid4()), 'ext-user:' + str(uuid4()))
        params.update(identity=identity, user=user)
        lock(db, 'user:' + user)
        existing = db.execute(text('''SELECT enabled,status_cd,profile_source,profile_synced_at FROM newplatform.iam_user
            WHERE id=:user'''), params).one_or_none()
        if mapping and (existing is None or existing.status_cd != 'VALID' or not existing.enabled
                        or (existing.profile_source != 'AUTH_CONNECTOR' and existing.profile_synced_at is None)):
            raise SessionError(403, 'AUTH_PLATFORM_USER_DISABLED', '平台用户已删除或不可用')
        if not mapping:
            db.execute(text('''INSERT INTO newplatform.iam_principal (id,principal_type,created_at,updated_at)
                VALUES (:user,'USER',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)'''), params)
            db.execute(text('''INSERT INTO newplatform.iam_user (id,user_name,display_name,enabled,profile_source,
                last_login_connector_code,last_login_entry_code,last_login_at,created_at,updated_at)
                VALUES (:user,:login,:name,TRUE,'AUTH_CONNECTOR',:connector,:entry,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)'''), params)
            db.execute(text('''INSERT INTO newplatform.auth_external_identity
                (id,connector_id,external_subject_id,platform_user_id,enabled,last_login_at,created_at,updated_at)
                VALUES (:identity,:connector,:subject,:user,TRUE,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)'''), params)
        else:
            db.execute(text('''UPDATE newplatform.iam_user SET last_login_connector_code=:connector,last_login_entry_code=:entry,
                last_login_at=CURRENT_TIMESTAMP,updated_at=CURRENT_TIMESTAMP,row_version=row_version+1,
                display_name=CASE WHEN profile_source='AUTH_CONNECTOR' THEN :name ELSE display_name END,
                user_name=CASE WHEN profile_source='AUTH_CONNECTOR' THEN :login ELSE user_name END WHERE id=:user'''), params)
            db.execute(text('''UPDATE newplatform.auth_external_identity SET last_login_at=CURRENT_TIMESTAMP,
                updated_at=CURRENT_TIMESTAMP,row_version=row_version+1 WHERE id=:identity'''), params)
        if not mapping or existing.profile_source == 'AUTH_CONNECTOR':
            db.execute(text('''UPDATE newplatform.iam_user_org SET status_cd='DELETED',row_version=row_version+1,
                updated_at=CURRENT_TIMESTAMP WHERE user_id=:user AND status_cd='VALID' '''), params)
            for ordinal, org in enumerate(organizations):
                db.execute(text('''INSERT INTO newplatform.iam_user_org (user_id,org_id,ordinal,created_at,updated_at)
                    VALUES (:user,:org,:ordinal,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP) ON CONFLICT (user_id,org_id)
                    DO UPDATE SET status_cd='VALID',ordinal=EXCLUDED.ordinal,row_version=iam_user_org.row_version+1,
                    updated_at=CURRENT_TIMESTAMP'''), {'user': user, 'org': org, 'ordinal': ordinal})
        if not mapping:
            assign_initial_roles(db, True, user, administrator=False)
        elif mapping.pending and not self.sessions.actor(db, user_id=user)['roles']:
            assign_initial_roles(db, True, user, administrator=False, preserve_member_history=True)
        return identity, user

    def failure(self, entry, error, request_id, trace_id, started):
        safe_entry = entry if ENTRY.fullmatch(entry) else 'unknown'
        with self.sessions.engine.begin() as db:
            connector = db.execute(text('SELECT connector_id FROM newplatform.auth_entry WHERE id=:id'), {'id': safe_entry}).scalar_one_or_none()
            self.event(db, safe_entry, connector, None, None, 'FAILED', error, request_id, trace_id, started)

    @staticmethod
    def event(db, entry, connector, user, session, outcome, error, request_id, trace_id, started):
        db.execute(text('''INSERT INTO newplatform.auth_login_event
            (id,connector_id,entry_code,user_id,session_id,outcome,error_code,request_id,trace_id,duration_ms,created_at,updated_at)
            VALUES (:id,:connector,:entry,:user,:session,:outcome,:error,:request,:trace,:duration,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)'''),
            {'id': str(uuid4()), 'connector': connector, 'entry': entry, 'user': user, 'session': session,
             'outcome': outcome, 'error': error, 'request': request_id, 'trace': trace_id, 'duration': int((monotonic() - started) * 1000)})
