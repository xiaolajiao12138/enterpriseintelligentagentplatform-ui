from datetime import datetime, timezone
from hashlib import sha256
from hmac import compare_digest
import re
from secrets import token_urlsafe
from uuid import uuid4

from sqlalchemy import text

from repository.bootstrap import lock
from service.auth_configuration import number
from service.directory_management import audit
from service.local_session import SessionError
from service.model_resources import invalid
from service.resource_bundles import members, require_bundle, transfer
from service.resource_transfer import AdminBundleTransfer


KEY_STATUS = """CASE WHEN k.revoked_at IS NOT NULL THEN 'REVOKED' WHEN NOT k.enabled THEN 'DISABLED'
                      WHEN k.expires_at<=now() THEN 'EXPIRED' ELSE 'ACTIVE' END"""
KEY_COLUMNS = f"""k.*, {KEY_STATUS} AS state,
    ARRAY(SELECT scope_code FROM newplatform.open_api_key_scope s WHERE s.key_id=k.id AND s.status_cd='VALID'
          ORDER BY ordinal,scope_code) scopes,
    ARRAY(SELECT bundle_id FROM newplatform.open_api_key_bundle b WHERE b.key_id=k.id AND b.status_cd='VALID'
          ORDER BY ordinal,bundle_id) bundles"""


def manager(actor):
    if actor['apiKeyId'] or not actor['platformAdmin']:
        raise SessionError(403, 'PERMISSION_DENIED', '仅平台管理员可管理API Key')


def show(row):
    def stamp(key):
        value = row[key]
        return value.astimezone(timezone.utc).isoformat().replace('+00:00', 'Z') if value else ''

    view = {'id': row['id'], 'name': row['name'], 'ownerOrgId': row['owner_org_id'], 'description': row['description'],
            'enabled': row['enabled'], 'expiresAt': stamp('expires_at'), 'apiScopes': row['scopes'],
            'bundleIds': row['bundles'], 'createdBy': row['created_by'], 'createdAt': stamp('business_created_at'),
            'updatedAt': stamp('business_updated_at'), 'secretPrefix': row['secret_prefix'],
            'recordVersion': row['row_version'], 'status': row['state']}
    if row['revoked_at']:
        view['revokedAt'] = stamp('revoked_at')
    return view


def get_key(db, identifier):
    return db.execute(text(f"""SELECT {KEY_COLUMNS} FROM newplatform.open_api_key k
        WHERE k.id=:id AND k.status_cd='VALID'"""), {'id': identifier}).mappings().first()


