"""运营用量、诊断审计、个人配额汇总与配额管理路由挂载模块。

严格对齐 Java 后端 RuntimeController.java 中的 5 条接口：
- GET  /api/operations/usage
- GET  /api/operations/audits
- GET  /api/me/usage
- GET  /api/operations/quotas
- POST /api/operations/quotas
"""

from __future__ import annotations

from fastapi import Request

from service.local_session import SessionError
from service.operations_extras import (
    get_personal_usage,
    list_operations_audits,
    list_operations_quotas,
    list_operations_usage,
    save_operations_quota,
)


def mount_operations_extras(router, engine, access, error) -> None:
    """将 5 条运营用量/审计/个人配额/硬配额管理接口挂载到 /api 路由器。"""

    def run(request: Request, work):
        try:
            return work(access(request))
        except SessionError as exc:
            return error(request, exc, protected=True)

    @router.get("/operations/usage")
    def operations_usage(
        request: Request,
        page: int | None = None,
        pageSize: int | None = None,
        q: str = "",
    ):
        return run(
            request,
            lambda actor: list_operations_usage(engine, actor, page=page, page_size=pageSize, q=q),
        )

    @router.get("/operations/audits")
    def operations_audits(
        request: Request,
        page: int | None = None,
        pageSize: int | None = None,
        q: str = "",
    ):
        return run(
            request,
            lambda actor: list_operations_audits(engine, actor, page=page, page_size=pageSize, q=q),
        )

    @router.get("/me/usage")
    def personal_usage(
        request: Request,
        page: int | None = None,
        pageSize: int | None = None,
        q: str = "",
    ):
        return run(
            request,
            lambda actor: get_personal_usage(engine, actor, page=page, page_size=pageSize, q=q),
        )

    @router.get("/operations/quotas")
    def operations_quotas(
        request: Request,
        page: int | None = None,
        pageSize: int | None = None,
        q: str = "",
    ):
        return run(
            request,
            lambda actor: list_operations_quotas(engine, actor, page=page, page_size=pageSize, q=q),
        )

    @router.post("/operations/quotas")
    def save_quota(body: dict, request: Request):
        return run(
            request,
            lambda actor: save_operations_quota(engine, actor, body),
        )
