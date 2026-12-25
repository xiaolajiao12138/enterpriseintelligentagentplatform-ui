import re
from uuid import uuid4

from sqlalchemy import text
from sqlalchemy.exc import SQLAlchemyError

from repository.audit_chain import append_role_audit
from repository.bootstrap import lock
from repository.role_bundles import bundle_states, replace_bindings, role_audience, role_bindings
from service.local_session import SessionError
from service.navigation import GROUPS
from service.roles import require_admin
from service.resource_transfer import AdminBundleTransfer


def save_role(engine, actor, body, role_id=None):
    require_admin(actor)
    identifier = role_id or str(uuid4())
    with engine.begin() as db:
        lock(db, 'role:' + identifier)
        old = db.execute(text("SELECT * FROM newplatform.auth_role WHERE id=:id AND status_cd='VALID'"),
                         {'id': identifier}).one_or_none() if role_id else None
        if role_id and old is None:
            raise SessionError(404, 'NOT_FOUND', '平台角色不存在')
        if old and old.system_role == 'PLATFORM_ADMIN':
            raise SessionError(409, 'SYSTEM_ROLE_IMMUTABLE', '平台管理员为系统预置角色，不可编辑')
        if 'systemRole' in body or 'platformAdmin' in body:
            raise SessionError(400, 'VALIDATION_FAILED', '系统角色标记由服务端控制')
        code, name = (str(body.get(key) or '').strip() for key in ('code', 'name'))
        if not re.fullmatch(r'[A-Za-z][A-Za-z0-9_-]{0,79}', code) or not name or len(name.encode('utf-16-le')) > 320:
            raise SessionError(400, 'VALIDATION_FAILED', '角色编码需为字母开头的1至80位标识，名称为1至160字')
        if old and old.code != code:
            raise SessionError(400, 'VALIDATION_FAILED', '角色编码创建后不能修改')
        if old:
            try:
                version = int(body.get('recordVersion', -1))
            except (ValueError, TypeError):
                raise SessionError(400, 'VALIDATION_FAILED', 'recordVersion 必须为整数') from None
            if version != old.row_version:
                raise SessionError(409, 'VERSION_CONFLICT', '角色已修改，请刷新后保存')
        enabled, bundles, capabilities = body.get('enabled'), body.get('bundles'), body.get('capabilities')
        if not isinstance(enabled, bool):
            raise SessionError(400, 'VALIDATION_FAILED', 'enabled必须为布尔值')
        if capabilities is None:
            capabilities = []
        if not isinstance(capabilities, list):
            raise SessionError(400, 'VALIDATION_FAILED', 'capabilities 必须为数组')
        if any(value not in ('RESOURCE_CREATE', 'BUNDLE_MANAGE', 'AUTHORIZATION_ASSIGN') for value in capabilities):
            raise SessionError(400, 'VALIDATION_FAILED', '存在未知平台功能资格')
        if not isinstance(bundles, list):
            raise SessionError(400, 'VALIDATION_FAILED', 'bundles必须为数组')
        params = {'id': identifier, 'code': code, 'name': name, 'enabled': enabled,
                  'description': str(body.get('description') or ''), 'actor': actor['userId']}
        bindings = parse_bindings(bundles)
        old_bindings = role_bindings(db, identifier) if old else []
        audience = role_audience(db, identifier) if old else []
        labels = {item: label for _, _, items in GROUPS for item, label, _ in items if item != 'auth-integrations'}
        ids = list(dict.fromkeys(binding['bundleId'] for binding in [*old_bindings, *bindings]))
        states = bundle_states(db, ids, labels)
        if len(states) != len(ids):
            raise SessionError(404, 'NOT_FOUND', '记录不存在或已删除')
        before, after = ([{**states[binding['bundleId']], 'actions': binding['actions']} for binding in side]
                         for side in (old_bindings, bindings))
        previous_actions = {item['id']: item['actions'] for item in before} if old and old.enabled else {}
        if enabled and audience:
            transfer = AdminBundleTransfer(db)
            for item in after:
                added = [action for action in item['actions'] if action not in previous_actions.get(item['id'], ())]
                if not added:
                    continue
                for recipient in audience:
                    transfer.require(item, added, recipient.subject_type, recipient.subject_id)
        menus = {menu['id'] for item in after for menu in item['menus']}
        if 'BUNDLE_MANAGE' in capabilities and 'resource-bundles' not in menus:
            raise SessionError(400, 'VALIDATION_FAILED', '资源包管理资格需配套资源包菜单')
        if 'AUTHORIZATION_ASSIGN' in capabilities and 'organization' not in menus:
            raise SessionError(400, 'VALIDATION_FAILED', '授权分配资格需配套组织与授权菜单')
        if db.execute(text('SELECT EXISTS (SELECT 1 FROM newplatform.auth_role WHERE code=:code AND id<>:id)'), params).scalar_one():
            raise SessionError(409, 'ROLE_CODE_EXISTS', '角色编码已存在')
        previous = db.execute(text("SELECT capability FROM newplatform.auth_role_capability WHERE role_id=:id AND status_cd='VALID' ORDER BY capability"), params).scalars().all()
        if old:
            db.execute(text('''UPDATE newplatform.auth_role SET name=:name,description=:description,
                enabled=:enabled,row_version=row_version+1,updated_at=CURRENT_TIMESTAMP WHERE id=:id'''), params)
        else:
            inserted = db.execute(text('''INSERT INTO newplatform.auth_role
                (id,code,name,description,enabled,system_role,created_by,created_at,updated_at)
                VALUES (:id,:code,:name,:description,:enabled,'',:actor,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)
                ON CONFLICT (code) DO NOTHING'''), params)
            if not inserted.rowcount:
                raise SessionError(409, 'ROLE_CODE_EXISTS', '角色编码已存在')
        db.execute(text("UPDATE newplatform.auth_role_capability SET status_cd='DELETED',row_version=row_version+1,updated_at=CURRENT_TIMESTAMP WHERE role_id=:id AND status_cd='VALID'"), params)
        selected = list(dict.fromkeys(capabilities))
        for capability in selected:
            db.execute(text('''INSERT INTO newplatform.auth_role_capability (role_id,capability,created_at,updated_at)
                VALUES (:id,:capability,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP) ON CONFLICT (role_id,capability)
                DO UPDATE SET status_cd='VALID',row_version=auth_role_capability.row_version+1,updated_at=CURRENT_TIMESTAMP'''),
                {'id': identifier, 'capability': capability})
        if old or bindings:
            replace_bindings(db, identifier, bindings)
        result = {'id': identifier, 'code': code, 'name': name, 'description': params['description'],
                  'enabled': enabled, 'systemRole': old.system_role if old else '',
                  'recordVersion': old.row_version + 1 if old else 1, 'capabilities': sorted(selected),
                  'bundles': [dict(row) for row in role_bindings(db, identifier)] if bindings else []}
        operation = build_operation(actor, old, result, previous, selected, before, after, audience)
        try:
            append_role_audit(db, actor, 'ROLE_SAVED', operation, {})
        except (SQLAlchemyError, ValueError):
            raise SessionError(503, 'OPERATION_AUDIT_WRITE_FAILED', '操作审计写入失败，本次操作已回滚') from None
        return result


