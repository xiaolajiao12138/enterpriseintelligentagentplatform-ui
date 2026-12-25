from datetime import timezone

from sqlalchemy import Engine, text


def list_roles(engine: Engine) -> list[dict]:
    # 同一条查询读取角色、能力及资源包，保持 Java 响应中的数组排序。
    with engine.connect() as connection:
        rows = connection.execute(text('''
            SELECT r.id, r.code, r.name, r.description, r.enabled, r.system_role AS "systemRole",
                   r.row_version AS "recordVersion",
                   ARRAY(SELECT c.capability FROM newplatform.auth_role_capability c
                         WHERE c.role_id=r.id AND c.status_cd='VALID' ORDER BY c.capability) AS capabilities,
                   COALESCE((SELECT json_agg(json_build_object(
                       'bundleId', b.id, 'bundleName', b.name, 'actions', ARRAY(
                           SELECT a.action_code FROM newplatform.auth_role_bundle_action a
                           WHERE a.role_id=r.id AND a.bundle_id=b.id AND a.status_cd='VALID'
                           ORDER BY a.action_code)) ORDER BY b.name,b.id)
                       FROM newplatform.auth_role_bundle rb JOIN newplatform.auth_resource_bundle b
                       ON b.id=rb.bundle_id AND b.status_cd='VALID'
                       WHERE rb.role_id=r.id AND rb.status_cd='VALID'), '[]'::json) AS bundles
            FROM newplatform.auth_role r WHERE r.status_cd='VALID' ORDER BY r.created_at,r.id
        ''')).mappings()
        return [dict(row) for row in rows]


def list_assignments(engine, role_id, subject_type, subject_id):
    with engine.connect() as connection:
        rows = connection.execute(text('''
            SELECT g.id, g.role_id AS "roleId", r.name AS "roleName", g.subject_type AS "subjectType",
                   COALESCE(g.subject_user_id,g.subject_org_id) AS "subjectId",
                   COALESCE(NULLIF(trim(CASE WHEN g.subject_type='USER' THEN u.display_name ELSE o.name END),''),
                            COALESCE(g.subject_user_id,g.subject_org_id)) AS "subjectName",
                   g.org_scope AS "orgScope", g.granted_by AS "grantedBy", g.created_at AS "createdAt"
            FROM newplatform.auth_role_assignment g JOIN newplatform.auth_role r ON r.id=g.role_id
            LEFT JOIN newplatform.iam_user u ON g.subject_type='USER' AND u.id=g.subject_user_id
                AND (u.profile_synced_at IS NOT NULL OR u.profile_source='AUTH_CONNECTOR')
            LEFT JOIN newplatform.iam_org o ON g.subject_type='ORG' AND o.id=g.subject_org_id AND o.synced_at IS NOT NULL
            WHERE g.status_cd='VALID' AND (:role_id='' OR g.role_id=:role_id)
              AND (:subject_type='' OR g.subject_type=:subject_type)
              AND (:subject_id='' OR COALESCE(g.subject_user_id,g.subject_org_id)=:subject_id)
            ORDER BY g.created_at,g.id
        '''), {'role_id': role_id, 'subject_type': subject_type, 'subject_id': subject_id}).mappings()
        result = []
        for record in rows:
            row = dict(record)
            value = row['createdAt'].astimezone(timezone.utc)
            precision = 'seconds' if not value.microsecond else 'milliseconds' if value.microsecond % 1000 == 0 else 'microseconds'
            row['createdAt'] = value.isoformat(timespec=precision).replace('+00:00', 'Z')
            result.append(row)
        return result
