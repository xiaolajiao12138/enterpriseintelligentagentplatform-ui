"""用户级定时计划与站内通知路由挂载模块。

严格对齐 Java 后端 RuntimeController.java 中的定时计划与通知接口：
- GET    /api/schedules
- GET    /api/schedules/{id}
- POST   /api/schedules
- PUT    /api/schedules/{id}
- DELETE /api/schedules/{id}
- POST   /api/schedules/{id}/trigger
- GET    /api/schedules/{id}/triggers
- GET    /api/notifications
"""

from __future__ import annotations

from fastapi import Body, Request

from service.directory_management import audit
from service.local_session import SessionError
from service.schedules import ScheduleService


def mount_schedules(
    router,
    engine,
    access,
    error,
    *,
    run_starter=None,
    http_request_invoker=None,
    internal_http_executor=None,
    schedule_service: ScheduleService | None = None,
) -> ScheduleService:
    """将用户级定时计划与通知路由挂载到 /api 路由器，并返回 ScheduleService 实例。"""
    service = schedule_service or ScheduleService(
        engine,
        run_starter=run_starter,
        http_request_invoker=http_request_invoker,
        internal_http_executor=internal_http_executor,
    )

    def run(request: Request, work):
        try:
            return work(access(request))
        except SessionError as exc:
            return error(request, exc, protected=True)

    def audited_schedule(actor, action: str, schedule_id: str | None, work):
        try:
            result = work()
        except SessionError as exc:
            audit(engine, actor, action, ("SCHEDULE", schedule_id, None), exc)
            raise
        target_id = schedule_id or (result.get("id") if isinstance(result, dict) else None)
        target_name = result.get("name") if isinstance(result, dict) else None
        audit(engine, actor, action, ("SCHEDULE", target_id, target_name), None, name_source="BUSINESS_RECORD")
        return result

    @router.get("/schedules")
    def list_schedules(
        request: Request,
        page: int | None = None,
        pageSize: int | None = None,
        q: str = "",
    ):
        return run(request, lambda actor: service.list(actor, page=page, page_size=pageSize, q=q))

    @router.get("/schedules/{identifier}")
    def get_schedule(identifier: str, request: Request):
        return run(request, lambda actor: service.get(actor, identifier))

    @router.post("/schedules")
    def create_schedule(body: dict, request: Request):
        return run(
            request,
            lambda actor: audited_schedule(actor, "SCHEDULE_CREATE", None, lambda: service.save(actor, None, body)),
        )

    @router.put("/schedules/{identifier}")
    def update_schedule(identifier: str, body: dict, request: Request):
        return run(
            request,
            lambda actor: audited_schedule(
                actor, "SCHEDULE_UPDATE", identifier, lambda: service.save(actor, identifier, body)
            ),
        )

    @router.delete("/schedules/{identifier}")
    def delete_schedule(identifier: str, request: Request):
        return run(
            request,
            lambda actor: audited_schedule(
                actor, "SCHEDULE_DELETE", identifier, lambda: service.delete(actor, identifier)
            ),
        )

    @router.post("/schedules/{identifier}/trigger")
    def trigger_schedule(
        identifier: str,
        request: Request,
        body: dict | None = Body(default=None),
    ):
        def work(actor):
            req_key = body.get("clientRequestId") if isinstance(body, dict) else None
            if req_key is not None and not isinstance(req_key, str):
                raise SessionError(400, "VALIDATION_FAILED", "clientRequestId必须为字符串")
            try:
                return service.trigger(actor, identifier, req_key)
            except SessionError as exc:
                audit(engine, actor, "SCHEDULE_TRIGGER_ACCEPTED", ("SCHEDULE", identifier, None), exc)
                raise

        return run(request, work)

    @router.get("/schedules/{identifier}/triggers")
    def schedule_triggers(
        identifier: str,
        request: Request,
        page: int | None = None,
        pageSize: int | None = None,
        q: str = "",
    ):
        return run(
            request,
            lambda actor: service.list_triggers(actor, identifier, page=page, page_size=pageSize, q=q),
        )

    @router.get("/notifications")
    def notifications(
        request: Request,
        page: int | None = None,
        pageSize: int | None = None,
        q: str = "",
    ):
        return run(request, lambda actor: service.list_notifications(actor, page=page, page_size=pageSize, q=q))

    return service
