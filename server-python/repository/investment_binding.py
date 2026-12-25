import json
from uuid import uuid4

from sqlalchemy import text

from repository.bootstrap import lock
from repository.investment_auth import uses_cookie


# 与 Java Mapper 一次性匹配目录、已有绑定及账号状态。
CANDIDATES = text("""
WITH requested AS (
    SELECT login_name, userhub_user_id
    FROM json_to_recordset(CAST(:requested AS json)) AS r(login_name text, userhub_user_id text)
), directory_candidates AS (
        SELECT r.login_name, COUNT(u.id) AS match_count, MIN(u.id) AS user_id
        FROM requested r
        LEFT JOIN newplatform.iam_user u
        ON u.profile_source='USERHUB' AND u.profile_synced_at IS NOT NULL AND u.status_cd='VALID'
        AND u.user_name=r.login_name AND (r.userhub_user_id IS NULL OR u.id=r.userhub_user_id)
        GROUP BY r.login_name
        ), matched AS (
        SELECT r.login_name, r.userhub_user_id, c.match_count,
        e.id AS binding_id, e.enabled AS binding_enabled, e.status_cd AS binding_status,
        COALESCE(e.platform_user_id, CASE WHEN c.match_count=1 THEN c.user_id END) AS platform_user_id
        FROM requested r JOIN directory_candidates c ON c.login_name=r.login_name
        LEFT JOIN newplatform.auth_external_identity e
        ON e.connector_id='investment' AND e.external_subject_id=r.login_name
        )
        SELECT m.login_name AS "investmentLoginName", m.platform_user_id AS "platformUserId",
        CASE
        WHEN m.binding_id IS NOT NULL AND (NOT m.binding_enabled OR m.binding_status<>'VALID')
        THEN 'BINDING_UNAVAILABLE'
        WHEN m.binding_id IS NOT NULL AND m.userhub_user_id IS NOT NULL AND m.userhub_user_id<>m.platform_user_id
        THEN 'OWNER_CONFLICT'
        WHEN m.binding_id IS NULL AND m.match_count=0 THEN 'USER_NOT_FOUND'
        WHEN m.binding_id IS NULL AND m.match_count>1 THEN 'USER_AMBIGUOUS'
        WHEN u.id IS NULL OR p.id IS NULL THEN 'USER_UNAVAILABLE'
        WHEN EXISTS (
        SELECT 1 FROM newplatform.auth_external_identity other
        WHERE other.connector_id='investment' AND other.platform_user_id=m.platform_user_id
        AND other.external_subject_id<>m.login_name AND other.status_cd='VALID'
        ) THEN 'OWNER_CONFLICT'
        WHEN m.binding_id IS NOT NULL THEN 'ALREADY_BOUND'
        ELSE 'CREATABLE'
        END AS outcome
        FROM matched m
        LEFT JOIN newplatform.iam_user u ON u.id=m.platform_user_id AND u.enabled AND u.status_cd='VALID'
        LEFT JOIN newplatform.iam_principal p ON p.id=m.platform_user_id AND p.principal_type='USER' AND
        p.status_cd='VALID'
        ORDER BY m.login_name
""")


def bind_identities(engine, requested):
    with engine.begin() as db:
        lock(db, 'external-auth:connector:investment')
        config = db.execute(text("""
            SELECT code, verify_url, enabled, status_cd
            FROM newplatform.auth_connector WHERE id='investment'
        """)).mappings().first()
        if not config or not config['enabled'] or config['status_cd'] != 'VALID':
            return 'disabled', []
        if not uses_cookie(config):
            return 'protocol', []
        items = [dict(row) for row in db.execute(
            CANDIDATES, {'requested': json.dumps(requested, ensure_ascii=False)}).mappings()]
        inserts = []
        for item in items:
            if item['outcome'] == 'CREATABLE':
                item['outcome'] = 'BOUND'
                inserts.append({'id': str(uuid4()), 'subject': item['investmentLoginName'],
                                'platform_user': item['platformUserId']})
        if inserts:
            db.execute(text("""
                INSERT INTO newplatform.auth_external_identity
                    (id,connector_id,external_subject_id,platform_user_id,enabled,last_login_at,
                     status_cd,row_version,created_at,updated_at)
                SELECT id,'investment',subject,platform_user,TRUE,TIMESTAMPTZ '-infinity','VALID',1,now(),now()
                FROM json_to_recordset(CAST(:rows AS json)) AS r(id text, subject text, platform_user text)
            """), {'rows': json.dumps(inserts, ensure_ascii=False)})
        return None, items

