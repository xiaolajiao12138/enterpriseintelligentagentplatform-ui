import logging

from sqlalchemy.exc import SQLAlchemyError
from sqlalchemy.orm import Session

from repository.audit_chain import append_operation_audit
from repository.bootstrap import initialize_local_profile
from repository.identity import IdentityRepository
from repository.user_directory import users_by_id
from service.local_session import SessionError


def sync_organizations(engine, directory, actor):
    return run_directory(engine, directory, actor, 'ORGANIZATION_SYNC', 'ORGANIZATION_DIRECTORY',
                         lambda: directory.sync_departments(),
                         lambda result: ('ORGANIZATION_SYNC_BATCH', result['batchId'], '组织目录同步批次'))


def sync_users(engine, directory, actor):
    return run_directory(engine, directory, actor, 'USER_DIRECTORY_FULL_SYNC', 'USER_DIRECTORY_SYNC_BATCH',
                         lambda: directory.sync_users(actor['requestId']),
                         lambda result: ('USER_DIRECTORY_SYNC_BATCH', result['batchId'], '人员目录全量同步'))


def search_users(engine, directory, actor, **filters):
    return run_directory(engine, directory, actor, 'USER_DIRECTORY_SYNC', 'USER_DIRECTORY',
                         lambda: directory.search(actor=actor, **filters),
                         lambda _: ('USER_DIRECTORY', None, None), admin=False)


def refresh_user(engine, directory, actor, user_id):
    def work():
        if user_id == 'star':
            with Session(engine) as db, db.begin():
                if IdentityRepository(db).find_user_profile(user_id) is None:
                    initialize_local_profile(db)
            profile = users_by_id(engine, [user_id])
            if not profile or not profile[0]['enabled']:
                raise SessionError(403, 'USER_DISABLED', '本地管理员已停用')
            return profile[0]
        local = users_by_id(engine, [user_id])
        if local and local[0]['profileSource'] == 'AUTH_CONNECTOR':
            if not local[0]['enabled'] or not local[0]['externalAuthAvailable']:
                raise SessionError(403, 'USER_DISABLED', '外部认证用户或来源当前不可用')
            return local[0]
        if directory is None:
            raise SessionError(424, 'USERHUB_NOT_CONFIGURED', '请配置用户中心服务地址、认证方式及数据库凭证引用')
        directory.resolve('userId', user_id)
        return users_by_id(engine, [user_id])[0]

    return run_directory(engine, directory, actor, 'USER_REFRESH', 'USER', work,
                         lambda result: ('USER', result['id'], result['name']), admin=False,
                         requires_directory=False, name_source='BUSINESS_RECORD')


def run_directory(engine, directory, actor, action, module, work, target_for, *, admin=True,
                  requires_directory=True, name_source='SYSTEM_TASK'):
    try:
        if admin and not actor['platformAdmin']:
            raise SessionError(403, 'PERMISSION_DENIED', '需要平台管理权限')
        if requires_directory and directory is None:
            raise SessionError(424, 'USERHUB_NOT_CONFIGURED', '请配置用户中心服务地址、认证方式及数据库凭证引用')
        result = work()
    except SessionError as error:
        audit(engine, actor, action, (module, None, None), error)
        raise
    audit(engine, actor, action, target_for(result), None, name_source=name_source)
    return result


def audit(engine, actor, action, target_data, error, *, name_source='SYSTEM_TASK'):
    module, identifier, name = target_data
    target = {'type': module, 'id': identifier, 'name': name, 'recordVersion': None, 'publishedVersion': None,
              'nameSource': name_source if name is not None else None}
    outcome = 'SUCCEEDED' if error is None else 'DENIED' if error.status == 403 else 'FAILED'
    operation = {'schemaVersion': 1, 'actorName': actor['displayName'], 'target': target, 'outcome': outcome,
                 'errorCode': error.code if error else None,
                 **dict.fromkeys(('changes', 'changedFields', 'dependencies', 'assignment', 'bundles', 'affectedAudiences', 'maintenance'))}
    try:
        with engine.begin() as db:
            append_operation_audit(db, actor, action, operation, {'errorCode': error.code} if error else {})
    except (SQLAlchemyError, ValueError) as exc:
        logging.getLogger(__name__).warning('管理操作审计写入失败 requestId=%s action=%s errorType=%s', actor['requestId'], action, type(exc).__name__)

