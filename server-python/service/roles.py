from repository.roles import list_assignments, list_roles
from service.local_session import SessionError


def require_admin(actor):
    if not actor['platformAdmin']:
        raise SessionError(403, 'PERMISSION_DENIED', '仅平台管理员可维护角色及角色分配')


def role_catalog(engine, actor):
    require_admin(actor)
    return list_roles(engine)


def role_assignments(engine, actor, role_id, subject_type, subject_id):
    require_admin(actor)
    return list_assignments(engine, role_id, subject_type, subject_id)
