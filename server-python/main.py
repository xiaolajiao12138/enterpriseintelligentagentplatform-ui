import asyncio
from contextlib import asynccontextmanager
import logging
import os
from pathlib import Path
from urllib.parse import parse_qs, urlsplit

import yaml
from controller.external_login import external_routes
from controller.local_session import session_routes
from controller.maintenance_login import maintenance_routes
from controller.public import public_routes
from controller.request_ids import request_ids
from fastapi import FastAPI, Request
from fastapi.exceptions import RequestValidationError
from fastapi.responses import JSONResponse
from starlette.exceptions import HTTPException as StarletteHTTPException
from repository.database import DatabaseRepository
from repository.investment_auth import InvestmentAuth
from repository.userhub_http import UserHubHttp
from service.attachment_migration import ScheduleTicketStore, execute_scheduled_attachment
from service.attachment_sources import ConfiguredAttachmentCollector
from service.deployment_config import load_deployment_config
from service.directory import DirectoryService
from service.external_login import ExternalLogin
from service.file_storage import FileStorageService
from service.capabilities import resolve_secret_reference
from service.http_requests import invoke_http_request
from service.knowledge_extras import InvestmentProjectAuthorizer, InvestmentProjectClient
from service.knowledge_runtime import ProductionKnowledgeService
from service.knowledge_worker import worker_lifespan
from service.local_session import LocalSessionService, SessionError
from service.maintenance_login import MaintenanceLogin
from service.provider_adapters import default_text_model
from service.public import PublicService
from service.schedules import ScheduleService
from service.text_chat_recovery import (
    ChatShutdownRegistry,
    interaction_timeout_lifespan,
    text_chat_lifespan,
)
from sqlalchemy import URL, create_engine


def local_database():
    return load_deployment_config().create_db_engine()


def _env_http_allowed_origins():
    """从环境变量读取精确源白名单（逗号分隔）；未配置时返回 None 由模块按配置装配。"""
    raw = os.getenv("NEWPLATFORM_HTTP_ALLOWED_ORIGINS", "").strip()
    if not raw:
        return None
    items = [item.strip() for item in raw.split(",") if item.strip()]
    return items or None


def _env_model_allowed_origins():
    """可选模型出站源白名单（逗号分隔）；未配置时允许由已发布模型配置决定上游地址。"""
    raw = os.getenv("NEWPLATFORM_MODEL_ALLOWED_ORIGINS", "").strip()
    if not raw:
        return None
    items = [item.strip() for item in raw.split(",") if item.strip()]
    return items or None


_UNSET = object()


def _env_gims_config():
    """按需从环境变量读取 GIMS 服务端签名配置（键名对齐 http_requests._resolve_gims_headers）。"""
    base_url = (
        os.getenv("NEWPLATFORM_GIMS_BASE_URL", "").strip()
        or os.getenv("NEWPLATFORM_GIMS_ORIGIN", "").strip()
    )
    ak = os.getenv("NEWPLATFORM_GIMS_AK", "").strip()
    sk = os.getenv("NEWPLATFORM_GIMS_SK", "").strip()
    if not (base_url or ak or sk):
        return None
    return {"baseUrl": base_url, "ak": ak, "sk": sk}


def _schedule_lifespan(schedule_service: ScheduleService, inner=None):
    """定时计划后台生命周期：启动恢复遗留触发并周期扫描到期计划。"""
    @asynccontextmanager
    async def lifespan(app):
        async def _run_loop(shutdown: asyncio.Event):
            try:
                await asyncio.to_thread(schedule_service.recover_interrupted_triggers)
            except Exception as exc:
                logging.getLogger(__name__).warning(
                    "定时计划启动恢复失败 errorType=%s", type(exc).__name__
                )
            while not shutdown.is_set():
                try:
                    await asyncio.to_thread(schedule_service.tick)
                except Exception as exc:
                    logging.getLogger(__name__).warning(
                        "定时计划轮询失败 errorType=%s", type(exc).__name__
                    )
                try:
                    await asyncio.wait_for(shutdown.wait(), timeout=1.0)
                except TimeoutError:
                    pass

        shutdown = asyncio.Event()
        worker = asyncio.create_task(_run_loop(shutdown))
        try:
            if inner is not None:
                async with inner(app):
                    yield
            else:
                yield
        finally:
            shutdown.set()
            await worker

    return lifespan