def list_keys(engine, actor, filters, page, size):
    manager(actor)
    paged = page is not None or size is not None
    page, size = 1 if page is None else page, 20 if size is None else size
    if not 1 <= size <= 100 or page < 1 or (page - 1) * size > 2147483647:
        invalid('页码须大于0，每页条数须在1到100之间')
    status = filters.get('status') or filters.get('state') or ''
    params = {'status': '' if status == 'ALL' else status, 'q': filters.get('q', ''), 'name': filters.get('name', ''),
              'size': size, 'offset': (page - 1) * size}
    where = f"""FROM newplatform.open_api_key k WHERE status_cd='VALID' AND (:status='' OR {KEY_STATUS}=:status)
       AND strpos(lower(k.name || ' ' || k.owner_org_id || ' ' || k.secret_prefix),lower(:q))>0
       AND strpos(lower(k.name),lower(:name))>0"""
    with engine.connect() as db:
        suffix = ' LIMIT :size OFFSET :offset' if paged else ''
        items = [show(row) for row in db.execute(text(f'SELECT {KEY_COLUMNS} {where} ORDER BY k.created_at,k.id' + suffix),
                                                params).mappings()]
        if not paged:
            return items
        total = db.execute(text('SELECT count(*) ' + where), params).scalar_one()
    return {'items': items, 'total': total, 'page': page, 'pageSize': size, 'totalPages': (total+size-1)//size}


def replace_relation(db, identifier, table, field, items):
    db.execute(text(f"""UPDATE newplatform.{table} SET status_cd='DELETED',row_version=row_version+1,updated_at=now()
        WHERE key_id=:id AND status_cd='VALID' AND NOT {field}=ANY(:items)"""), {'id': identifier, 'items': items})
    db.execute(text(f"""INSERT INTO newplatform.{table}(key_id,{field},ordinal,created_at,updated_at)
        SELECT :id,v,ordinal-1,now(),now() FROM unnest(CAST(:items AS text[])) WITH ORDINALITY AS r(v,ordinal)
        ON CONFLICT(key_id,{field}) DO UPDATE SET status_cd='VALID',ordinal=excluded.ordinal,
        row_version={table}.row_version+1,updated_at=now()"""), {'id': identifier, 'items': items})


def mutate_key(engine, actor, operation, identifier=None, body=None):
    body = body or {}
    actions = {'create': 'API_KEY_CREATE', 'update': 'API_KEY_BINDINGS_UPDATE' if 'bundleIds' in body else 'API_KEY_UPDATE',
               'rotate': 'API_KEY_ROTATE', 'delete': 'API_KEY_DELETE', 'revoke': 'API_KEY_REVOKE'}
    action = actions[operation]
    try:
        manager(actor)
        identifier = identifier or str(uuid4())
        with engine.begin() as db:
            lock(db, 'platform-api-key:' + identifier)
            row = get_key(db, identifier)
            if operation != 'create' and row is None:
                raise SessionError(404, 'NOT_FOUND', 'API Key不存在或已删除')
            if operation == 'delete':
                db.execute(text("""UPDATE newplatform.open_api_key SET status_cd='DELETED',row_version=row_version+1,
                    updated_at=now() WHERE id=:id"""), {'id': identifier})
                result = {'id': identifier, 'deleted': True}
            else:
                if row and row['state'] == 'REVOKED' and operation in ('update', 'rotate'):
                    raise SessionError(409, 'API_KEY_REVOKED', '已吊销Key不能恢复或轮换')
                if operation == 'update' and 'recordVersion' in body and number(body, 'recordVersion', 0) != row['row_version']:
                    raise SessionError(409, 'VERSION_CONFLICT', 'API Key已更新，请刷新后保存')
                data = show(row) if row else {'enabled': True, 'apiScopes': [], 'bundleIds': [], 'expiresAt': ''}
                if operation in ('create', 'update'):
                    data.update({key: body[key] for key in ('name', 'ownerOrgId', 'description', 'expiresAt', 'enabled',
                                                            'apiScopes', 'bundleIds') if key in body})
                name = str(data.get('name') or '').strip()
                if not 1 <= len(name.encode('utf-16-le')) // 2 <= 160:
                    invalid('名称需为1至160字')
                org = data.get('ownerOrgId')
                if not isinstance(org, str) or not org.strip():
                    invalid('请选择所属组织')
                enabled = data['enabled']
                if type(enabled) is not bool:
                    invalid('enabled必须为布尔值')
                expires = data['expiresAt']
                try:
                    expires = datetime.fromisoformat(expires.replace('Z', '+00:00')) if expires else None
                    if expires and expires.tzinfo is None:
                        raise ValueError()
                except (AttributeError, ValueError):
                    invalid('expiresAt必须为ISO8601时间')
                for field in ('apiScopes', 'bundleIds'):
                    value = data[field]
                    if value is not None and not isinstance(value, list):
                        invalid(field + ' 必须为数组')
                    data[field] = list(dict.fromkeys(str(item) for item in value or []))
                if operation in ('create', 'update'):
                    if not db.execute(text("""SELECT 1 FROM newplatform.iam_org WHERE id=:id AND enabled
                        AND directory_present AND synced_at IS NOT NULL AND status_cd='VALID'"""), {'id': org}).scalar():
                        raise SessionError(404, 'NOT_FOUND', '记录不存在或已删除')
                    expands = (not row or org != row['owner_org_id'] or
                               row['state'] != 'ACTIVE' and enabled and (expires is None or expires > datetime.now(timezone.utc)))
                    graph = AdminBundleTransfer(db)
                    for bundle in data['bundleIds']:
                        if expands or bundle not in row['bundles']:
                            selected = require_bundle(db, bundle)
                            snapshot = members(db, selected)
                            transfer(db, actor, graph, [item['id'] for item in snapshot['resources']], ['USE'], 'ORG', org,
                                     has_menu=bool(snapshot['menus']))
                secret = f'npk_{identifier}.{token_urlsafe(32)}' if operation in ('create', 'rotate') else None
                digest = sha256(secret.encode()).hexdigest() if secret else row['secret_digest']
                prefix = secret[:secret.index('.') + 7] + '…' if secret else row['secret_prefix']
                if not row:
                    db.execute(text("""INSERT INTO newplatform.iam_principal(id,principal_type,created_at,updated_at)
                        VALUES (:id,'API_KEY',now(),now())"""), {'id': 'api-key:' + identifier})
                db.execute(text("""
                    INSERT INTO newplatform.open_api_key(id,principal_id,name,owner_org_id,description,
                      secret_digest,secret_prefix,enabled,expires_at,revoked_at,created_by,business_created_at,
                      business_updated_at,created_at,updated_at)
                    VALUES (:id,:principal,:name,:org,:description,:digest,:prefix,:enabled,:expires,
                      CASE WHEN :revoke THEN now() END,:creator,now(),now(),now(),now())
                    ON CONFLICT (id) DO UPDATE SET name=excluded.name,owner_org_id=excluded.owner_org_id,
                      description=excluded.description,secret_digest=excluded.secret_digest,secret_prefix=excluded.secret_prefix,
                      enabled=excluded.enabled,expires_at=excluded.expires_at,
                      revoked_at=COALESCE(open_api_key.revoked_at,excluded.revoked_at),business_updated_at=now(),
                      row_version=open_api_key.row_version+1,updated_at=now()
                """), {'id': identifier, 'principal': 'api-key:' + identifier, 'name': name, 'org': org,
                       'description': str(data.get('description') or ''), 'digest': digest, 'prefix': prefix,
                       'enabled': enabled and operation != 'revoke', 'expires': expires,
                       'revoke': operation == 'revoke', 'creator': actor['userId']})
                if operation in ('create', 'update'):
                    replace_relation(db, identifier, 'open_api_key_scope', 'scope_code', data['apiScopes'])
                    replace_relation(db, identifier, 'open_api_key_bundle', 'bundle_id', data['bundleIds'])
                result = show(get_key(db, identifier))
                if secret:
                    result['secret'] = secret
    except SessionError as exc:
        audit(engine, actor, action, ('API_KEY', None, None), exc)
        raise
    audit(engine, actor, action, ('API_KEY', identifier, result.get('name')), None, name_source='BUSINESS_RECORD')
    return result


def authenticate_key(engine, token, request_id, identified):
    matched = re.fullmatch(r'npk_([0-9a-f-]{36})\..+', token)
    row = None
    if matched:
        with engine.connect() as db:
            row = get_key(db, matched[1])
    if row:
        identified(row['id'])
    if not row or not compare_digest(sha256(token.encode()).hexdigest(), row['secret_digest']):
        raise SessionError(401, 'API_KEY_INVALID', 'API Key无效')
    status = row['state']
    if status != 'ACTIVE':
        raise SessionError(403 if status == 'DISABLED' else 401, 'API_KEY_' + status,
                           {'DISABLED': 'API Key已停用', 'REVOKED': 'API Key已吊销', 'EXPIRED': 'API Key已过期'}[status])
    return {'userId': row['principal_id'], 'apiKeyId': row['id'], 'displayName': row['name'],
            'requestId': request_id, 'orgIds': [row['owner_org_id']], 'roles': [], 'roleNames': {},
            'platformAdmin': False, 'capabilities': []}


