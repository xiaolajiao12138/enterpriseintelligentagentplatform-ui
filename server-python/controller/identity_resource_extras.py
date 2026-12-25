"""身份令牌、用户权限诊断、凭证管理与资源访问来源 HTTP 路由。

对齐 Java IdentityController / ResourceController：
- POST /api/auth/tokens
- GET  /api/identity/users/{id}/access
- GET  /api/credentials
- POST /api/credentials
- GET  /api/resources/{id}/access
"""

from __future__ import annotations

from fastapi import Body, Request, Response

from service.identity_resource_extras import (
    get_resource_access,
    get_user_access,
    issue_application_token,
    list_credentials,
    save_credential,
)
from service.local_session import SessionError


def mount_identity_resource_extras(
    router,
    engine,
    access,
    error,
    *,
    encryption_key: str | None = None,
):
    """向 /api 路由器挂载身份令牌、用户权限诊断、凭证管理与资源访问来源 5 条接口。"""

    def run(request: Request, callback):
        try:
            actor = access(request)
            return callback(actor)
        except SessionError as exc:
            return error(request, exc, protected=True)

    @router.post('/auth/tokens')
    def auth_issue_token(
        request: Request,
        response: Response,
        body: dict | None = Body(default=None),
    ):
        response.headers['Cache-Control'] = 'no-store'
        result = run(request, lambda actor: issue_application_token(engine, actor, body))
        if isinstance(result, Response):
            result.headers['Cache-Control'] = 'no-store'
        return result

    @router.get('/identity/users/{identifier}/access')
    def identity_user_access(identifier: str, request: Request):
        return run(request, lambda actor: get_user_access(engine, actor, identifier))

    @router.get('/credentials')
    def credentials_list(request: Request):
        return run(request, lambda actor: list_credentials(engine, actor))

    @router.post('/credentials')
    def credentials_save(
        request: Request,
        response: Response,
        body: dict = Body(...),
    ):
        response.headers['Cache-Control'] = 'no-store'
        result = run(
            request,
            lambda actor: save_credential(engine, actor, body, encryption_key=encryption_key),
        )
        if isinstance(result, Response):
            result.headers['Cache-Control'] = 'no-store'
        return result

    @router.get('/resources/{identifier}/access')
    def resource_access_detail(identifier: str, request: Request):
        return run(request, lambda actor: get_resource_access(engine, actor, identifier))
