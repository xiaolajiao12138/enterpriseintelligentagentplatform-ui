import re
from time import monotonic
from typing import Literal
from urllib.parse import quote

from controller.ag_ui import mount_ag_ui
from controller.agent_assets import mount_agent_assets
from controller.capabilities import mount_capabilities
from controller.creation import mount_creation
from controller.graphs import mount_graphs
from controller.http_requests import mount_http_requests
from controller.identity_resource_extras import mount_identity_resource_extras
from controller.knowledge_extras import mount_knowledge_extras
from controller.operations_audits import mount_audits
from controller.operations_extras import mount_operations_extras
from controller.personal_files_and_memory import mount_personal_files_and_memory
from controller.schedules import mount_schedules
from controller.session_shares import mount_session_shares
from controller.text_chat import mount_chat
from controller.vector_credentials import mount_vector_credentials
from fastapi import APIRouter, Body, File, Form, Request, Response, UploadFile
from fastapi.responses import JSONResponse
from repository.navigation import navigation_inputs
from repository.organization_directory import organizations
from repository.user_directory import user_page, users_by_id
from service.api_key_audits import key_audits
from service.api_keys import authenticate_key, list_keys, manager, mutate_key
from service.auth_configuration import (
    read_configuration,
    update_connector,
    update_entry,
)
from service.directory_management import (
    refresh_user,
    search_users,
    sync_organizations,
    sync_users,
)
from service.investment_binding import bind_investment
from service.knowledge_documents import (
    FILE_LIMIT,
    download_knowledge_file,
    knowledge_documents,
    mutate_document,
    upload_plain_file,
)
from service.knowledge_jobs import knowledge_search, list_jobs, retry_job
from service.local_session import LocalSessionService, SessionError
from service.model_resources import (
    delete_resource,
    disable_resource,
    favorite_resource,
    list_resources,
    model_detail,
    model_versions,
    resource_facets,
    resource_write,
)
from service.navigation import navigation_for
from service.package_files import MIB, upload_package, view_skill
from service.personal_files_and_memory import render_enhanced_file_response
from service.resource_bundles import (
    read_bundles,
    revoke_grant,
    write_bundle,
    write_grants,
)
from service.role_assignment import assign_roles, revoke_role
from service.role_write import save_role
from service.roles import role_assignments, role_catalog


