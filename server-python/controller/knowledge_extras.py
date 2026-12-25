"""知识库策略、项目候选、统计、切片查看与重建 HTTP 路由（补齐 KnowledgeController 5 条历史接口）。"""

from fastapi import Query, Request

from service.knowledge_extras import (
    get_knowledge_statistics,
    list_document_chunks,
    list_knowledge_policies,
    list_policy_projects,
    rebuild_knowledge_space,
)
from service.local_session import SessionError


def mount_knowledge_extras(
    router,
    engine,
    access,
    error,
    *,
    project_client=None,
    vector_settings=None,
):
    """在共享 APIRouter（前缀 /api）上挂载知识库 5 条补全接口。"""

    def run(request: Request, work):
        try:
            return work(access(request))
        except SessionError as exc:
            return error(request, exc, protected=True)

    @router.get("/knowledge-policies")
    def knowledge_policies(request: Request):
        return run(request, lambda actor: list_knowledge_policies(engine, actor))

    @router.get("/knowledge-policies/projects")
    def knowledge_policy_projects(request: Request, policyResourceId: str = Query(...)):
        return run(
            request,
            lambda actor: list_policy_projects(
                engine, actor, policyResourceId, project_client=project_client
            ),
        )

    @router.get("/knowledge-spaces/{resource_id}/statistics")
    def knowledge_space_statistics(resource_id: str, request: Request):
        return run(
            request,
            lambda actor: get_knowledge_statistics(
                engine, actor, resource_id, vector_settings=vector_settings
            ),
        )

    @router.get("/knowledge-spaces/{resource_id}/documents/{document_id}/chunks")
    def knowledge_document_chunks(
        resource_id: str,
        document_id: str,
        request: Request,
        page: int | None = None,
        pageSize: int | None = None,
        q: str = "",
        keyword: str = "",
    ):
        return run(
            request,
            lambda actor: list_document_chunks(
                engine,
                actor,
                resource_id,
                document_id,
                page=page,
                page_size=pageSize,
                q=q,
                keyword=keyword,
            ),
        )

    @router.post("/knowledge-spaces/{resource_id}/rebuild")
    def knowledge_space_rebuild(resource_id: str, request: Request):
        return run(request, lambda actor: rebuild_knowledge_space(engine, actor, resource_id))
