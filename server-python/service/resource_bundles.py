from datetime import datetime, timezone
from uuid import uuid4

from sqlalchemy import text
from sqlalchemy.exc import SQLAlchemyError
from sqlalchemy.orm import Session

from repository.identity import IdentityRepository
from repository.audit_chain import append_operation_audit
from repository.bootstrap import lock
from repository.role_bundles import bundle_states
from repository.resource_bundles import audiences, bundles, grants, insert_grant, replace_members, retire_grants
from repository.model_resources import directory_row, manages
from service.local_session import SessionError
from service.model_resources import ACTIONS, invalid, require
from service.navigation import GROUPS
from service.resource_transfer import AdminBundleTransfer


MENUS = {identifier: label for _, _, items in GROUPS for identifier, label, _ in items if identifier != 'auth-integrations'}


def capability(actor, name):
    if actor['apiKeyId'] or not actor['platformAdmin'] and name not in actor['capabilities']:
        raise SessionError(403, 'PERMISSION_DENIED', '缺少平台能力：' + name)


def require_bundle(db, identifier):
    rows = bundles(db, identifier)
    if not rows:
        raise SessionError(404, 'NOT_FOUND', '记录不存在或已删除')
    return rows[0]


def members(db, bundle):
    return bundle_states(db, [bundle['id']], MENUS)[bundle['id']]


def manager(db, actor, bundle, snapshot):
    if actor['platformAdmin'] and not actor['apiKeyId']:
        return
    if not snapshot['resources'] and not snapshot['menus']:
        if bundle['createdBy'] != actor['userId']:
            raise SessionError(403, 'PERMISSION_DENIED', '暂无有效内容的资源包仅允许管理员或创建者维护')
    elif not {'BUNDLE_MANAGE', 'AUTHORIZATION_ASSIGN'}.intersection(actor['capabilities']):
        raise SessionError(403, 'PERMISSION_DENIED', '缺少资源包管理或授权分配资格')
    for resource in snapshot['resources']:
        identifier = resource['id']
        require(db, directory_row(db, identifier), actor, identifier, 'ASSIGN')


def transfer(db, actor, graph, resource_ids, actions, kind, subject, *, has_menu=None):
    if has_menu is not None and not resource_ids:
        if not has_menu:
            raise SessionError(409, 'RESOURCE_BUNDLE_EMPTY', '资源包暂无有效内容')
        if actions != ['USE']:
            invalid('纯菜单资源包仅支持USE菜单访问')
    capability(actor, 'AUTHORIZATION_ASSIGN')
    if not manages(db, actor, kind, subject):
        raise SessionError(403, 'PERMISSION_DENIED', '目标不在管理组织范围：' + subject)
    required, rows = {}, {}
    for identifier in resource_ids:
        row = directory_row(db, identifier)
        if row is None:
            raise SessionError(404, 'NOT_FOUND', '记录不存在或已删除')
        rows[identifier] = row
        required.setdefault(identifier, {}).update(dict.fromkeys([*actions, 'ASSIGN']))
        if (kind, subject) != ('USER', row['owner_principal_id']) and row['published_version'] and (
                'USE' in actions or 'EDIT' in actions):
            for target in graph.published_graph(identifier):
                if target != identifier:
                    required.setdefault(target, {}).update(dict.fromkeys(('USE', 'ASSIGN')))
    for identifier, permissions in required.items():
        row = rows.get(identifier) or directory_row(db, identifier)
        for action in permissions:
            require(db, row, actor, identifier, action)


def values(body, key):
    data = body.get(key)
    if data is None:
        return []
    if not isinstance(data, list):
        invalid(key + ' 必须为数组')
    return list(dict.fromkeys(str(item).strip() for item in data if str(item).strip()))


def view(db, bundle, snapshot):
    present = {resource['id'] for resource in snapshot['resources']}
    cleaned = []
    for identifier in bundle['resourceIds']:
        if identifier not in present:
            row = db.execute(text("""
                SELECT r.id,r.resource_type AS type,COALESCE(d.name,r.id) name
                FROM newplatform.asset_resource r LEFT JOIN LATERAL (
                  SELECT name FROM newplatform.asset_revision WHERE resource_id=r.id AND revision_kind='DRAFT'
                  ORDER BY updated_at DESC,id LIMIT 1
                ) d ON TRUE WHERE r.id=:id AND r.status_cd='DELETED'
            """), {'id': identifier}).mappings().first()
            if row:
                cleaned.append(dict(row))
    return {**bundle, 'audiences': audiences(db, bundle['id']), 'cleanedResources': cleaned,
            'unavailableResourceIds': [row['id'] for row in cleaned]}


