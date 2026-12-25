"""AG-UI 1.0 协议适配器 HTTP/SSE 路由（对齐 Java AgUiController）。"""

from __future__ import annotations

import asyncio

from fastapi import Body, Request
from fastapi.responses import StreamingResponse

from service.ag_ui import AgUiService, parse_ag_ui_cursor
from service.creation import CreationService
from service.local_session import SessionError


def mount_ag_ui(
    router,
    engine,
    access,
    error,
    *,
    creation_service: CreationService | None = None,
    ag_ui_service: AgUiService | None = None,
    text_model=None,
    planner=None,
    identity_loader=None,
    secret_names=None,
    java_handlers=None,
) -> AgUiService:
    """将 /api/ag-ui 路由挂载到统一 /api APIRouter 并返回 AgUiService 实例。"""
    creation = creation_service if creation_service is not None else CreationService(
        engine,
        identity_loader=identity_loader,
        secret_names=secret_names,
        java_handlers=java_handlers,
    )
    service = ag_ui_service if ag_ui_service is not None else AgUiService(
        engine,
        creation,
        text_model=text_model,
        planner=planner,
    )

    @router.post('/ag-ui/sessions/{identifier}/runs')
    async def start_ag_ui_run(identifier: str, request: Request, body: dict = Body(...)):
        try:
            actor = await asyncio.to_thread(access, request)
            run_row, created = await asyncio.to_thread(service.accept_creation_run, actor, identifier, body)
            if created:
                service.schedule_run(actor, run_row)
            return StreamingResponse(
                service.stream_events(actor, run_row['id'], 0),
                media_type='text/event-stream',
                headers={'Cache-Control': 'no-cache'},
            )
        except SessionError as exc:
            return error(request, exc, protected=True)

    @router.get('/ag-ui/runs/{identifier}/events')
    async def observe_ag_ui_events(identifier: str, request: Request, after: int = 0):
        try:
            actor = await asyncio.to_thread(access, request)
            cursor = parse_ag_ui_cursor(after, request.headers.get('Last-Event-ID'))
            await asyncio.to_thread(service.require_ag_ui_run, actor, identifier)
            return StreamingResponse(
                service.stream_events(actor, identifier, cursor),
                media_type='text/event-stream',
                headers={'Cache-Control': 'no-cache'},
            )
        except SessionError as exc:
            return error(request, exc, protected=True)

    return service
