from datetime import datetime, timezone

from sqlalchemy import text


def import_legacy_snapshot(engine, snapshot: dict) -> dict:
    """将离线历史快照幂等导入目标 PostgreSQL（仅用于隔离测试库或显式离线迁移）。"""
    if not isinstance(snapshot, dict):
        raise ValueError('snapshot must be a dict')
    now = datetime.now(timezone.utc)
    counts = {'orgs': 0, 'users': 0, 'roles': 0}
    with engine.begin() as db:
        for org in snapshot.get('orgs', []):
            res = db.execute(text("""INSERT INTO newplatform.iam_org
                (id,name,org_type,directory_source,enabled,directory_present,synced_at,created_at,updated_at)
                VALUES (:id,:name,:orgType,'USERHUB',TRUE,TRUE,:now,:now,:now)
                ON CONFLICT (id) DO NOTHING"""),
                {'id': org['id'], 'name': org['name'], 'orgType': org.get('orgType', 'DEPARTMENT'), 'now': now})
            counts['orgs'] += res.rowcount or 0
        for user in snapshot.get('users', []):
            db.execute(text("""INSERT INTO newplatform.iam_principal (id,principal_type,created_at,updated_at)
                VALUES (:id,'USER',:now,:now) ON CONFLICT (id) DO NOTHING"""), {'id': user['id'], 'now': now})
            res = db.execute(text("""INSERT INTO newplatform.iam_user
                (id,display_name,enabled,profile_synced_at,created_at,updated_at)
                VALUES (:id,:displayName,TRUE,:now,:now,:now)
                ON CONFLICT (id) DO NOTHING"""),
                {'id': user['id'], 'displayName': user['displayName'], 'now': now})
            counts['users'] += res.rowcount or 0
        for role in snapshot.get('roles', []):
            res = db.execute(text("""INSERT INTO newplatform.iam_role
                (id,name,description,enabled,status_cd,row_version,created_at,updated_at)
                VALUES (:id,:name,:description,TRUE,'VALID',1,:now,:now)
                ON CONFLICT (id) DO NOTHING"""),
                {'id': role['id'], 'name': role['name'], 'description': role.get('description', ''), 'now': now})
            counts['roles'] += res.rowcount or 0
    return counts
