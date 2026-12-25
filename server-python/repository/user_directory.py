from datetime import timezone

from sqlalchemy import text

from repository.organization_directory import SCOPE
from service.local_session import SessionError


PROFILES = '''
    WITH RECURSIVE targets AS (
        SELECT u.*, wanted.ordinality FROM unnest(CAST(:ids AS text[])) WITH ORDINALITY wanted(id,ordinality)
        JOIN newplatform.iam_user u ON u.id=wanted.id
        WHERE u.status_cd='VALID' AND (u.profile_synced_at IS NOT NULL OR u.profile_source='AUTH_CONNECTOR')
    ), memberships AS (
        SELECT m.user_id,o.id,o.parent_id,m.ordinal FROM targets u
        JOIN newplatform.iam_user_org m ON m.user_id=u.id AND m.status_cd='VALID'
        JOIN newplatform.iam_org o ON o.id=m.org_id AND o.enabled AND o.directory_present
            AND o.synced_at IS NOT NULL AND o.status_cd='VALID'
    ), ancestors(user_id,id,parent_id,path) AS (
        SELECT user_id,id,parent_id,ARRAY[id::text] FROM memberships
        UNION ALL SELECT a.user_id,o.id,o.parent_id,a.path || o.id::text FROM ancestors a
        JOIN newplatform.iam_org o ON o.id=a.parent_id AND o.enabled AND o.directory_present
            AND o.synced_at IS NOT NULL AND o.status_cd='VALID' WHERE NOT o.id::text=ANY(a.path)
    ), effective AS (
        SELECT u.id AS user_id,r.id AS role_id,r.code,r.name,r.system_role
        FROM targets u CROSS JOIN newplatform.auth_role r
        WHERE r.enabled AND r.status_cd='VALID' AND EXISTS (
            SELECT 1 FROM newplatform.auth_role_assignment g WHERE g.role_id=r.id AND g.status_cd='VALID' AND (
                (g.subject_type='USER' AND g.subject_user_id=u.id) OR (g.subject_type='ORG' AND EXISTS (
                    SELECT 1 FROM ancestors a WHERE a.user_id=u.id AND a.id=g.subject_org_id
                        AND (g.org_scope='SUBTREE' OR cardinality(a.path)=1)
                ))
            )
        )
    )
    SELECT u.id,u.display_name AS name,u.display_name AS "displayName",u.profile_source AS "profileSource",
           u.last_login_connector_code AS "lastLoginConnectorCode",u.last_login_entry_code AS "lastLoginEntryCode",
           u.last_login_at AS "lastLoginAt",EXISTS(SELECT 1 FROM newplatform.auth_external_identity i
               JOIN newplatform.auth_connector c ON c.id=i.connector_id WHERE i.platform_user_id=u.id AND i.enabled
               AND i.status_cd='VALID' AND c.enabled AND c.status_cd='VALID') AS "externalAuthAvailable",
           u.enabled,u.user_name AS "userName",u.work_no AS "workNo",u.phone,u.email,u.tel_phone AS "telPhone",
           u.sex,u.state,u.deleted,u.company_ids AS "companyIds",u.company_names AS "companyNames",
           u.position_ids AS "positionIds",u.position_names AS "positionNames",
           u.profile_synced_at AS "profileSyncedAt",u.membership_synced_at AS "membershipSyncedAt",
           ARRAY(SELECT id FROM memberships m WHERE m.user_id=u.id ORDER BY ordinal,id) AS "orgIds",
           ARRAY(SELECT DISTINCT code FROM effective e WHERE e.user_id=u.id) AS roles,
           ARRAY(SELECT c.capability FROM effective e JOIN newplatform.auth_role_capability c ON c.role_id=e.role_id
               WHERE e.user_id=u.id AND c.status_cd='VALID') AS capabilities,
           COALESCE((SELECT json_object_agg(code,name) FROM effective e WHERE e.user_id=u.id),'{}'::json) AS "roleNames",
           EXISTS(SELECT 1 FROM effective e WHERE e.user_id=u.id AND e.system_role='PLATFORM_ADMIN') AS "platformAdmin"
    FROM targets u ORDER BY u.ordinality
'''


