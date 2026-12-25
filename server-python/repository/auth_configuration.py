import json

from sqlalchemy import text
from repository.bootstrap import lock


# 投影与 Java Mapper 保持一致，只读取管理页面需要的字段。
_DOMAIN = 'status_cd "statusCd", row_version version, created_at "createdAt", updated_at "updatedAt"'
_CONNECTOR = f'''id, code, name, enabled, verify_url "verifyUrl", timeout_seconds "timeoutSeconds",
    organization_binding_mode "organizationBindingMode", root_org_id "rootOrgId", {_DOMAIN},
    (SELECT name FROM newplatform.iam_org WHERE id=auth_connector.root_org_id
      AND parent_id IS NULL) "rootOrgName"'''
_ENTRY = f'''id, connector_id "connectorId", enabled, credential_location "credentialLocation",
    credential_name "credentialName", default_target "defaultTarget",
    CAST(target_allowlist_json AS json) "targetAllowlist", {_DOMAIN}'''


def business_systems(engine):
    with engine.connect() as db:
        return [dict(row) for row in db.execute(text(f'''
            SELECT id, name, {_DOMAIN}, EXISTS (
                SELECT 1 FROM newplatform.auth_connector WHERE code=auth_business_system.id
            ) configured FROM newplatform.auth_business_system WHERE status_cd='VALID' ORDER BY name,id
        ''')).mappings()]


