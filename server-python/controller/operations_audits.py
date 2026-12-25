from fastapi import Request, Response

from service.local_session import SessionError
from service.attachment_migration import start_attachment_migration
from service.operations_audits import integrity, query_audits
from service.operations_usage import traces, usage
from service.retention import get_archives, get_policy, trigger_archive, update_policy


def mount_audits(router, engine, access, error, *, attachment_collector=None):
    def read(request, callback):
        try:
            return callback(access(request))
        except SessionError as exc:
            return error(request, exc, protected=True)

    @router.get('/operations/audit-records', operation_id='listOperationAuditRecords')
    @router.get('/operations/mcp-calls', operation_id='listOperationMcpCalls')
    def audits(request: Request, page: int | None = None, pageSize: int | None = None):
        return read(request, lambda actor: query_audits(engine, actor, request.query_params, page, pageSize,
                                                       mcp=request.url.path.endswith('/mcp-calls')))

    @router.get('/operations/audit-records.csv')
    def export(request: Request, includeDetails: bool = False):
        return read(request, lambda actor: Response(
            query_audits(engine, actor, request.query_params, export=includeDetails),
            media_type='text/csv;charset=UTF-8', headers={'Content-Disposition': 'attachment; filename=platform-audits.csv'}))

    @router.get('/operations/audit-records/{identifier}')
    def detail(identifier: str, request: Request):
        return read(request, lambda actor: query_audits(engine, actor, {}, identifier=identifier))

    @router.get('/operations/audit-integrity')
    def verify(request: Request):
        return read(request, lambda actor: integrity(engine, actor))

    @router.get('/operations/usage-records')
    def ledger(request: Request, page: int | None = None, pageSize: int | None = None):
        return read(request, lambda actor: usage(engine, actor, request.query_params, page, pageSize))

    @router.get('/operations/overview')
    def overview(request: Request):
        return read(request, lambda actor: usage(engine, actor, request.query_params, overview=True))

    @router.get('/operations/traces')
    def trace_list(request: Request, page: int | None = None, pageSize: int | None = None):
        return read(request, lambda actor: traces(engine, actor, request.query_params, page, pageSize))

    @router.get('/operations/retention')
    def retention_policy(request: Request):
        return read(request, lambda actor: get_policy(engine, actor))

    @router.put('/operations/retention')
    def retention_save(request: Request, body: dict):
        return read(request, lambda actor: update_policy(engine, actor, body))

    @router.post('/operations/retention/archive')
    def retention_archive(request: Request):
        return read(request, lambda actor: trigger_archive(engine, actor))

    @router.get('/operations/retention/archives')
    def retention_archives(request: Request, page: int | None = None, pageSize: int | None = None):
        return read(request, lambda actor: get_archives(engine, actor, page, pageSize))

    @router.post('/knowledge-attachment-migrations')
    def attachment_migrations(request: Request, body: dict | None = None):
        return read(request, lambda actor: start_attachment_migration(engine, actor, body, collector=attachment_collector))