def subject_name(db, kind, identifier):
    table, column = ('iam_user', 'display_name') if kind == 'USER' else ('iam_org', 'name')
    return db.execute(text(f'SELECT {column} FROM newplatform.{table} WHERE id=:id'),
                      {'id': identifier}).scalar() or identifier


def audit(db, actor, action, bundle, *, before=None, after=None, affected=(), relation=None, snapshot=None,
          changed=None, changes=None):
    change = None
    if before or after:
        change = {'before': [before] if before else [], 'after': [after] if after else []}
        for group in ('Resources', 'Menus'):
            old = (before or {}).get(group.lower(), [])
            new = (after or {}).get(group.lower(), [])
            change['added' + group] = [item for item in new if item['id'] not in {row['id'] for row in old}]
            change['removed' + group] = [item for item in old if item['id'] not in {row['id'] for row in new}]
    assignment = None
    if relation:
        kind, identifier = relation['subjectType'], relation['subjectId']
        assignment = {'source': 'DIRECT_BUNDLE', 'relationshipId': relation['id'],
                      'subject': {'type': kind, 'id': identifier, 'name': subject_name(db, kind, identifier)},
                      'orgScope': relation['orgScope'], 'bundles': [{**snapshot, 'actions': relation['actions']}],
                      'capabilities': []}
    recipients = {}
    for row in affected:
        kind, identifier = row['subjectType'], row['subjectId']
        key = (row['type'], row['id'], row['bundleId'], row['roleId'])
        if key not in recipients:
            role_name = db.execute(text('SELECT name FROM newplatform.auth_role WHERE id=:id'),
                                   {'id': row['roleId']}).scalar() if row['roleId'] else None
            recipients[key] = {'source': row['type'], 'relationshipId': row['id'],
                               'subject': {'type': kind, 'id': identifier,
                                           'name': subject_name(db, kind, identifier) if identifier else ''},
                               'orgScope': row['orgScope'], 'roleId': row['roleId'], 'roleName': role_name,
                               'bundleId': row['bundleId'], 'actions': []}
        recipients[key]['actions'].append(row['action'])
    operation = {'schemaVersion': 1, 'actorName': actor['displayName'], 'outcome': 'SUCCEEDED', 'errorCode': None,
                 'target': {'type': 'RESOURCE_BUNDLE', 'id': bundle['id'], 'name': bundle['name'],
                            'recordVersion': bundle['recordVersion'], 'publishedVersion': None, 'nameSource': None},
                 'bundles': change, 'affectedAudiences': list(recipients.values()), 'assignment': assignment,
                 'changes': changes, 'changedFields': changed, 'dependencies': None, 'maintenance': None}
    try:
        append_operation_audit(db, actor, action, operation, {})
    except (SQLAlchemyError, ValueError):
        raise SessionError(503, 'OPERATION_AUDIT_WRITE_FAILED', '操作审计写入失败，本次操作已回滚') from None


