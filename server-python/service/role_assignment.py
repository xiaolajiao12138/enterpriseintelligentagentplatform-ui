from datetime import timezone
from uuid import uuid4

from sqlalchemy import text
from sqlalchemy.exc import SQLAlchemyError

from repository.audit_chain import append_role_audit
from repository.bootstrap import lock
from repository.role_bundles import bundle_states, role_bindings
from service.local_session import SessionError
from service.navigation import GROUPS
from service.roles import require_admin
from service.resource_transfer import AdminBundleTransfer


def _role(db, role_id):
    role = db.execute(text("SELECT * FROM newplatform.auth_role WHERE id=:id AND status_cd='VALID'"), {'id': role_id}).one_or_none()
    if role is None:
        raise SessionError(404, 'NOT_FOUND', '角色不存在')
    bindings = role_bindings(db, role_id)
    labels = {item: label for _, _, items in GROUPS for item, label, _ in items if item != 'auth-integrations'}
    states = bundle_states(db, [item['bundleId'] for item in bindings], labels)
    capabilities = db.execute(text("SELECT capability FROM newplatform.auth_role_capability WHERE role_id=:id AND status_cd='VALID' ORDER BY capability"), {'id': role_id}).scalars().all()
    return role, [{**states[item['bundleId']], 'actions': item['actions']} for item in bindings], capabilities


def _audit(db, actor, role, bundles, capabilities, relation, action):
    operation = {'schemaVersion': 1, 'outcome': 'SUCCEEDED', 'actorName': actor['displayName'],
                 'target': {'type': 'PLATFORM_ROLE', 'id': role.id, 'name': role.name,
                            'recordVersion': role.row_version, 'publishedVersion': None, 'nameSource': None},
                 'changes': None, 'changedFields': None, 'dependencies': None, 'bundles': None,
                 'affectedAudiences': None, 'maintenance': None, 'errorCode': None,
                 'assignment': {'source': 'PLATFORM_ROLE', 'relationshipId': relation['id'],
                                'subject': {'type': relation['subjectType'], 'id': relation['subjectId'],
                                            'name': relation['subjectName']}, 'orgScope': relation['orgScope'],
                                'bundles': bundles, 'capabilities': capabilities}}
    details = {key: relation[key] for key in ('subjectType', 'subjectId', 'orgScope')}
    try:
        append_role_audit(db, actor, action, operation, {**details, 'assignmentId': relation['id']})
    except (SQLAlchemyError, ValueError):
        raise SessionError(503, 'OPERATION_AUDIT_WRITE_FAILED', '操作审计写入失败，本次操作已回滚') from None