def configuration_page(engine, kind, page, size, query, connector, outcome):
    queries = {
        'root-organizations': ('iam_org', 'id,name', '''
            parent_id IS NULL AND enabled AND directory_present AND synced_at IS NOT NULL
            AND status_cd='VALID' AND (:q IS NULL OR strpos(lower(name || ' ' || id),lower(:q))>0)
        ''', 'name,id'),
        'connectors': ('auth_connector', _CONNECTOR, '''
            status_cd='VALID' AND (:q IS NULL OR strpos(lower(code || ' ' || name),lower(:q))>0)
        ''', 'created_at,id'),
        'entries': ('auth_entry', _ENTRY, '''
            status_cd='VALID' AND (:connector IS NULL OR connector_id=:connector)
        ''', 'created_at,id'),
        'login-events': ('auth_login_event', f'''id, connector_id "connectorId", entry_code "entryCode",
            user_id "userId", session_id "sessionId", outcome, error_code "errorCode", request_id "requestId",
            trace_id "traceId", duration_ms "durationMs", {_DOMAIN},
            (SELECT display_name FROM newplatform.iam_user WHERE id=auth_login_event.user_id) "userDisplayName",
            (SELECT name FROM newplatform.auth_connector WHERE id=auth_login_event.connector_id) "connectorName"
        ''', '(:connector IS NULL OR connector_id=:connector) AND (:outcome IS NULL OR outcome=:outcome)',
                         'created_at DESC,id'),
        'config-events': ('auth_config_event', f'''id, actor_id "actorId", entity_type "entityType",
            entity_id "entityId", CAST(before_json AS json) "before", CAST(after_json AS json) "after",
            {_DOMAIN}''', 'TRUE', 'created_at DESC,id'),
    }
    table, columns, condition, order = queries[kind]
    params = {'q': query, 'connector': connector, 'outcome': outcome,
              'size': size, 'offset': (page - 1) * size}
    for key in ('q', 'connector', 'outcome'):
        condition = condition.replace(f':{key} IS NULL', f'CAST(:{key} AS text) IS NULL')
    with engine.connect() as db:
        items = db.execute(text(f'''
            SELECT {columns} FROM newplatform.{table} WHERE {condition}
            ORDER BY {order} LIMIT :size OFFSET :offset
        '''), params).mappings().all()
        total = db.execute(text(f'SELECT count(*) FROM newplatform.{table} WHERE {condition}'), params).scalar_one()
    return {'items': [dict(row) for row in items], 'total': total, 'page': page, 'pageSize': size,
            'totalPages': (total + size - 1) // size}


def save_entry(engine, actor_id, entry, expected_version):
    with engine.begin() as db:
        lock(db, "external-auth:configuration")
        connector = db.execute(text("""
            SELECT 1 FROM newplatform.auth_connector WHERE id=:connector AND status_cd='VALID'
        """), entry).scalar()
        if connector is None:
            return 'connector', None
        old = db.execute(text(f'SELECT {_ENTRY} FROM newplatform.auth_entry WHERE id=:id'), entry).mappings().first()
        if old is not None:
            if old['version'] != expected_version:
                return 'version', None
            if old['connectorId'] != entry['connector']:
                return 'binding', None
        row = db.execute(text(f"""
            INSERT INTO newplatform.auth_entry
                (id,connector_id,enabled,credential_location,credential_name,default_target,
                 target_allowlist_json,status_cd,row_version,created_at,updated_at)
            VALUES (:id,:connector,:enabled,:location,:name,:target,:allowlist,'VALID',1,now(),now())
            ON CONFLICT (id) DO UPDATE SET enabled=excluded.enabled,
                credential_location=excluded.credential_location,credential_name=excluded.credential_name,
                default_target=excluded.default_target,target_allowlist_json=excluded.target_allowlist_json,
                status_cd='VALID',row_version=auth_entry.row_version+1,updated_at=now()
            RETURNING {_ENTRY}
        """), entry).mappings().one()
        db.execute(text("""
            INSERT INTO newplatform.auth_config_event
                (id,actor_id,entity_type,entity_id,before_json,after_json,status_cd,row_version,created_at,updated_at)
            VALUES (:event,:actor,'ENTRY',:id,:before,:after,'VALID',1,now(),now())
        """), {'event': entry['event'], 'actor': actor_id, 'id': entry['id'],
               'before': json.dumps(dict(old) if old else {}, default=str),
               'after': json.dumps(dict(row), default=str)})
        return None, dict(row)



def save_connector(engine, actor_id, values, expected, adapter_available):
    with engine.begin() as db:
        lock(db, 'external-auth:configuration')
        lock(db, 'external-auth:connector:' + values['id'])
        if not db.execute(text("""
            SELECT 1 FROM newplatform.auth_business_system WHERE id=:id AND status_cd='VALID'
        """), values).scalar():
            return 'unregistered', None
        if values['enabled'] and not adapter_available:
            return 'adapter', None
        old = db.execute(text(f'SELECT {_CONNECTOR} FROM newplatform.auth_connector WHERE id=:id'),
                         values).mappings().first()
        if old and old['version'] != expected:
            return 'version', None
        new_root = values['mode'] == 'NEW_ROOT' and (not old or old['organizationBindingMode'] != 'NEW_ROOT')
        if values['mode'] == 'NEW_ROOT' and not new_root:
            values['root'] = old['rootOrgId']
        if old and (old['rootOrgId'], old['organizationBindingMode']) != (values['root'], values['mode']):
            if db.execute(text('SELECT 1 FROM newplatform.auth_external_org WHERE connector_id=:id LIMIT 1'),
                          values).scalar():
                return 'mapping', None
        if values['enabled'] and db.execute(text("""
            SELECT 1 FROM newplatform.auth_connector WHERE root_org_id=:root AND id<>:id
                AND enabled AND status_cd='VALID' LIMIT 1
        """), values).scalar():
            return 'duplicate', None
        if values['mode'] == 'EXISTING_ORG':
            root = db.execute(text("""
                SELECT parent_id FROM newplatform.iam_org WHERE id=:root AND enabled AND directory_present AND synced_at IS NOT NULL AND status_cd='VALID'
            """), values).first()
            if root is None:
                return 'missing-root', None
            if root.parent_id:
                return 'not-root', None
        elif new_root:
            db.execute(text("""
                INSERT INTO newplatform.iam_org
                    (id,name,org_type,directory_source,enabled,directory_present,synced_at,created_at,updated_at)
                VALUES (:root,:name,'EXTERNAL_SYSTEM','AUTH_CONNECTOR',TRUE,TRUE,now(),now(),now())
            """), values)
        db.execute(text("""
            INSERT INTO newplatform.auth_connector
                (id,code,name,enabled,verify_url,timeout_seconds,organization_binding_mode,root_org_id,
                 status_cd,row_version,created_at,updated_at)
            VALUES (:id,:id,:name,:enabled,:url,:timeout,:mode,:root,'VALID',1,now(),now())
            ON CONFLICT (id) DO UPDATE SET name=excluded.name,enabled=excluded.enabled,
                verify_url=excluded.verify_url,timeout_seconds=excluded.timeout_seconds,
                organization_binding_mode=excluded.organization_binding_mode,root_org_id=excluded.root_org_id,
                status_cd='VALID',row_version=auth_connector.row_version+1,updated_at=now()
        """), values)
        row = dict(db.execute(text(f'SELECT {_CONNECTOR} FROM newplatform.auth_connector WHERE id=:id'),
                              values).mappings().one())
        row['rootOrgName'] = None
        db.execute(text("""
            INSERT INTO newplatform.auth_config_event
                (id,actor_id,entity_type,entity_id,before_json,after_json,status_cd,row_version,created_at,updated_at)
            VALUES (:event,:actor,'CONNECTOR',:id,:before,:after,'VALID',1,now(),now())
        """), {'event': values['event'], 'actor': actor_id, 'id': values['id'],
               'before': json.dumps(dict(old) if old else {}, default=str), 'after': json.dumps(row, default=str)})
        return None, row