def users_by_id(engine, ids):
    if not ids:
        return []
    with engine.connect() as db:
        rows = [dict(row) for row in db.execute(text(PROFILES), {'ids': ids}).mappings()]
    return format_profiles(rows)


def user_page(engine, actor, *, query, org, role, enabled, page, page_size):
    params = {'roots': [org] if org is not None else actor['orgIds'], 'actor_roots': actor['orgIds'],
              'org': org, 'q': query, 'role': role, 'enabled': enabled,
              'limit': page_size, 'offset': ((page or 1) - 1) * (page_size or 20)}
    where = ["u.status_cd='VALID' AND (u.profile_synced_at IS NOT NULL OR u.profile_source='AUTH_CONNECTOR')"]
    if org is not None or not actor['platformAdmin']:
        where.append("EXISTS (SELECT 1 FROM newplatform.iam_user_org m JOIN scope s ON s.id=m.org_id WHERE m.user_id=u.id AND m.status_cd='VALID')")
    if query is not None:
        where.append("STRPOS(LOWER(COALESCE(u.display_name,'') || ' ' || u.id || ' ' || COALESCE(u.user_name,'') || ' ' || COALESCE(u.work_no,'')),LOWER(:q))>0")
    if enabled is not None:
        where.append('u.enabled=:enabled')
    targets = 'SELECT u.*,row_number() OVER (ORDER BY created_at,id) AS ordinality FROM newplatform.iam_user u WHERE ' + ' AND '.join(where)
    # 角色条件要在分页前计算，避免过滤掉本页之外的匹配记录。
    shared = SCOPE + ', targets AS (' + targets + '), memberships AS (' + PROFILES.split('), memberships AS (', 1)[1].split('    SELECT u.id,u.display_name', 1)[0]
    projection = '    SELECT u.id,u.display_name' + PROFILES.split('    SELECT u.id,u.display_name', 1)[1]
    if role is not None:
        projection = projection.replace('FROM targets u ORDER BY', 'FROM targets u WHERE EXISTS(SELECT 1 FROM effective e WHERE e.user_id=u.id AND e.code=:role) ORDER BY')
    with engine.connect() as db:
        if org is not None and not actor['platformAdmin']:
            allowed = db.execute(text(SCOPE + ' SELECT EXISTS(SELECT 1 FROM scope WHERE id=:org)'),
                                 {**params, 'roots': params['actor_roots']}).scalar_one()
            if not allowed:
                raise SessionError(403, 'PERMISSION_DENIED', '组织不在当前组织范围：' + org)
        if page is not None:
            total_sql = 'SELECT count(*) FROM targets u'
            if role is not None:
                total_sql += ' WHERE EXISTS(SELECT 1 FROM effective e WHERE e.user_id=u.id AND e.code=:role)'
            total = db.execute(text(shared + total_sql), params).scalar_one()
            projection += ' LIMIT :limit OFFSET :offset'
        rows = format_profiles([dict(row) for row in db.execute(text(shared + projection), params).mappings()])
    if page is None:
        return rows
    return {'items': rows, 'total': total, 'page': page, 'pageSize': page_size,
            'totalPages': (total + page_size - 1) // page_size}


def format_profiles(rows):
    for row in rows:
        for key in ('lastLoginAt', 'profileSyncedAt', 'membershipSyncedAt'):
            value = row[key]
            if value is None:
                row[key] = ''
                continue
            precision = 'seconds' if not value.microsecond else 'milliseconds' if value.microsecond % 1000 == 0 else 'microseconds'
            row[key] = value.astimezone(timezone.utc).isoformat(timespec=precision).replace('+00:00', 'Z')
    return rows
