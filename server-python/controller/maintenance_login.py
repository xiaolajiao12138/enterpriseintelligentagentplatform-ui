from ipaddress import ip_address
import logging
from time import monotonic

from fastapi import APIRouter, Request, Response
from fastapi.responses import JSONResponse

from service.local_session import SessionError


log = logging.getLogger(__name__)


def maintenance_routes(service):
    router = APIRouter(prefix='/api/auth')

    @router.post('/maintenance-login')
    def maintenance_login(body: dict, request: Request, response: Response):
        started = monotonic()
        request_id, trace_id = request.state.request_id, request.state.trace_id
        try:
            loopback = request.client is not None and ip_address(request.client.host).is_loopback
        except ValueError:
            loopback = False
        https = request.url.scheme == 'https' or (loopback and request.headers.get('X-Forwarded-Proto') == 'https')
        try:
            actor, token = service.login(body, https=https, loopback=loopback, host=request.url.hostname,
                                         authorization=request.headers.get('Authorization', ''))
        except SessionError as exc:
            log.warning('maintenance_login outcome=FAILED requestId=%s traceId=%s durationMs=%d errorCode=%s',
                        request_id, trace_id, (monotonic() - started) * 1000, exc.code)
            return JSONResponse({'code': exc.code, 'message': exc.message, 'traceId': request.state.trace_id},
                                status_code=exc.status, headers={'Cache-Control': 'no-store'})
        raw_user = body.get('userName', 'star') if isinstance(body, dict) else 'star'
        user_name = raw_user if isinstance(raw_user, str) else ''
        response.headers['Cache-Control'] = 'no-store'
        response.set_cookie('NP_SESSION', token, max_age=3600, secure=https, httponly=True, samesite='lax')
        log.info('maintenance_login outcome=SUCCESS requestId=%s traceId=%s userId=%s userName=%s https=%s durationMs=%d',
                 request_id, trace_id, actor['userId'], user_name, https, (monotonic() - started) * 1000)
        return actor

    return router