def pagination(items, page, size, offset):
    if size is None:
        return items
    return {'items': items[offset:offset + size], 'total': len(items),
            'page': page, 'pageSize': size, 'totalPages': (len(items) + size - 1) // size}


def read_bundles(engine, actor, *, bundle_id=None, page=None, size=None, query=''):
    offset = 0
    if page is not None or size is not None:
        page, size = (1 if page is None else page), (20 if size is None else size)
        offset = (page - 1) * size
        if page < 1 or not 1 <= size <= 100 or offset > 2147483647:
            invalid('页码须大于0，每页条数须在1到100之间')
    with engine.connect() as db:
        if bundle_id is not None:
            if not bundle_id.strip():
                invalid('bundleId不能为空')
            bundle = require_bundle(db, bundle_id)
            manager(db, actor, bundle, members(db, bundle))
            return pagination(grants(db, bundle=bundle_id), page, size, offset)
        candidates = bundles(db, query=query.strip())
        snapshots = bundle_states(db, [bundle['id'] for bundle in candidates], MENUS)
        allowed = []
        for bundle in candidates:
            snapshot = snapshots[bundle['id']]
            try:
                manager(db, actor, bundle, snapshot)
            except SessionError as exc:
                if exc.status != 403:
                    raise
                continue
            allowed.append(bundle)
        results = pagination(allowed, page, size, offset)
        if isinstance(results, list):
            return [view(db, bundle, snapshots[bundle['id']]) for bundle in results]
        results['items'] = [view(db, bundle, snapshots[bundle['id']]) for bundle in results['items']]
        return results


def write_bundle(engine, actor, action, identifier=None, body=None):
    create = action == 'create'
    if create:
        capability(actor, 'BUNDLE_MANAGE')
        identifier = str(uuid4())
    with engine.begin() as db:
        lock(db, 'resource-bundle:' + ('create:' + actor['userId'] if create else identifier))
        old, before, affected = None, None, []
        if not create:
            old = require_bundle(db, identifier)
            capability(actor, 'BUNDLE_MANAGE')
            before = {**members(db, old), 'actions': []}
            manager(db, actor, old, before)
            affected = audiences(db, identifier)
        if action == 'delete':
            retire_grants(db, [row['id'] for row in grants(db, bundle=identifier)])
            db.execute(text("""UPDATE newplatform.auth_bundle_menu SET status_cd='DELETED',
                row_version=row_version+1,updated_at=now() WHERE bundle_id=:id AND status_cd='VALID'"""),
                {'id': identifier})
            db.execute(text("""UPDATE newplatform.auth_resource_bundle SET status_cd='DELETED',
                row_version=row_version+1,updated_at=now() WHERE id=:id"""), {'id': identifier})
            audit(db, actor, 'RESOURCE_BUNDLE_DELETED', old, before=before, affected=affected)
            return {'deleted': True}
        if old and str(body.get('recordVersion')) != str(old['recordVersion']):
            raise SessionError(409, 'VERSION_CONFLICT', '资源包已更新，请刷新后保存')
        if 'name' not in body or 'resourceIds' not in body:
            invalid('name和resourceIds为必填字段')
        name = str(body['name'] or '').strip()
        if not 1 <= len(name.encode('utf-16-le')) // 2 <= 160:
            invalid('资源包名称需为1至160字')
        description = body.get('description')
        if description is None:
            description = old['description'] if old else ''
        resources = values(body, 'resourceIds')
        menus = values(body, 'menuIds') if 'menuIds' in body else old['menuIds'] if old else []
        if set(menus) - MENUS.keys():
            invalid('存在未知菜单资源')
        added = [resource for resource in resources if not old or resource not in old['resourceIds']]
        for resource in added:
            row = directory_row(db, resource)
            if row is None:
                raise SessionError(404, 'NOT_FOUND', '记录不存在或已删除')
            require(db, row, actor, resource, 'ASSIGN')
        new_menus = old and set(menus) - set(old['menuIds'])
        if new_menus:
            capability(actor, 'AUTHORIZATION_ASSIGN')
        if added or new_menus:
            graph = AdminBundleTransfer(db)
            for audience in affected:
                transfer(db, actor, graph, added, [audience['action']], audience['subjectType'], audience['subjectId'])
        db.execute(text("""
            INSERT INTO newplatform.auth_resource_bundle
                (id,name,description,created_by,business_updated_at,created_at,updated_at)
            VALUES (:id,:name,:description,:creator,now(),now(),now())
            ON CONFLICT(id) DO UPDATE SET name=excluded.name,description=excluded.description,
                business_updated_at=now(),row_version=auth_resource_bundle.row_version+1,updated_at=now()
        """), {'id': identifier, 'name': name, 'description': str(description), 'creator': actor['userId']})
        replace_members(db, identifier, resources, menus)
        saved = require_bundle(db, identifier)
        after = {**members(db, saved), 'actions': []}
        changes = [{'field': 'name', 'before': old['name'], 'after': name}] if old and old['name'] != name else []
        changed = [key for key in ('name', 'description', 'resourceIds', 'menuIds') if old and old[key] != saved[key]]
        audit(db, actor, 'RESOURCE_BUNDLE_CREATED' if create else 'RESOURCE_BUNDLE_UPDATED', saved,
              before=before, after=after, affected=affected, changes=changes if old else None,
              changed=changed if old else None)
        return view(db, saved, after)


def write_grants(engine, actor, body, *, batch=False, directory=None):
    capability(actor, 'AUTHORIZATION_ASSIGN')
    bundle_id = body.get('bundleId')
    kind, scope = body.get('subjectType'), body.get('orgScope', 'SELF')
    if batch:
        if (set(body) - {'bundleId', 'subjectType', 'subjectIds', 'orgScope', 'actions'}
                or not isinstance(bundle_id, str) or not bundle_id.strip() or len(bundle_id) > 240
                or kind != 'ORG' or body.get('orgScope') not in ('SELF', 'SUBTREE')):
            invalid('批量资源包分配仅支持组织，需提供有效资源包和组织范围')
        subjects = body.get('subjectIds')
        if not isinstance(subjects, list) or not 1 <= len(subjects) <= 100:
            invalid('subjectIds必须为1至100个组织标识的数组')
        if any(not isinstance(item, str) or not item.strip() or len(item) > 240 for item in subjects) or len(set(subjects)) != len(subjects):
            invalid('组织标识必须为不重复的1至240位非空字符串')
    else:
        if kind not in ('USER', 'ORG'):
            invalid('授权主体必须为USER或ORG')
        subject = body.get('subjectId')
        if not isinstance(subject, str) or not subject.strip():
            invalid('subjectId不能为空')
        subjects = [subject]
    if batch and isinstance(body.get('actions'), list) and any(
            not isinstance(item, str) or item not in ACTIONS for item in body['actions']):
        invalid('存在无效权限')
    actions = values(body, 'actions')
    if not actions:
        invalid('至少选择一项有效权限')
    if any(action not in ACTIONS for action in actions):
        invalid('存在无效权限' if batch else '至少选择一项有效权限')
    if scope not in ('SELF', 'SUBTREE'):
        invalid('组织范围必须为SELF或SUBTREE')
    if not isinstance(bundle_id, str) or not bundle_id.strip():
        raise SessionError(404, 'NOT_FOUND', '记录不存在或已删除')
    if kind == 'USER':
        scope = 'SELF'
        if subjects[0] != 'star':
            with engine.connect() as db:
                old = require_bundle(db, bundle_id)
                manager(db, actor, old, members(db, old))
                local = db.execute(text("""SELECT profile_source FROM newplatform.iam_user
                    WHERE id=:id AND status_cd='VALID'"""), {'id': subjects[0]}).scalar()
            if local != 'AUTH_CONNECTOR':
                if directory is None:
                    raise SessionError(503, 'DIRECTORY_UNAVAILABLE', '当前候选服务尚未配置用户中心')
                directory.resolve('userId', subjects[0])
    with engine.begin() as db:
        lock(db, 'resource-bundle:' + bundle_id)
        bundle = require_bundle(db, bundle_id)
        snapshot = members(db, bundle)
        manager(db, actor, bundle, snapshot)
        graph = AdminBundleTransfer(db)
        resources = [row['id'] for row in snapshot['resources']]
        result = []
        for subject in subjects:
            if kind == 'ORG':
                available = db.execute(text("""SELECT 1 FROM newplatform.iam_org WHERE id=:id AND enabled
                    AND directory_present AND synced_at IS NOT NULL AND status_cd='VALID'"""), {'id': subject}).scalar()
            else:
                available = db.execute(text("""SELECT profile_source FROM newplatform.iam_user WHERE id=:id AND enabled
                    AND (profile_synced_at IS NOT NULL OR profile_source='AUTH_CONNECTOR') AND status_cd='VALID'"""),
                    {'id': subject}).scalar()
                if available == 'AUTH_CONNECTOR':
                    with Session(db) as session:
                        if not IdentityRepository(session).user_source_enabled(subject):
                            raise SessionError(403, 'USER_DISABLED', '外部认证用户或来源当前不可用')
            if not available:
                raise SessionError(404, 'NOT_FOUND', '记录不存在或已删除')
            transfer(db, actor, graph, resources, actions, kind, subject, has_menu=bool(snapshot['menus']))
            data = {'id': str(uuid4()), 'bundleId': bundle_id, 'subjectType': kind, 'subjectId': subject,
                    'orgScope': scope, 'actions': actions, 'grantedBy': actor['userId'],
                    'createdAt': datetime.now(timezone.utc)}
            insert_grant(db, data)
            result.append(data)
        for data in result:
            audit(db, actor, 'RESOURCE_BUNDLE_GRANTED', bundle, relation=data, snapshot=snapshot)
    return {'items': result, 'count': len(result)} if batch else result[0]


def revoke_grant(engine, actor, identifier):
    with engine.begin() as db:
        rows = grants(db, identifier=identifier)
        if not rows:
            raise SessionError(404, 'NOT_FOUND', '记录不存在或已删除')
        bundle_id = rows[0]['bundleId']
        lock(db, 'resource-bundle:' + bundle_id)
        bundle = require_bundle(db, bundle_id)
        rows = grants(db, identifier=identifier)
        if not rows:
            raise SessionError(404, 'NOT_FOUND', '记录不存在或已删除')
        grant = rows[0]
        snapshot = members(db, bundle)
        manager(db, actor, bundle, snapshot)
        capability(actor, 'AUTHORIZATION_ASSIGN')
        if not manages(db, actor, grant['subjectType'], grant['subjectId']):
            raise SessionError(403, 'PERMISSION_DENIED', '授权主体不在管理范围')
        retire_grants(db, [identifier])
        audit(db, actor, 'RESOURCE_BUNDLE_GRANT_REVOKED', bundle, relation=grant, snapshot=snapshot)
    return {'revoked': True}

