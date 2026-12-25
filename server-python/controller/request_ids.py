from asyncio import to_thread
from time import monotonic
from uuid import uuid4

from fastapi import Request
from service.api_key_audits import record_key_request


async def request_ids(request: Request, call_next):
    # 与 Java 过滤器一致，每个请求生成两个独立的追踪标识。
    request.state.trace_id = str(uuid4())
    request.state.request_id = str(uuid4())
    response = await call_next(request)
    response.headers['X-Trace-Id'] = request.state.trace_id
    response.headers['X-Request-Id'] = request.state.request_id
    key = getattr(request.state, 'key_audit', None)
    if key:
        engine, identifier, started = key
        await to_thread(record_key_request, engine, identifier, request.state.request_id, request.state.trace_id,
                        request.method, request.url.path, response.status_code,
                        getattr(request.state, 'error_code', ''), int((monotonic()-started)*1000))
    return response

