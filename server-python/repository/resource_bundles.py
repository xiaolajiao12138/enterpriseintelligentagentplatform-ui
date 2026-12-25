from sqlalchemy import text

from repository.model_resources import GRANTS


def bundles(db, identifier=None, query=''):
    return [dict(row) for row in db.execute(text("""
        SELECT b.id,b.name,b.description,b.created_by AS "createdBy",b.business_updated_at AS "updatedAt",
          b.row_version AS "recordVersion",
          ARRAY(SELECT resource_id FROM newplatform.auth_bundle_item i WHERE i.bundle_id=b.id
              AND i.status_cd='VALID' AND i.snapshot_member ORDER BY ordinal,resource_id) AS "resourceIds",
          ARRAY(SELECT menu_id FROM newplatform.auth_bundle_menu m WHERE m.bundle_id=b.id
              AND m.status_cd='VALID' ORDER BY ordinal,menu_id) AS "menuIds"
        FROM newplatform.auth_resource_bundle b WHERE b.status_cd='VALID'
          AND (CAST(:id AS text) IS NULL OR b.id=:id)
          AND strpos(lower(b.id || ' ' || b.name || ' ' || b.description),lower(:q))>0
        ORDER BY b.created_at,b.id
    """), {'id': identifier, 'q': query}).mappings()]


def audiences(db, identifier):
    return [dict(row) for row in db.execute(text(f"""
        SELECT DISTINCT g.id,g.bundle_id AS "bundleId",g.subject_type AS "subjectType",
            COALESCE(g.subject_user_id,g.subject_org_id) AS "subjectId",g.org_scope AS "orgScope",
            g.action_code AS action,g.source_type AS type,g.role_id AS "roleId"
        FROM ({GRANTS}) g WHERE g.bundle_id=:id AND (
            (g.subject_type='USER' AND EXISTS (SELECT 1 FROM newplatform.iam_user u WHERE u.id=g.subject_user_id
              AND u.status_cd='VALID' AND (u.profile_synced_at IS NOT NULL OR u.profile_source='AUTH_CONNECTOR')))
            OR (g.subject_type='ORG' AND EXISTS (SELECT 1 FROM newplatform.iam_org o WHERE o.id=g.subject_org_id
              AND o.status_cd='VALID' AND o.synced_at IS NOT NULL)))
        UNION ALL
        SELECT k.id,kb.bundle_id,'ORG',k.owner_org_id,'SELF','USE','API_KEY_BUNDLE',''
        FROM newplatform.open_api_key k JOIN newplatform.open_api_key_bundle kb
          ON kb.key_id=k.id AND kb.status_cd='VALID'
        WHERE kb.bundle_id=:id AND k.status_cd='VALID' AND k.enabled AND k.revoked_at IS NULL
          AND (k.expires_at IS NULL OR k.expires_at>now())
        ORDER BY "subjectType","subjectId",id,action
    """), {'id': identifier}).mappings()]


def replace_members(db, identifier, resources, menus):
    for table, field, items in (('auth_bundle_item', 'resource_id', resources), ('auth_bundle_menu', 'menu_id', menus)):
        snapshot = ',snapshot_member' if field == 'resource_id' else ''
        truth = ',TRUE' if snapshot else ''
        restore = ',snapshot_member=TRUE' if snapshot else ''
        db.execute(text(f"""UPDATE newplatform.{table} SET status_cd='DELETED',row_version=row_version+1,updated_at=now()
            WHERE bundle_id=:id AND status_cd='VALID' AND NOT {field}=ANY(:items)"""), {'id': identifier, 'items': items})
        db.execute(text(f"""
            INSERT INTO newplatform.{table} (bundle_id,{field},ordinal{snapshot},created_at,updated_at)
            SELECT :id,v,ordinal-1{truth},now(),now() FROM unnest(CAST(:items AS text[])) WITH ORDINALITY AS t(v,ordinal)
            ON CONFLICT(bundle_id,{field}) DO UPDATE SET status_cd='VALID',ordinal=excluded.ordinal,
              row_version={table}.row_version+1,updated_at=now(){restore}
        """), {'id': identifier, 'items': items})


def grants(db, *, bundle=None, identifier=None):
    return [dict(row) for row in db.execute(text("""
        SELECT g.id,g.bundle_id AS "bundleId",g.subject_type AS "subjectType",
          COALESCE(g.subject_user_id,g.subject_org_id) AS "subjectId",g.org_scope AS "orgScope",
          g.granted_by AS "grantedBy",g.granted_at AS "createdAt",
          ARRAY(SELECT action_code FROM newplatform.auth_bundle_grant_action a WHERE a.grant_id=g.id
            AND a.status_cd='VALID' AND a.snapshot_member ORDER BY ordinal,action_code) AS actions
        FROM newplatform.auth_bundle_grant g WHERE g.status_cd='VALID'
          AND (CAST(:bundle AS text) IS NULL OR g.bundle_id=:bundle)
          AND (CAST(:id AS text) IS NULL OR g.id=:id)
        ORDER BY g.created_at,g.id
    """), {'bundle': bundle, 'id': identifier}).mappings()]


def insert_grant(db, data):
    db.execute(text("""
        INSERT INTO newplatform.auth_bundle_grant
          (id,bundle_id,subject_type,subject_user_id,subject_org_id,org_scope,granted_by,granted_at,created_at,updated_at)
        VALUES (:id,:bundleId,:subjectType,:user,:org,:orgScope,:grantedBy,:createdAt,now(),now())
    """), {**data, 'user': data['subjectId'] if data['subjectType'] == 'USER' else None,
           'org': data['subjectId'] if data['subjectType'] == 'ORG' else None})
    db.execute(text("""
        INSERT INTO newplatform.auth_bundle_grant_action
          (grant_id,action_code,ordinal,snapshot_member,created_at,updated_at)
        SELECT :id,v,ordinal-1,TRUE,now(),now() FROM unnest(CAST(:actions AS text[])) WITH ORDINALITY AS t(v,ordinal)
    """), data)


def retire_grants(db, identifiers):
    db.execute(text("""UPDATE newplatform.auth_bundle_grant SET status_cd='DELETED',row_version=row_version+1,
        updated_at=now() WHERE id=ANY(:ids) AND status_cd='VALID'"""), {'ids': identifiers})
