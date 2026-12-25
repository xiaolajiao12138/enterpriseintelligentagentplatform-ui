import json
from time import monotonic
from urllib.parse import parse_qs

from fastapi import APIRouter, Request, Response
from fastapi.responses import JSONResponse, RedirectResponse
from starlette.concurrency import run_in_threadpool

from service.local_session import SessionError
from repository.investment_auth import uses_cookie


HEADERS = {'Cache-Control': 'no-store', 'Referrer-Policy': 'no-referrer'}


def invalid_ticket():
    return SessionError(401, 'AUTH_TICKET_INVALID', '登录票据缺失或字段不唯一')


def single(values, *, optional=False):
    if not values and optional:
        return None
    if len(values) != 1:
        raise invalid_ticket()
    return values[0]


async def extract(request, config):
    name, location = config['credential_name'], config['credential_location']
    if location == 'QUERY':
        return single(request.query_params.getlist(name))
    if location == 'HEADER':
        return single(request.headers.getlist(name))
    if location == 'COOKIE':
        matches = [value.strip() for line in request.headers.getlist('cookie') for item in line.split(';')
                   for key, separator, value in [item.partition('=')] if separator and key.strip() == name]
        return single(matches)
    if request.method != 'POST':
        raise SessionError(405, 'AUTH_METHOD_INVALID', '该认证入口须使用POST提交票据')
    body = bytearray()
    async for chunk in request.stream():
        body.extend(chunk)
        if len(body) > 16 * 1024:
            raise SessionError(413, 'AUTH_TICKET_INVALID', '票据请求超过大小限制')
    try:
        if location == 'FORM':
            return single(parse_qs(body.decode('utf-8'), keep_blank_values=True).get(name, []))
        if location == 'JSON':
            def read_pairs(pairs):
                value = {}
                for key, item in pairs:
                    if key == name and key in value:
                        raise invalid_ticket()
                    value[key] = item
                return value
            data = json.loads(body, object_pairs_hook=read_pairs)
            if isinstance(data, dict) and isinstance(data.get(name), str):
                return data[name]
    except (UnicodeError, ValueError):
        raise invalid_ticket() from None
    raise invalid_ticket()


def external_routes(service):
    router = APIRouter(prefix='/auth/ticket')

    @router.get('/{entry}', operation_id='getExternalLoginTicket')
    @router.post('/{entry}', operation_id='postExternalLoginTicket')
    async def ticket(entry: str, request: Request):
        return await authenticate(entry, request, exchange=False)

    @router.post('/investment/exchange', operation_id='exchangeExternalInvestmentSession')
    async def exchange(request: Request):
        return await authenticate('investment', request, exchange=True)

    async def authenticate(entry, request, *, exchange):
        request_id, trace_id, started = request.state.request_id, request.state.trace_id, monotonic()
        try:
            if request.headers.get('Authorization', '').startswith('Bearer npk_'):
                raise SessionError(403, 'PERMISSION_DENIED', 'API Key不能调用真人认证入口')
            selected = None if exchange else single(request.query_params.getlist('target'), optional=True)
            config, target = await run_in_threadpool(service.resolve, entry, selected)
            if exchange and not uses_cookie(config):
                raise SessionError(409, 'AUTH_CONFIGURATION_CHANGED', '投资会话兑换须配置投资 Cookie 查人接口')
            reused = not exchange and await run_in_threadpool(service.reuse, config, request.cookies.get('NP_SESSION'), request_id, trace_id, started)
            response = Response(status_code=204, headers=HEADERS) if exchange else RedirectResponse(target, status_code=303, headers=HEADERS)
            if not reused:
                credential = single(request.headers.getlist('cookie')) if exchange else await extract(request, config)
                token = await run_in_threadpool(service.login, config, credential, request_id, trace_id, started)
                response.set_cookie('NP_SESSION', token, max_age=28800, secure=True, httponly=True, samesite='lax')
            return response
        except Exception as failure:
            safe = failure if isinstance(failure, SessionError) else SessionError(500, 'AUTH_INTERNAL_ERROR', '平台认证处理失败')
            await run_in_threadpool(service.failure, entry, safe.code, request_id, trace_id, started)
            return JSONResponse({'code': safe.code, 'message': safe.message, 'traceId': trace_id},
                                status_code=safe.status, headers=HEADERS)

    return router