def create_app(
    directory_lookup=None,
    maintenance_accounts=None,
    external_adapters=None,
    *,
    index_worker=_UNSET,
    search_index=_UNSET,
    text_model=_UNSET,
    attachment_collector=None,
    schedule_tickets=None,
    local_tools=None,
    max_tool_rounds=4,
    http_allowed_origins=None,
    model_allowed_origins=None,
    credential_encryption_key=None,
    gims_config=None,
    http_transport=None,
    mcp_transport=None,
    project_authorizer=None,
    enable_schedule_worker: bool | None = None,
) -> FastAPI:
    deploy_cfg = load_deployment_config()
    engine, schema, mode = local_database()
    resolved_origins = (
        http_allowed_origins
        if http_allowed_origins is not None
        else (_env_http_allowed_origins() or deploy_cfg.http_allowed_origins)
    )
    resolved_model_origins = (
        model_allowed_origins
        if model_allowed_origins is not None
        else (_env_model_allowed_origins() or deploy_cfg.model_allowed_origins)
    )
    resolved_enc_key = (
        credential_encryption_key
        if credential_encryption_key is not None
        else (
            os.getenv("NEWPLATFORM_CREDENTIAL_ENCRYPTION_KEY", "").strip()
            or deploy_cfg.credential_encryption_key
        )
    )
    resolved_gims = (
        gims_config
        if gims_config is not None
        else (_env_gims_config() or deploy_cfg.gims_config)
    )
    resolved_text_model = (
        default_text_model(
            engine,
            encryption_key=resolved_enc_key,
            allowed_origins=resolved_model_origins,
            http_transport=http_transport,
        )
        if text_model is _UNSET
        else text_model
    )
    tickets = schedule_tickets if schedule_tickets is not None else ScheduleTicketStore()

    userhub = deploy_cfg.userhub_config
    if directory_lookup is None and userhub.get("baseUrl"):
        reference = userhub.get("credentialRef", "")

        def userhub_token():
            with engine.connect() as db:
                return resolve_secret_reference(db, reference, encryption_key=resolved_enc_key)

        directory_lookup = UserHubHttp(userhub["baseUrl"], authentication=userhub["authentication"],
                                       token_provider=userhub_token)
    directory = (
        DirectoryService(engine, directory_lookup)
        if directory_lookup is not None
        else None
    )
    sessions = LocalSessionService(engine, mode, directory)

    def _resolve_db_secret(reference: str) -> str:
        with engine.connect() as db:
            return resolve_secret_reference(db, reference, encryption_key=resolved_enc_key)

    file_storage = FileStorageService(
        deploy_cfg.file_storage_settings,
        secret_resolver=_resolve_db_secret,
    )

    project_client = None
    if resolved_gims and resolved_gims.get("baseUrl"):
        project_client = InvestmentProjectClient(
            base_url=resolved_gims["baseUrl"], ak=resolved_gims.get("ak", ""), sk=resolved_gims.get("sk", ""),
            enum_item=deploy_cfg.investment_enum_item, project_code_type=deploy_cfg.investment_project_code_type,
        )
        if project_authorizer is None:
            project_authorizer = InvestmentProjectAuthorizer(engine, project_client)

    if attachment_collector is None and deploy_cfg.attachment_automation:
        automation = deploy_cfg.attachment_automation
        if automation.get("enabled") is not False and any(automation.get(k) for k in (
            "enabled", "global-resource-id", "project-resource-ids", "mims-resource-id",
        )):
            attachment_collector = ConfiguredAttachmentCollector(
                engine, automation, resolved_gims, project_client, project_authorizer,
                mims_base=deploy_cfg.mims_base_url, files_backend=deploy_cfg.files_backend,
                file_storage=file_storage, vector_settings=deploy_cfg.vector_settings,
                encryption_key=resolved_enc_key,
            )

    kb_runtime = None
    if index_worker is _UNSET or search_index is _UNSET:
        kb_runtime = ProductionKnowledgeService(
            engine,
            sessions=sessions,
            vector_settings=deploy_cfg.vector_settings,
            docling_settings=deploy_cfg.docling_settings,
            encryption_key=resolved_enc_key,
            model_allowed_origins=resolved_model_origins,
            project_authorizer=project_authorizer,
            file_storage=file_storage,
        )
    resolved_index_worker = kb_runtime.process_job if index_worker is _UNSET else index_worker
    resolved_search_index = kb_runtime.search if search_index is _UNSET else search_index
    kb_startup_hook = kb_runtime.mark_interrupted_on_startup if (index_worker is _UNSET and kb_runtime is not None) else None

    def _schedule_http_invoker(scope, resource_id, arguments, source="schedule"):
        return invoke_http_request(
            engine,
            scope.actor,
            resource_id,
            arguments,
            source=source or "schedule",
            allowed_origins=resolved_origins,
            encryption_key=resolved_enc_key,
            gims_config=resolved_gims,
            http_transport=http_transport,
            trace_id=scope.run_id,
        )

    def _schedule_internal_http(schedule_id, trigger_id):
        ticket = tickets.issue(schedule_id, trigger_id)
        result = execute_scheduled_attachment(
            engine,
            schedule_id,
            trigger_id,
            ticket,
            tickets,
            collector=attachment_collector,
        )
        return str(result.get("summary") or result.get("status") or "ACCEPTED")

    schedule_service = ScheduleService(
        engine,
        http_request_invoker=_schedule_http_invoker,
        internal_http_executor=_schedule_internal_http,
    )

    shutdown_registry = ChatShutdownRegistry()
    lifespan = (
        worker_lifespan(engine, resolved_index_worker, startup_hook=kb_startup_hook)
        if resolved_index_worker is not None
        else None
    )
    if resolved_text_model is not None:
        lifespan = text_chat_lifespan(engine, lifespan, shutdown_registry=shutdown_registry)
    schedule_enabled = deploy_cfg.schedule_poll_enabled if enable_schedule_worker is None else enable_schedule_worker
    if schedule_enabled:
        lifespan = _schedule_lifespan(schedule_service, lifespan)
    outer_lifespan = interaction_timeout_lifespan(engine, lifespan)

    @asynccontextmanager
    async def _app_lifespan(app_instance):
        try:
            async with outer_lifespan(app_instance):
                yield
        finally:
            try:
                engine.dispose()
            except Exception:
                pass

    app = FastAPI(
        title="企业智能体平台 Python 后端",
        lifespan=_app_lifespan,
    )
    app.middleware("http")(request_ids)

    @app.exception_handler(RequestValidationError)
    async def invalid_request(request: Request, _exc: RequestValidationError):
        return JSONResponse(
            {
                "code": "VALIDATION_FAILED",
                "message": "请求字段或格式不合法",
                "traceId": request.state.trace_id,
            },
            status_code=400,
        )

    @app.exception_handler(StarletteHTTPException)
    async def protocol_error(request: Request, exc: StarletteHTTPException):
        status = int(exc.status_code)
        path = request.url.path
        method = request.method.upper()
        # 对齐 Java AuthenticationFilter：未登录访问受保护的 /api/* 未知路径时先返回 401，不探测路由是否存在
        public_paths = {"/api/health", "/api/auth/mode", "/api/auth/login"}
        public_post_paths = {"/api/auth/maintenance-login", "/api/auth/tokens"}
        if status == 404 and path.startswith("/api/") and path not in public_paths and not (
            method == "POST" and path in public_post_paths
        ):
            authorization = request.headers.get("Authorization", "")
            token = (
                authorization[7:]
                if authorization.startswith("Bearer ")
                else request.cookies.get("NP_SESSION", "")
            )
            try:
                if token.startswith("npk_"):
                    from service.api_keys import authenticate_key
                    if not authorization.startswith("Bearer "):
                        raise SessionError(401, "API_KEY_INVALID", "API Key必须通过Bearer调用")
                    authenticate_key(engine, token, method, path, getattr(request.state, "request_id", ""))
                else:
                    sessions.access(token, getattr(request.state, "request_id", ""))
            except SessionError as auth_exc:
                request.state.error_code = auth_exc.code
                return JSONResponse(
                    {
                        "code": auth_exc.code,
                        "message": auth_exc.message,
                        "traceId": getattr(request.state, "trace_id", ""),
                    },
                    status_code=auth_exc.status,
                    headers={"Cache-Control": "no-store"},
                )

        code_map = {
            404: ("NOT_FOUND", "Not Found"),
            405: ("METHOD_NOT_ALLOWED", "Method Not Allowed"),
            406: ("NOT_ACCEPTABLE", "Not Acceptable"),
            413: ("PAYLOAD_TOO_LARGE", "Payload Too Large"),
            415: ("UNSUPPORTED_MEDIA_TYPE", "Unsupported Media Type"),
        }
        code, default_msg = code_map.get(status, ("HTTP_REQUEST_FAILED", "HTTP请求无法处理"))
        message = str(exc.detail) if isinstance(exc.detail, str) and exc.detail.strip() else default_msg
        request.state.error_code = code
        return JSONResponse(
            {
                "code": code,
                "message": message,
                "traceId": getattr(request.state, "trace_id", ""),
            },
            status_code=status,
            headers=exc.headers,
        )

    app.include_router(
        public_routes(PublicService(DatabaseRepository(engine, schema), mode))
    )
    app.include_router(
        maintenance_routes(
            MaintenanceLogin(
                sessions,
                deploy_cfg.maintenance_accounts if maintenance_accounts is None else maintenance_accounts,
                local_profile=deploy_cfg.is_local_profile,
                secret_resolver=_resolve_db_secret,
            )
        )
    )
    adapters = dict(external_adapters or {})
    if "investment" not in adapters:
        if os.getenv("PYTHON_INVESTMENT_AUTH_ENABLED") == "1":
            adapters["investment"] = InvestmentAuth(
                os.getenv("PYTHON_INVESTMENT_AUTH_ORIGIN", ""),
                lambda: (
                    os.getenv("PYTHON_INVESTMENT_AUTH_AK"),
                    os.getenv("PYTHON_INVESTMENT_AUTH_SK"),
                ),
            )
        elif resolved_gims and resolved_gims.get("baseUrl"):
            adapters["investment"] = InvestmentAuth(
                resolved_gims["baseUrl"],
                lambda: (
                    resolved_gims.get("ak"),
                    resolved_gims.get("sk"),
                ),
            )
    app.include_router(
        session_routes(
            sessions,
            adapters,
            search_index=resolved_search_index,
            text_model=resolved_text_model,
            attachment_collector=attachment_collector,
            local_tools=local_tools,
            max_tool_rounds=max_tool_rounds,
            http_allowed_origins=resolved_origins,
            credential_encryption_key=resolved_enc_key,
            gims_config=resolved_gims,
            http_transport=http_transport,
            mcp_transport=mcp_transport,
            project_authorizer=project_authorizer,
            project_client=project_client,
            vector_settings=deploy_cfg.vector_settings,
            memory_vector_settings=deploy_cfg.memory_vector_settings,
            file_storage=file_storage,
            schedule_service=schedule_service,
            shutdown_registry=shutdown_registry,
        )
    )
    app.include_router(external_routes(ExternalLogin(sessions, adapters)))

    @app.post("/internal/automation/attachment-migrations/{schedule_id}")
    def internal_attachment_schedule(schedule_id: str, request: Request):
        try:
            return execute_scheduled_attachment(
                engine,
                schedule_id,
                request.headers.get("X-Schedule-Trigger"),
                request.headers.get("X-Schedule-Ticket"),
                tickets,
                collector=attachment_collector,
            )
        except Exception as exc:
            from service.local_session import SessionError
            if isinstance(exc, SessionError):
                request.state.error_code = exc.code
                return JSONResponse(
                    {"code": exc.code, "message": exc.message, "traceId": request.state.trace_id},
                    status_code=exc.status,
                )
            raise

    return app
