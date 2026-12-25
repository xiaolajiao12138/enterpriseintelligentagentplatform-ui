"""对话式资源创建 HTTP 路由（对齐 Java CreationController）。"""

from __future__ import annotations

from fastapi import Body, Request

from service.creation import CreationService
from service.local_session import SessionError


def mount_creation(
    router,
    engine,
    access,
    error,
    *,
    creation_service: CreationService | None = None,
    identity_loader=None,
    secret_names=None,
    java_handlers=None,
) -> CreationService:
    """将 /api/creation-proposals 路由挂载到统一 /api APIRouter 并返回 CreationService 实例。"""
    service = creation_service if creation_service is not None else CreationService(
        engine,
        identity_loader=identity_loader,
        secret_names=secret_names,
        java_handlers=java_handlers,
    )

    def _run(request: Request, work):
        try:
            actor = access(request)
            return work(actor)
        except SessionError as exc:
            return error(request, exc, protected=True)

    @router.get('/creation-proposals/{identifier}')
    def get_proposal(identifier: str, request: Request):
        return _run(request, lambda actor: service.get(actor, identifier))

    @router.post('/creation-proposals/{identifier}/actions')
    def submit_proposal_action(identifier: str, request: Request, body: dict = Body(...)):
        return _run(request, lambda actor: service.action(actor, identifier, body))

    @router.post('/creation-proposals/{identifier}/continuations')
    def continue_proposal(identifier: str, request: Request, body: dict = Body(...)):
        return _run(request, lambda actor: service.continuation(actor, identifier, body))

    return service
