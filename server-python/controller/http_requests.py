"""独立只读 HTTP 请求能力 HTTP 路由（对齐 Java HttpRequestController）。"""

from __future__ import annotations

from fastapi import Body, Request

from service.http_requests import (
    get_http_request_contract,
    invoke_http_request,
    preview_http_request,
    save_http_request_credentials,
    test_http_request,
)
from service.local_session import SessionError


def _require_object_field(body: dict, field: str) -> dict:
    if not isinstance(body, dict) or not isinstance(body.get(field), dict):
        raise SessionError(422, 'VALIDATION_FAILED', f'{field} 必须为对象')
    return body[field]


def mount_http_requests(
    router,
    engine,
    access,
    error,
    allowed_origins=None,
    *,
    encryption_key=None,
    gims_config=None,
    http_transport=None,
):
    """向 /api 路由器挂载独立 HTTP_REQUEST 的合同、预览、试跑、调用与凭证接口。"""

    def run(request: Request, callback):
        try:
            actor = access(request)
            return callback(actor)
        except SessionError as exc:
            return error(request, exc, protected=True)

    @router.get('/http-requests/{identifier}/contract')
    def http_request_contract(
        identifier: str,
        request: Request,
        publishedVersion: int | None = None,
    ):
        return run(
            request,
            lambda actor: get_http_request_contract(
                engine, actor, identifier, published_version=publishedVersion
            ),
        )

    @router.post('/http-requests/{identifier}/preview')
    def http_request_preview(identifier: str, request: Request, body: dict = Body(...)):
        return run(
            request,
            lambda actor: preview_http_request(
                engine,
                actor,
                identifier,
                _require_object_field(body, 'arguments'),
                allowed_origins=allowed_origins,
                encryption_key=encryption_key,
                gims_config=gims_config,
            ),
        )

    @router.post('/http-requests/{identifier}/test')
    def http_request_test(identifier: str, request: Request, body: dict = Body(...)):
        trace_id = getattr(request.state, 'trace_id', None)
        return run(
            request,
            lambda actor: test_http_request(
                engine,
                actor,
                identifier,
                _require_object_field(body, 'arguments'),
                allowed_origins=allowed_origins,
                encryption_key=encryption_key,
                gims_config=gims_config,
                http_transport=http_transport,
                trace_id=trace_id,
            ),
        )

    @router.post('/http-requests/{identifier}/invoke')
    def http_request_invoke(identifier: str, request: Request, body: dict = Body(...)):
        trace_id = getattr(request.state, 'trace_id', None)
        return run(
            request,
            lambda actor: invoke_http_request(
                engine,
                actor,
                identifier,
                _require_object_field(body, 'arguments'),
                source='direct',
                allowed_origins=allowed_origins,
                encryption_key=encryption_key,
                gims_config=gims_config,
                http_transport=http_transport,
                trace_id=trace_id,
            ),
        )

    @router.put('/http-requests/{identifier}/credentials')
    def http_request_credentials(identifier: str, request: Request, body: dict = Body(...)):
        trace_id = getattr(request.state, 'trace_id', None)
        return run(
            request,
            lambda actor: save_http_request_credentials(
                engine,
                actor,
                identifier,
                _require_object_field(body, 'headers'),
                allowed_origins=allowed_origins,
                encryption_key=encryption_key,
                trace_id=trace_id,
            ),
        )