def parse_bindings(bundles):
    selected = {}
    for value in bundles:
        if not isinstance(value, dict):
            raise SessionError(400, 'VALIDATION_FAILED', '资源包绑定必须为对象')
        bundle = str(value.get('bundleId') or '')
        if bundle in selected:
            raise SessionError(400, 'VALIDATION_FAILED', '同一资源包只能绑定一次')
        actions = value.get('actions')
        if not isinstance(actions, list) or not actions or any(action not in ('USE','VIEW','EDIT','PUBLISH','ASSIGN') for action in actions):
            raise SessionError(400, 'VALIDATION_FAILED', '每个资源包需选择有效操作')
        selected[bundle] = list(dict.fromkeys(actions))
    return [{'bundleId': bundle, 'actions': actions} for bundle, actions in selected.items()]


def build_operation(actor, old, result, previous, selected, before, after, audience):
    changes, fields = [], []
    for field in ('name', 'enabled'):
        old_value = getattr(old, field) if old else None
        new_value = result[field]
        if old is None or old_value != new_value:
            changes.append({'field': field, 'before': old_value if field == 'name' or old_value is None else str(old_value).lower(),
                            'after': new_value if field == 'name' else str(new_value).lower()})
            fields.append(field)
    if set(previous) != set(selected):
        changes.append({'field': 'capabilities', 'before': ','.join(previous), 'after': ','.join(selected)})
        fields.append('capabilities')
    if old is None or (old.description or '') != result['description']:
        fields.append('description')
    if {item['id']: sorted(item['actions']) for item in before} != {item['id']: sorted(item['actions']) for item in after}:
        fields.append('bundles')
    changeset = {'before': before, 'after': after}
    for member in ('resources', 'menus'):
        prior = {value['id']: value for item in before for value in item[member]}
        current = {value['id']: value for item in after for value in item[member]}
        changeset['added' + member.title()] = [value for key, value in current.items() if key not in prior]
        changeset['removed' + member.title()] = [value for key, value in prior.items() if key not in current]
    affected = {item['id']: item['actions'] for item in [*before, *after]} or {'': []}
    audiences = [{'source': 'PLATFORM_ROLE', 'relationshipId': row.id,
                  'subject': {'type': row.subject_type, 'id': row.subject_id, 'name': row.subject_name},
                  'orgScope': row.org_scope, 'roleId': result['id'], 'roleName': result['name'],
                  'bundleId': bundle_id, 'actions': actions}
                 for row in audience for bundle_id, actions in affected.items()]
    return {'schemaVersion': 1, 'actorName': actor['displayName'], 'outcome': 'SUCCEEDED',
            'target': {'type': 'PLATFORM_ROLE', 'id': result['id'], 'name': result['name'],
                       'recordVersion': result['recordVersion'], 'publishedVersion': None, 'nameSource': None},
            'changes': changes, 'changedFields': fields, 'dependencies': None, 'assignment': None,
            'bundles': changeset, 'affectedAudiences': audiences, 'maintenance': None, 'errorCode': None}