def assign_roles(engine, actor, body, *, batch=False, directory=None):
    require_admin(actor)
    role_id, subject_type, scope = body.get('roleId'), body.get('subjectType'), body.get('orgScope', 'SELF')
    if batch:
        if (set(body) - {'roleId', 'subjectType', 'subjectIds', 'orgScope'} or not isinstance(role_id, str)
                or not role_id.strip() or len(role_id) > 240 or subject_type != 'ORG'
                or body.get('orgScope') not in ('SELF', 'SUBTREE')):
            raise SessionError(400, 'VALIDATION_FAILED', '批量角色分配仅支持组织，需提供有效角色和组织范围')
        subjects = body.get('subjectIds')
        if not isinstance(subjects, list) or not 1 <= len(subjects) <= 100:
            raise SessionError(400, 'VALIDATION_FAILED', 'subjectIds必须为1至100个组织标识的数组')
        if (any(not isinstance(item, str) or not item.strip() or len(item) > 240 for item in subjects)
                or len(set(subjects)) != len(subjects)):
            raise SessionError(400, 'VALIDATION_FAILED', '组织标识必须为不重复的1至240位非空字符串')
    else:
        subject = body.get('subjectId')
        if subject_type not in ('USER', 'ORG') or not isinstance(subject, str) or not subject.strip() or scope not in ('SELF', 'SUBTREE'):
            raise SessionError(400, 'VALIDATION_FAILED', '授权主体和组织范围无效')
        subjects = [subject]
    if subject_type == 'USER':
        if subjects != ['star']:
            if directory is None:
                raise SessionError(503, 'DIRECTORY_UNAVAILABLE', '当前候选服务尚未配置用户中心')
            directory.resolve('userId', subjects[0])
        scope = 'SELF'
    with engine.begin() as db:
        lock(db, 'role:' + str(role_id or ''))
        role, bundles, capabilities = _role(db, str(role_id or ''))
        if not role.enabled:
            raise SessionError(400, 'VALIDATION_FAILED', '角色已停用')
        transfer = AdminBundleTransfer(db)
        items = []
        for subject in subjects:
            if subject_type == 'USER':
                profile = db.execute(text("SELECT display_name,enabled FROM newplatform.iam_user WHERE id=:id AND status_cd='VALID' AND profile_synced_at IS NOT NULL"), {'id': subject}).one_or_none()
                if profile is None:
                    raise SessionError(404, 'NOT_FOUND', '记录不存在或已删除')
                if not profile.enabled:
                    raise SessionError(403, 'USER_DISABLED', '本地管理员已停用')
                name = profile.display_name
            else:
                name = db.execute(text("SELECT name FROM newplatform.iam_org WHERE id=:id AND status_cd='VALID' AND enabled AND directory_present AND synced_at IS NOT NULL"), {'id': subject}).scalar_one_or_none()
                if name is None:
                    raise SessionError(404, 'NOT_FOUND', '记录不存在或已删除')
            for bundle in bundles:
                transfer.require(bundle, bundle['actions'], subject_type, subject)
            identifier = str(uuid4())
            created = db.execute(text('''INSERT INTO newplatform.auth_role_assignment
                (id,role_id,subject_type,subject_user_id,subject_org_id,org_scope,granted_by,created_at,updated_at)
                VALUES (:id,:role,:type,:user,:org,:scope,:actor,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)
                ON CONFLICT DO NOTHING RETURNING created_at'''),
                {'id': identifier, 'role': role.id, 'type': subject_type, 'user': subject if subject_type == 'USER' else None,
                 'org': subject if subject_type == 'ORG' else None, 'scope': scope, 'actor': actor['userId']}).scalar_one_or_none()
            if created is None:
                raise SessionError(409, 'ROLE_ALREADY_ASSIGNED', '已存在相同角色分配')
            precision = 'seconds' if not created.microsecond else 'milliseconds' if created.microsecond % 1000 == 0 else 'microseconds'
            items.append({'id': identifier, 'roleId': role.id, 'roleName': role.name, 'subjectType': subject_type,
                          'subjectId': subject, 'subjectName': name or subject, 'orgScope': scope,
                          'grantedBy': actor['userId'], 'createdAt': created.astimezone(timezone.utc).isoformat(timespec=precision).replace('+00:00', 'Z')})
        for item in items:
            _audit(db, actor, role, bundles, capabilities, item, 'ROLE_ASSIGNED')
        return {'items': items, 'count': len(items)} if batch else items[0]


def revoke_role(engine, actor, identifier):
    require_admin(actor)
    with engine.begin() as db:
        row = db.execute(text("SELECT role_id FROM newplatform.auth_role_assignment WHERE id=:id AND status_cd='VALID'"), {'id': identifier}).scalar_one_or_none()
        if row is None:
            raise SessionError(404, 'NOT_FOUND', '角色分配不存在')
        lock(db, 'role:' + row)
        record = db.execute(text('''UPDATE newplatform.auth_role_assignment
            SET status_cd='DELETED',row_version=row_version+1,updated_at=CURRENT_TIMESTAMP
            WHERE id=:id AND status_cd='VALID' RETURNING subject_type,subject_user_id,subject_org_id,org_scope'''),
            {'id': identifier}).one_or_none()
        if record is None:
            raise SessionError(404, 'NOT_FOUND', '角色分配不存在')
        role, bundles, capabilities = _role(db, row)
        subject = record.subject_user_id or record.subject_org_id
        if record.subject_type == 'USER':
            query = "SELECT display_name FROM newplatform.iam_user WHERE id=:id AND (profile_synced_at IS NOT NULL OR profile_source='AUTH_CONNECTOR')"
        else:
            query = 'SELECT name FROM newplatform.iam_org WHERE id=:id AND synced_at IS NOT NULL'
        name = db.execute(text(query), {'id': subject}).scalar_one_or_none()
        _audit(db, actor, role, bundles, capabilities,
               {'id': identifier, 'subjectType': record.subject_type, 'subjectId': subject,
                'subjectName': name or '', 'orgScope': record.org_scope}, 'ROLE_ASSIGNMENT_REVOKED')
        return {'revoked': True}
