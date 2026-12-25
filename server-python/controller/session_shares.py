"""会话只读分享路由挂载模块。

对齐 Java 后端 SessionCatalogController.java：
- POST   /api/session-shares
- GET    /api/session-shares/{id}
- DELETE /api/session-shares/{id}
"""

from __future__ import annotations

from fastapi import Request

from service.local_session import SessionError
from service.session_shares import create_session_share, read_session_share, revoke_session_share


def mount_session_shares(router, engine, access, error) -> None:
    """将全部会话只读分享接口挂载到 /api 路由器。"""

    def run(request: Request, work):
        try:
            return work(access(request))
        except SessionError as exc:
            return error(request, exc, protected=True)

    @router.post("/session-shares")
    def create_share(body: dict, request: Request):
        return run(request, lambda actor: create_session_share(engine, actor, body))

    @router.get("/session-shares/{identifier}")
    def get_share(identifier: str, request: Request):
        return run(request, lambda actor: read_session_share(engine, actor, identifier))

    @router.delete("/session-shares/{identifier}")
    def delete_share(identifier: str, request: Request):
        return run(request, lambda actor: revoke_session_share(engine, actor, identifier))
