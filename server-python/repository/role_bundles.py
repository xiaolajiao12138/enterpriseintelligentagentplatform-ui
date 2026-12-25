from sqlalchemy import text


def bundle_states(db, ids, labels):
    if not ids:
        return {}
    rows = db.execute(text('''
        WITH selected AS (SELECT id,name,row_version FROM newplatform.auth_resource_bundle
                          WHERE status_cd='VALID' AND id=ANY(:ids))
        SELECT b.id,b.name,b.row_version,'BUNDLE' AS kind,NULL::text AS member_id,
               NULL::text AS member_type,NULL::text AS member_name,-1 AS ordinal FROM selected b
        UNION ALL
        SELECT b.id,b.name,b.row_version,'RESOURCE',r.id,r.resource_type,
               COALESCE(d.name,(SELECT h.name FROM newplatform.asset_revision h
                 WHERE h.resource_id=r.id AND h.revision_kind='DRAFT' AND h.status_cd='DELETED'
                 ORDER BY h.updated_at DESC,h.id LIMIT 1),p.name,''),i.ordinal
        FROM selected b JOIN newplatform.auth_bundle_item i ON i.bundle_id=b.id AND i.status_cd='VALID'
        JOIN newplatform.asset_resource r ON r.id=i.resource_id AND r.status_cd='VALID'
        LEFT JOIN newplatform.asset_revision d ON d.resource_id=r.id AND d.revision_kind='DRAFT' AND d.status_cd='VALID'
        LEFT JOIN newplatform.asset_revision p ON p.id=r.published_revision_id
        UNION ALL
        SELECT b.id,b.name,b.row_version,'MENU',m.menu_id,NULL,NULL,m.ordinal
        FROM selected b JOIN newplatform.auth_bundle_menu m ON m.bundle_id=b.id AND m.status_cd='VALID'
        ORDER BY id,kind,ordinal,member_id
    '''), {'ids': ids}).all()
    result = {}
    for row in rows:
        state = result.setdefault(row.id, {'id': row.id, 'name': row.name, 'version': row.row_version,
                                            'resources': [], 'menus': []})
        if row.kind == 'RESOURCE':
            state['resources'].append({'id': row.member_id, 'type': row.member_type, 'name': row.member_name})
        elif row.kind == 'MENU':
            state['menus'].append({'id': row.member_id, 'name': labels.get(row.member_id, '')})
    return result


def role_bindings(db, role_id):
    return db.execute(text('''SELECT b.id AS "bundleId",b.name AS "bundleName",
        ARRAY(SELECT action_code FROM newplatform.auth_role_bundle_action a
              WHERE a.role_id=:id AND a.bundle_id=b.id AND a.status_cd='VALID' ORDER BY action_code) AS actions
        FROM newplatform.auth_role_bundle rb JOIN newplatform.auth_resource_bundle b
        ON b.id=rb.bundle_id AND b.status_cd='VALID'
        WHERE rb.role_id=:id AND rb.status_cd='VALID' ORDER BY b.name,b.id'''), {'id': role_id}).mappings().all()


def replace_bindings(db, role_id, bindings):
    for table in ('auth_role_bundle_action', 'auth_role_bundle'):
        db.execute(text(f"UPDATE newplatform.{table} SET status_cd='DELETED',row_version=row_version+1,"
                        "updated_at=CURRENT_TIMESTAMP WHERE role_id=:id AND status_cd='VALID'"), {'id': role_id})
    for binding in bindings:
        params = {'id': role_id, 'bundle': binding['bundleId']}
        db.execute(text('''INSERT INTO newplatform.auth_role_bundle (role_id,bundle_id,created_at,updated_at)
            VALUES (:id,:bundle,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP) ON CONFLICT (role_id,bundle_id)
            DO UPDATE SET status_cd='VALID',row_version=auth_role_bundle.row_version+1,updated_at=CURRENT_TIMESTAMP'''), params)
        for action in binding['actions']:
            db.execute(text('''INSERT INTO newplatform.auth_role_bundle_action (role_id,bundle_id,action_code,created_at,updated_at)
                VALUES (:id,:bundle,:action,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP) ON CONFLICT (role_id,bundle_id,action_code)
                DO UPDATE SET status_cd='VALID',row_version=auth_role_bundle_action.row_version+1,updated_at=CURRENT_TIMESTAMP'''),
                {**params, 'action': action})


def role_audience(db, role_id):
    return db.execute(text('''SELECT g.id,g.subject_type,g.org_scope,
        COALESCE(g.subject_user_id,g.subject_org_id) AS subject_id,
        COALESCE(NULLIF(BTRIM(CASE WHEN g.subject_type='USER' THEN u.display_name ELSE o.name END),''),
                 COALESCE(g.subject_user_id,g.subject_org_id)) AS subject_name
        FROM newplatform.auth_role_assignment g
        LEFT JOIN newplatform.iam_user u ON g.subject_type='USER' AND u.id=g.subject_user_id
            AND (u.profile_synced_at IS NOT NULL OR u.profile_source='AUTH_CONNECTOR')
        LEFT JOIN newplatform.iam_org o ON g.subject_type='ORG' AND o.id=g.subject_org_id AND o.synced_at IS NOT NULL
        WHERE g.role_id=:id AND g.status_cd='VALID' ORDER BY g.created_at,g.id'''), {'id': role_id}).all()
