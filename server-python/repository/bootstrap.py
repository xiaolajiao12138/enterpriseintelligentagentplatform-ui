from hashlib import sha256
from uuid import uuid4

from sqlalchemy import text


def lock(db, name):
    # 与 Java 共用 PostgreSQL 事务锁键，避免并行实例重复引导。
    key = int.from_bytes(sha256(name.encode()).digest()[:8], 'big', signed=True)
    db.execute(text('SELECT pg_advisory_xact_lock(:key)'), {'key': key})


def initialize_local_profile(db):
    lock(db, 'user:star')
    lock(db, 'principal:star')
    db.execute(text('''
        INSERT INTO newplatform.iam_principal (id, principal_type, created_at, updated_at)
        VALUES ('star', 'USER', CURRENT_TIMESTAMP, CURRENT_TIMESTAMP)
        ON CONFLICT (id) DO NOTHING
    '''))
    db.execute(text('''
        INSERT INTO newplatform.iam_user (id, user_name, display_name, enabled, profile_source,
            profile_synced_at, membership_synced_at, created_at, updated_at)
        SELECT 'star', 'star', '平台管理员', TRUE, 'LOCAL',
            CURRENT_TIMESTAMP, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP
        FROM newplatform.iam_principal
        WHERE id='star' AND principal_type='USER' AND status_cd='VALID'
        ON CONFLICT (id) DO NOTHING
    '''))


def assign_initial_roles(db, needs_member, user_id='star', *, administrator=True, preserve_member_history=False):
    member_added = False
    if needs_member:
        lock(db, 'role:platform-member')
        member_added = _assign(db, 'platform-member', False, user_id, preserve_history=preserve_member_history)
    admin_added = False
    if administrator:
        lock(db, 'role:platform-admin')
        admin_added = _assign(db, 'platform-admin', True, user_id)
    return member_added or admin_added


def _assign(db, role_id, admin, user_id, *, preserve_history=False):
    result = db.execute(text('''
        INSERT INTO newplatform.auth_role_assignment
            (id, role_id, subject_type, subject_user_id, org_scope, granted_by, created_at, updated_at)
        SELECT :id, r.id, 'USER', CAST(:user_id AS varchar), 'SELF', 'system:platform', CURRENT_TIMESTAMP, CURRENT_TIMESTAMP
        FROM newplatform.auth_role r
        WHERE r.id=:role_id AND r.enabled AND r.status_cd='VALID'
          AND (NOT :admin OR r.system_role='PLATFORM_ADMIN')
          AND NOT EXISTS (SELECT 1 FROM newplatform.auth_role_assignment a
              WHERE a.role_id=r.id AND a.subject_type='USER' AND a.subject_user_id=:user_id
                AND (:history OR a.status_cd='VALID'))
    '''), {'id': str(uuid4()), 'role_id': role_id, 'admin': admin, 'user_id': user_id, 'history': admin or preserve_history})
    return result.rowcount > 0
