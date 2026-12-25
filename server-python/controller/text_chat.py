import asyncio

from fastapi.responses import StreamingResponse

from repository.text_chat import read_events
from service.directory_management import audit
from service.local_session import SessionError
from service.text_chat import TextChat


def mount_chat(
    router,
    sessions,
    model,
    access,
    error,
    *,
    tools=None,
    max_tool_rounds=4,
    search_index=None,
    creation_service=None,
    http_allowed_origins=None,
    credential_encryption_key=None,
    gims_config=None,
    http_transport=None,
    mcp_transport=None,
    project_authorizer=None,
):
    from fastapi import Request

    chat = TextChat(
        sessions.engine,
        model,
        tools=tools,
        max_tool_rounds=max_tool_rounds,
        search_index=search_index,
        creation_service=creation_service,
        http_allowed_origins=http_allowed_origins,
        credential_encryption_key=credential_encryption_key,
        gims_config=gims_config,
        http_transport=http_transport,
        mcp_transport=mcp_transport,
        project_authorizer=project_authorizer,
    )

    def get(request, callback):
        try:
            return callback(access(request))
        except SessionError as exc:
            return error(request, exc, protected=True)

    def audited(actor, action, identifier, callback):
        try:
            result = callback()
        except SessionError as exc:
            audit(chat.engine, actor, action, ('SESSION', None, None), exc)
            raise
        audit(chat.engine, actor, action, ('SESSION', identifier or result['id'], None), None)
        return result

    @router.post('/sessions')
    def create_session(body: dict, request: Request):
        return get(request, lambda actor: audited(actor, 'SESSION_CREATED', None, lambda: chat.create(actor, body)))

    @router.get('/sessions')
    def sessions_list(request: Request, page: int | None = None, pageSize: int | None = None,
                      q: str = '', kind: str = '', resourceId: str = '', pinnedFirst: bool = True):
        return get(request, lambda actor: chat.list(actor, page, pageSize, q, kind, resourceId, pinnedFirst))

    @router.get('/sessions/{identifier}')
    def session_detail(identifier: str, request: Request):
        return get(request, lambda actor: chat.read(actor, identifier, 'session'))

    @router.put('/sessions/{identifier}')
    def update_session(identifier: str, body: dict, request: Request):
        return get(request, lambda actor: audited(actor, 'SESSION_METADATA_UPDATED', identifier,
                                                   lambda: chat.update_session(actor, identifier, body)))

    @router.delete('/sessions/{identifier}')
    def delete_session(identifier: str, request: Request):
        return get(request, lambda actor: audited(actor, 'SESSION_DELETED', identifier,
                                                   lambda: chat.delete_session(actor, identifier)))

    @router.get('/sessions/{identifier}/messages')
    def session_messages(identifier: str, request: Request):
        return get(request, lambda actor: audited(actor, 'SESSION_MESSAGES_READ', identifier,
                                                   lambda: chat.read(actor, identifier, 'messages')))

    @router.get('/sessions/{identifier}/requests/{key}')
    def accepted_request(identifier: str, key: str, request: Request):
        return get(request, lambda actor: chat.request(actor, identifier, key))

    @router.get('/runs')
    def runs_list(request: Request, sessionId: str = '', resourceId: str = '', status: str = '', kind: str = '',
                  q: str = '', page: int | None = None, pageSize: int | None = None):
        return get(request, lambda actor: chat.list_runs(actor, sessionId, resourceId, status, kind, q, page, pageSize))

    @router.get('/runs/{identifier}')
    def run_detail(identifier: str, request: Request):
        return get(request, lambda actor: chat.read(actor, identifier, 'run'))

    @router.post('/interactions/{identifier}/responses')
    async def respond(identifier: str, body: dict, request: Request):
        try:
            actor = await asyncio.to_thread(access, request)
            result, work = await asyncio.to_thread(chat.submit_response, actor, identifier, body)
            if work is not None:
                chat.schedule(actor, result['runId'], work)
            return result
        except SessionError as exc:
            return error(request, exc, protected=True)

    @router.post('/runs/{identifier}/cancel')
    async def cancel_run(identifier: str, request: Request):
        try:
            actor = await asyncio.to_thread(access, request)
            result = await asyncio.to_thread(chat.cancel, actor, identifier)
            task = chat.tasks.get(identifier)
            if task and result['status'] == 'CANCELLED':
                task.cancel()
            return result
        except SessionError as exc:
            return error(request, exc, protected=True)

    @router.post('/sessions/{identifier}/runs')
    async def submit(identifier: str, body: dict, request: Request):
        try:
            actor = await asyncio.to_thread(access, request)
            identifier = await chat.start(actor, identifier, body)
            return StreamingResponse(chat.events(actor, identifier), media_type='text/event-stream')
        except SessionError as exc:
            return error(request, exc, protected=True)

    @router.get('/runs/{identifier}/events')
    def subscribe(identifier: str, request: Request, after: int = 0):
        def stream(actor):
            cursor = after
            if cursor <= 0 and request.headers.get('Last-Event-ID', '').strip():
                try:
                    cursor = int(request.headers['Last-Event-ID'].rsplit(':', 1)[-1])
                except ValueError:
                    raise SessionError(400, 'VALIDATION_FAILED', '事件游标无效') from None
            read_events(chat.engine, actor, identifier, cursor)
            return StreamingResponse(chat.events(actor, identifier, cursor), media_type='text/event-stream')
        return get(request, stream)

    return chat