def session_routes(
    service: LocalSessionService,
    adapters=(),
    *,
    search_index=None,
    text_model=None,
    attachment_collector=None,
    local_tools=None,
    max_tool_rounds=4,
    http_allowed_origins=None,
    credential_encryption_key=None,
    gims_config=None,
    http_transport=None,
    mcp_transport=None,
    project_authorizer=None,
    project_client=None,
    vector_settings=None,
    memory_vector_settings=None,
    file_storage=None,
    schedule_service=None,
    shutdown_registry=None,
) -> APIRouter:
    router = APIRouter(prefix="/api")

    def error(request, exc, protected=False):
        request.state.error_code = exc.code
        body = {
            "code": exc.code,
            "message": exc.message,
            "traceId": request.state.trace_id,
        }
        if protected:
            body["requestId"] = request.state.request_id
        return JSONResponse(body, status_code=exc.status)

    @router.post("/auth/login")
    def login(body: dict, request: Request, response: Response):
        try:
            if request.headers.get("Authorization", "").startswith("Bearer npk_"):
                access(request)
            actor, token = service.login(body)
        except SessionError as exc:
            return error(request, exc)
        response.set_cookie(
            "NP_SESSION", token, max_age=28800, httponly=True, samesite="lax"
        )
        return actor

    def access(request, logout=False):
        authorization = request.headers.get("Authorization", "")
        token = (
            authorization[7:]
            if authorization.startswith("Bearer ")
            else request.cookies.get("NP_SESSION")
        )
        if token and token.startswith("npk_"):

            def identified(identifier):
                request.state.key_audit = (service.engine, identifier, monotonic())

            actor = authenticate_key(
                service.engine, token, request.state.request_id, identified
            )
            if not authorization.startswith("Bearer "):
                raise SessionError(401, "API_KEY_INVALID", "API Key必须通过Bearer调用")
            detail_path = request.url.path.removeprefix("/api/resources/")
            runtime = {
                "GET": r"/api/(?:sessions(?:/[^/]+(?:/messages|/requests/[^/]+)?)?|runs(?:/[^/]+(?:/events)?)?|agents/[^/]+/avatar)",
                "POST": r"/api/(?:sessions(?:/[^/]+/runs)?|runs/[^/]+/cancel|interactions/[^/]+/responses|tools/[^/]+/invoke|knowledge-spaces/[^/]+/search|graphs/[^/]+/query|voice/(?:transcribe|synthesize))",
                "PUT": r"/api/sessions/[^/]+",
                "DELETE": r"/api/sessions/[^/]+",
            }
            if (
                request.method == "GET"
                and request.url.path.startswith("/api/resources/")
                and detail_path
                and "/" not in detail_path
                and detail_path != "facets"
            ) or re.fullmatch(runtime.get(request.method, r"(?!)"), request.url.path):
                return actor
            raise SessionError(403, "PERMISSION_DENIED", "当前接口不接受 API Key")
        return service.access(token, request.state.request_id, logout)

    def auth_admin(request, work):
        try:
            actor = access(request)
            if not actor["platformAdmin"] or actor["userId"].startswith("api-key:"):
                raise SessionError(
                    403, "PERMISSION_DENIED", "仅平台管理员可管理认证接入和查看登录审计"
                )
            return work(actor)
        except SessionError as exc:
            return error(request, exc, protected=True)

    @router.get("/admin/auth/{kind}")
    def auth_configuration(
        kind: Literal[
            "metadata",
            "root-organizations",
            "connectors",
            "entries",
            "login-events",
            "config-events",
        ],
        request: Request,
        page: int = 1,
        pageSize: int | None = None,
        q: str = "",
        connectorId: str = "",
        outcome: str = "",
    ):
        size = (
            pageSize
            if pageSize is not None
            else (13 if kind == "root-organizations" else 20)
        )
        return auth_admin(
            request,
            lambda _: read_configuration(
                service.engine, kind, page, size, q, connectorId, outcome
            ),
        )

    @router.put("/admin/auth/connectors/{identifier}")
    def auth_connector(identifier: str, body: dict, request: Request):
        return auth_admin(
            request,
            lambda actor: update_connector(
                service.engine, actor, identifier, body, adapters
            ),
        )

    @router.put("/admin/auth/entries/{identifier}")
    def auth_entry(identifier: str, body: dict, request: Request):
        return auth_admin(
            request, lambda actor: update_entry(service.engine, actor, identifier, body)
        )

    @router.post("/admin/auth/investment/identities/bind")
    def investment_bind(request: Request, body: dict | None = Body(default=None)):
        try:
            actor = access(request)
            if actor["userId"].startswith("api-key:"):
                raise SessionError(
                    403, "PERMISSION_DENIED", "API Key不能访问身份目录或身份管理接口"
                )
            return bind_investment(service.engine, actor, body)
        except SessionError as exc:
            return error(request, exc, protected=True)

    def bundle_request(request, work):
        try:
            return work(access(request))
        except SessionError as exc:
            return error(request, exc, protected=True)

    @router.get("/api-keys/scopes")
    def api_key_scopes(request: Request):
        def scopes(actor):
            manager(actor)
            return []

        return bundle_request(request, scopes)

    @router.get("/api-keys")
    def api_key_list(
        request: Request, page: int | None = None, pageSize: int | None = None
    ):
        return bundle_request(
            request,
            lambda actor: list_keys(
                service.engine, actor, request.query_params, page, pageSize
            ),
        )

    @router.post("/api-keys")
    def api_key_create(request: Request, response: Response, body: dict):
        response.headers["Cache-Control"] = "no-store"
        result = bundle_request(
            request,
            lambda actor: mutate_key(service.engine, actor, "create", body=body),
        )
        if isinstance(result, Response):
            result.headers["Cache-Control"] = "no-store"
        return result

    @router.put("/api-keys/{identifier}")
    def api_key_update(identifier: str, request: Request, body: dict):
        return bundle_request(
            request,
            lambda actor: mutate_key(service.engine, actor, "update", identifier, body),
        )

    @router.post("/api-keys/{identifier}/rotate")
    def api_key_rotate(identifier: str, request: Request, response: Response):
        response.headers["Cache-Control"] = "no-store"
        result = bundle_request(
            request,
            lambda actor: mutate_key(service.engine, actor, "rotate", identifier),
        )
        if isinstance(result, Response):
            result.headers["Cache-Control"] = "no-store"
        return result

    @router.post("/api-keys/{identifier}/revoke")
    def api_key_revoke(identifier: str, request: Request):
        return bundle_request(
            request,
            lambda actor: mutate_key(service.engine, actor, "revoke", identifier),
        )

    @router.delete("/api-keys/{identifier}")
    def api_key_delete(identifier: str, request: Request):
        return bundle_request(
            request,
            lambda actor: mutate_key(service.engine, actor, "delete", identifier),
        )

    @router.get("/api-key-audits")
    def api_key_audits(
        request: Request, page: int | None = None, pageSize: int | None = None
    ):
        return bundle_request(
            request,
            lambda actor: key_audits(
                service.engine, actor, request.query_params, page, pageSize
            ),
        )

    @router.post("/scripts/{identifier}/versions")
    def script_upload(
        identifier: str,
        request: Request,
        file: UploadFile = File(),
        metadata: str = Form(),
    ):
        return bundle_request(
            request,
            lambda actor: upload_package(
                service.engine,
                actor,
                "SCRIPT",
                identifier,
                file.file.read(4 * MIB + 1),
                metadata,
            ),
        )

    @router.post("/skills/import")
    def skill_import(
        request: Request, file: UploadFile = File(), metadata: str = Form()
    ):
        return bundle_request(
            request,
            lambda actor: upload_package(
                service.engine,
                actor,
                "SKILL",
                None,
                file.file.read(32 * MIB + 1),
                metadata,
            ),
        )

    @router.get("/skills/{identifier}/files")
    def skill_files(identifier: str, request: Request):
        return bundle_request(
            request,
            lambda actor: view_skill(service.engine, actor, identifier, "files"),
        )

    @router.get("/skills/{identifier}/file")
    def skill_file(
        identifier: str, path: str, request: Request, versionId: str | None = None
    ):
        return bundle_request(
            request,
            lambda actor: view_skill(
                service.engine, actor, identifier, "file", versionId, path
            ),
        )

    @router.get("/skills/{identifier}/package")
    def skill_download(identifier: str, request: Request, versionId: str | None = None):
        return bundle_request(
            request,
            lambda actor: Response(
                view_skill(service.engine, actor, identifier, "package", versionId),
                media_type="application/zip",
                headers={"Content-Disposition": "attachment; filename=skill.zip"},
            ),
        )

    @router.post("/files")
    def upload_file(
        request: Request, file: UploadFile = File(), relativePath: str | None = None
    ):
        return bundle_request(
            request,
            lambda actor: upload_plain_file(
                service.engine,
                actor,
                file.filename,
                file.file.read(FILE_LIMIT + 1),
                relativePath,
                file_storage=file_storage,
            ),
        )

    @router.get("/files/{identifier}/download", operation_id="downloadPersonalOrKnowledgeFile")
    @router.get("/files/{identifier}/preview", operation_id="previewPersonalOrKnowledgeFile")
    def download_file(identifier: str, request: Request):
        def read(actor):
            preview = request.url.path.endswith("/preview")
            return render_enhanced_file_response(
                service.engine,
                actor,
                identifier,
                preview=preview,
                range_header=request.headers.get("range"),
                project_authorizer=project_authorizer,
                file_storage=file_storage,
            )

        return bundle_request(request, read)

    @router.get("/jobs")
    def knowledge_jobs(
        request: Request,
        resourceId: str = "",
        page: int | None = None,
        pageSize: int | None = None,
        q: str = "",
        kind: str = "",
        status: str = "",
    ):
        return bundle_request(
            request,
            lambda actor: list_jobs(
                service.engine, actor, resourceId, page, pageSize, q, kind, status
            ),
        )

    @router.post("/jobs/{identifier}/retry")
    def knowledge_job_retry(identifier: str, request: Request):
        return bundle_request(
            request,
            lambda actor: retry_job(
                service.engine,
                actor,
                job=identifier,
                project_authorizer=project_authorizer,
            ),
        )

    @router.post("/knowledge-spaces/{identifier}/documents/{document}/retry")
    def knowledge_document_retry(identifier: str, document: str, request: Request):
        return bundle_request(
            request,
            lambda actor: retry_job(
                service.engine,
                actor,
                resource=identifier,
                document=document,
                project_authorizer=project_authorizer,
            ),
        )

    @router.post("/knowledge-spaces/{identifier}/search")
    def knowledge_search_query(identifier: str, body: dict, request: Request):
        return bundle_request(
            request,
            lambda actor: knowledge_search(
                service.engine,
                actor,
                identifier,
                body,
                search_index,
                project_authorizer=project_authorizer,
            ),
        )

    @router.post("/knowledge-spaces/{identifier}/documents")
    def bind_document(identifier: str, body: dict, request: Request):
        return bundle_request(
            request,
            lambda actor: mutate_document(
                service.engine,
                actor,
                identifier,
                file_id=body.get("fileId"),
                project_authorizer=project_authorizer,
                file_storage=file_storage,
            ),
        )

    @router.post("/knowledge-spaces/{identifier}/documents/{document}/versions")
    def replace_document(identifier: str, document: str, body: dict, request: Request):
        return bundle_request(
            request,
            lambda actor: mutate_document(
                service.engine,
                actor,
                identifier,
                document=document,
                file_id=body.get("fileId"),
                project_authorizer=project_authorizer,
                file_storage=file_storage,
            ),
        )

    @router.delete("/knowledge-spaces/{identifier}/documents/{document}")
    def delete_document(identifier: str, document: str, request: Request):
        return bundle_request(
            request,
            lambda actor: mutate_document(
                service.engine,
                actor,
                identifier,
                document=document,
                delete=True,
                project_authorizer=project_authorizer,
            ),
        )

    @router.get("/knowledge-spaces/{identifier}/documents")
    def knowledge_document_list(
        identifier: str,
        request: Request,
        page: int | None = None,
        pageSize: int | None = None,
        q: str = "",
        keyword: str = "",
        status: str = "",
        sort: str = "",
    ):
        return bundle_request(
            request,
            lambda actor: knowledge_documents(
                service.engine,
                actor,
                identifier,
                page=page,
                size=pageSize,
                q=q,
                keyword=keyword,
                status=status,
                sort=sort,
                project_authorizer=project_authorizer,
            ),
        )

    @router.get("/knowledge-spaces/{identifier}/documents/{document}/versions")
    def knowledge_document_versions(
        identifier: str,
        document: str,
        request: Request,
        page: int | None = None,
        pageSize: int | None = None,
        q: str = "",
        status: str = "",
    ):
        return bundle_request(
            request,
            lambda actor: knowledge_documents(
                service.engine,
                actor,
                identifier,
                document=document,
                page=page,
                size=pageSize,
                q=q,
                status=status,
                project_authorizer=project_authorizer,
            ),
        )

    @router.get("/resource-bundles")
    def resource_bundles(
        request: Request,
        page: int | None = None,
        pageSize: int | None = None,
        q: str = "",
    ):
        return bundle_request(
            request,
            lambda actor: read_bundles(
                service.engine, actor, page=page, size=pageSize, query=q
            ),
        )

    @router.post("/resource-bundles")
    def create_bundle(body: dict, request: Request):
        return bundle_request(
            request,
            lambda actor: write_bundle(service.engine, actor, "create", body=body),
        )

    @router.put("/resource-bundles/{identifier}")
    def update_bundle(identifier: str, body: dict, request: Request):
        return bundle_request(
            request,
            lambda actor: write_bundle(
                service.engine, actor, "update", identifier, body
            ),
        )

    @router.delete("/resource-bundles/{identifier}")
    def delete_bundle(identifier: str, request: Request):
        return bundle_request(
            request,
            lambda actor: write_bundle(service.engine, actor, "delete", identifier),
        )

    @router.get("/resource-bundle-grants")
    def bundle_grants(
        bundleId: str,
        request: Request,
        page: int | None = None,
        pageSize: int | None = None,
    ):
        return bundle_request(
            request,
            lambda actor: read_bundles(
                service.engine, actor, bundle_id=bundleId, page=page, size=pageSize
            ),
        )

    @router.post("/resource-bundle-grants")
    @router.post("/resource-bundle-grants/batch")
    def grant_bundle(body: dict, request: Request):
        return bundle_request(
            request,
            lambda actor: write_grants(
                service.engine,
                actor,
                body,
                batch=request.url.path.endswith("/batch"),
                directory=service.directory,
            ),
        )

    @router.delete("/resource-bundle-grants/{identifier}")
    def revoke_bundle(identifier: str, request: Request):
        return bundle_request(
            request, lambda actor: revoke_grant(service.engine, actor, identifier)
        )

    @router.get("/resources")
    def resource_list(
        request: Request,
        page: int | None = None,
        pageSize: int | None = None,
    ):
        return bundle_request(
            request,
            lambda actor: list_resources(
                service.engine, actor, request.query_params, page, pageSize
            ),
        )

    @router.get("/resources/facets")
    def resource_facets_route(request: Request):
        return bundle_request(
            request,
            lambda actor: resource_facets(service.engine, actor, request.query_params),
        )

    @router.post("/resources")
    def create_resource(body: dict, request: Request):
        try:
            return resource_write(service.engine, access(request), "create", body,
                                  project_authorizer=project_authorizer)
        except SessionError as exc:
            return error(request, exc, protected=True)

    @router.get("/resources/{identifier}")
    def resource_detail(
        identifier: str, request: Request, excludeInternal: bool = False
    ):
        return bundle_request(
            request,
            lambda actor: model_detail(
                service.engine, actor, identifier, excludeInternal
            ),
        )

    @router.put("/resources/{identifier}")
    def update_resource(identifier: str, body: dict, request: Request):
        try:
            return resource_write(
                service.engine, access(request), "update", body, identifier,
                project_authorizer=project_authorizer,
            )
        except SessionError as exc:
            return error(request, exc, protected=True)

    @router.post("/resources/{identifier}/publish")
    def publish_resource(
        identifier: str, request: Request, body: dict | None = Body(default=None)
    ):
        try:
            return resource_write(
                service.engine, access(request), "publish", body or {}, identifier,
                project_authorizer=project_authorizer,
            )
        except SessionError as exc:
            return error(request, exc, protected=True)

    @router.post("/resources/{identifier}/favorite")
    def favorite_resource_route(
        identifier: str, request: Request, body: dict | None = Body(default=None)
    ):
        return bundle_request(
            request,
            lambda actor: favorite_resource(
                service.engine, actor, identifier, bool((body or {}).get("favorite", True))
            ),
        )

    @router.post("/resources/{identifier}/disable")
    def disable_resource_route(identifier: str, request: Request):
        return bundle_request(
            request,
            lambda actor: disable_resource(service.engine, actor, identifier),
        )

    @router.delete("/resources/{identifier}")
    def delete_resource_route(identifier: str, request: Request):
        return bundle_request(
            request,
            lambda actor: delete_resource(service.engine, actor, identifier),
        )

    @router.get("/resources/{identifier}/versions")
    def resource_versions(
        identifier: str,
        request: Request,
        page: int | None = None,
        pageSize: int | None = None,
    ):
        try:
            return model_versions(
                service.engine, access(request), identifier, page, pageSize
            )
        except SessionError as exc:
            return error(request, exc, protected=True)

    @router.get("/auth/me")
    def me(request: Request):
        try:
            return access(request)
        except SessionError as exc:
            return error(request, exc, protected=True)

    @router.get("/navigation")
    def navigation(request: Request):
        try:
            actor = access(request)
            if actor["platformAdmin"] or actor["userId"].startswith("api-key:"):
                return navigation_for(actor)
            return navigation_for(actor, *navigation_inputs(service.engine, actor))
        except SessionError as exc:
            return error(request, exc, protected=True)

    @router.get("/roles")
    def roles(request: Request):
        try:
            actor = access(request)
        except SessionError as exc:
            return error(request, exc, protected=True)
        try:
            return role_catalog(service.engine, actor)
        except SessionError as exc:
            return error(request, exc, protected=True)

    @router.post("/roles")
    @router.put("/roles/{role_id}")
    def write_role(body: dict, request: Request, role_id: str | None = None):
        try:
            actor = access(request)
        except SessionError as exc:
            return error(request, exc, protected=True)
        try:
            return save_role(service.engine, actor, body, role_id)
        except SessionError as exc:
            return error(request, exc)

    @router.get("/role-assignments")
    def assignments(
        request: Request, roleId: str = "", subjectType: str = "", subjectId: str = ""
    ):
        try:
            return role_assignments(
                service.engine, access(request), roleId, subjectType, subjectId
            )
        except SessionError as exc:
            return error(request, exc, protected=True)

    @router.post("/role-assignments")
    @router.post("/role-assignments/batch")
    def assign(body: dict, request: Request):
        return mutate_assignment(
            request,
            lambda actor: assign_roles(
                service.engine,
                actor,
                body,
                batch=request.url.path.endswith("/batch"),
                directory=service.directory,
            ),
        )

    @router.delete("/role-assignments/{identifier}")
    def revoke(identifier: str, request: Request):
        return mutate_assignment(
            request, lambda actor: revoke_role(service.engine, actor, identifier)
        )

    def mutate_assignment(request, work):
        try:
            actor = access(request)
        except SessionError as exc:
            return error(request, exc, protected=True)
        try:
            return work(actor)
        except SessionError as exc:
            return error(request, exc)

    @router.get("/identity/users")
    def users(
        request: Request,
        page: int | None = None,
        pageSize: int | None = None,
        q: str = "",
        orgId: str = "",
        role: str = "",
        status: str = "",
        enabled: bool | None = None,
        source: str = "local",
        searchBy: str = "",
    ):
        def read(actor):
            if source not in ("local", "userhub"):
                raise SessionError(
                    400, "VALIDATION_FAILED", "人员来源须为local或userhub"
                )
            selected_page = (
                page if page is not None else 1 if pageSize is not None else None
            )
            size = pageSize if pageSize is not None else 20
            if selected_page is not None and (
                selected_page < 1
                or not 1 <= size <= 100
                or (selected_page - 1) * size > 2**31 - 1
            ):
                raise SessionError(
                    400, "VALIDATION_FAILED", "页码须大于0，每页条数须在1到100之间"
                )
            if source == "userhub":
                if role.strip() or status.strip() or enabled is not None:
                    raise SessionError(
                        400,
                        "VALIDATION_FAILED",
                        "用户中心查询不支持平台角色或本地状态筛选",
                    )
                return search_users(
                    service.engine,
                    service.directory,
                    actor,
                    page=selected_page or 1,
                    size=size,
                    query=q,
                    field=searchBy,
                    org=orgId if orgId.strip() else None,
                )
            state = (
                enabled
                if enabled is not None
                else {"ENABLED": True, "DISABLED": False}.get(status)
            )
            return user_page(
                service.engine,
                actor,
                query=q if q.strip() else None,
                org=orgId if orgId.strip() else None,
                role=role if role.strip() else None,
                enabled=state,
                page=selected_page,
                page_size=size,
            )

        return mutate_assignment(request, read)

    @router.post("/identity/users/{user_id}/refresh")
    def user_refresh(user_id: str, request: Request):
        return mutate_assignment(
            request,
            lambda actor: refresh_user(
                service.engine, service.directory, actor, user_id
            ),
        )

    @router.post("/identity/users/sync")
    def user_sync(request: Request):
        return mutate_assignment(
            request, lambda actor: sync_users(service.engine, service.directory, actor)
        )

    @router.get("/identity/users/lookup")
    def user_lookup(ids: str, request: Request):
        def read(_actor):
            selected = list(
                dict.fromkeys(item for item in ids.split(",") if item.strip())
            )
            if len(selected) > 100 or any(len(item) > 240 for item in selected):
                raise SessionError(400, "VALIDATION_FAILED", "每次最多回显100个人员ID")
            return users_by_id(service.engine, selected)

        return mutate_assignment(request, read)

    @router.get("/identity/organizations")
    def organization_list(
        request: Request,
        page: int = 1,
        pageSize: int = 13,
        q: str = "",
        parentId: str = "",
    ):
        def read(actor):
            if (
                page < 1
                or not 1 <= pageSize <= 100
                or (page - 1) * pageSize > 2**31 - 1
            ):
                raise SessionError(
                    400, "VALIDATION_FAILED", "页码须大于0，每页条数须在1到100之间"
                )
            return organizations(
                service.engine,
                actor,
                parent=parentId if parentId.strip() else None,
                query=q if q.strip() else None,
                page=page,
                page_size=pageSize,
            )

        return mutate_assignment(request, read)

    @router.post("/identity/organizations/sync")
    def organization_sync(request: Request):
        return mutate_assignment(
            request,
            lambda actor: sync_organizations(service.engine, service.directory, actor),
        )

    @router.get("/identity/organizations/lookup")
    def organization_lookup(ids: str, request: Request):
        def read(actor):
            selected = list(
                dict.fromkeys(item for item in ids.split(",") if item.strip())
            )
            if len(selected) > 100 or any(
                len(item) > 240 or item != item.strip() for item in selected
            ):
                raise SessionError(
                    400,
                    "VALIDATION_FAILED",
                    "每次最多回显100个组织ID，ID须为有效字符串",
                )
            return organizations(service.engine, actor, ids=selected)

        return mutate_assignment(request, read)

    @router.post("/auth/logout")
    def logout(request: Request, response: Response):
        try:
            result = access(request, logout=True)
        except SessionError as exc:
            return error(request, exc, protected=True)
        response.delete_cookie("NP_SESSION", httponly=True, samesite="lax")
        return result

    mount_agent_assets(router, service.engine, access, error, text_model=text_model)
    creation_svc = mount_creation(router, service.engine, access, error)
    chat = mount_chat(
        router,
        service,
        text_model,
        access,
        error,
        tools=local_tools,
        max_tool_rounds=max_tool_rounds,
        search_index=search_index,
        creation_service=creation_svc,
        http_allowed_origins=http_allowed_origins,
        credential_encryption_key=credential_encryption_key,
        gims_config=gims_config,
        http_transport=http_transport,
        mcp_transport=mcp_transport,
        project_authorizer=project_authorizer,
    )
    if shutdown_registry is not None:
        shutdown_registry.register(chat)
    mount_audits(router, service.engine, access, error, attachment_collector=attachment_collector)
    mount_http_requests(
        router,
        service.engine,
        access,
        error,
        allowed_origins=http_allowed_origins,
        encryption_key=credential_encryption_key,
        gims_config=gims_config,
        http_transport=http_transport,
    )
    mount_capabilities(
        router,
        service.engine,
        access,
        error,
        allowed_origins=http_allowed_origins,
        encryption_key=credential_encryption_key,
        gims_config=gims_config,
        http_transport=http_transport,
        mcp_transport=mcp_transport,
    )
    from service.vector_credentials import CredentialCipher as VectorCredentialCipher

    vector_cipher = (
        VectorCredentialCipher(credential_encryption_key)
        if credential_encryption_key
        else None
    )
    mount_vector_credentials(router, service.engine, access, error, cipher=vector_cipher)
    mount_graphs(router, service.engine, access, error, text_model=text_model)
    mount_personal_files_and_memory(router, service.engine, access, error, include_file_streaming=False,
                                    memory_vector_settings=memory_vector_settings)
    mount_session_shares(router, service.engine, access, error)

    def _schedule_run_starter(actor, schedule_id, resource_id, parameters, trigger_id, _frozen_resources):
        import asyncio
        import json as _json
        import threading

        session = chat.create(actor, {"title": f"定时计划:{schedule_id}", "agentId": resource_id})
        payload_text = (
            parameters.get("input")
            if isinstance(parameters, dict) and isinstance(parameters.get("input"), str)
            else _json.dumps(parameters or {}, ensure_ascii=False)
        )
        run_id, work = chat.accept(
            actor,
            session["id"],
            {
                "clientRequestId": trigger_id,
                "resourceId": resource_id,
                "input": payload_text,
            },
        )
        if work is not None:
            try:
                loop = asyncio.get_running_loop()
            except RuntimeError:
                loop = None
            if loop is not None and loop.is_running():
                loop.call_soon_threadsafe(chat.schedule, actor, run_id, work)
            else:
                def _run_bg():
                    async def _exec():
                        chat.schedule(actor, run_id, work)
                        task = chat.tasks.get(run_id)
                        if task is not None:
                            await task
                    asyncio.run(_exec())

                threading.Thread(target=_run_bg, daemon=True).start()
        return {"id": run_id, "sessionId": session["id"]}

    if schedule_service is not None and schedule_service.run_starter is None:
        schedule_service.run_starter = _schedule_run_starter
    mount_schedules(
        router,
        service.engine,
        access,
        error,
        run_starter=_schedule_run_starter,
        schedule_service=schedule_service,
    )
    ag_ui_svc = mount_ag_ui(
        router,
        service.engine,
        access,
        error,
        creation_service=creation_svc,
        text_model=text_model,
    )
    if shutdown_registry is not None:
        shutdown_registry.register(ag_ui_svc)
    mount_knowledge_extras(
        router,
        service.engine,
        access,
        error,
        project_client=project_client,
        vector_settings=vector_settings,
    )
    mount_identity_resource_extras(
        router,
        service.engine,
        access,
        error,
        encryption_key=credential_encryption_key,
    )
    mount_operations_extras(router, service.engine, access, error)
    return router
