"""知识图谱 HTTP 与 SSE 路由（对齐 GraphController.java）。"""

import asyncio

from fastapi import Body, Request
from fastapi.responses import StreamingResponse

from service.graphs import (
    create_graph_entity,
    create_graph_relation,
    delete_graph_entity,
    delete_graph_relation,
    extract_graph_stream,
    get_graph_data,
    get_graph_source,
    get_graph_statistics,
    list_graph_versions,
    merge_graph_entities,
    query_graph,
    update_graph_entity,
    update_graph_relation,
)
from service.local_session import SessionError


def mount_graphs(router, engine, access, error, *, text_model=None, repo=None):
    """在共享 APIRouter（前缀 /api）上挂载知识图谱全部 13 个接口。"""

    def run(request: Request, work):
        try:
            return work(access(request))
        except SessionError as exc:
            return error(request, exc, protected=True)

    @router.get("/graphs/{graph_id}/data")
    def graph_data(graph_id: str, request: Request):
        return run(
            request,
            lambda actor: get_graph_data(engine, actor, graph_id, dict(request.query_params), repo=repo),
        )

    @router.get("/graphs/{graph_id}/statistics")
    def graph_statistics(graph_id: str, request: Request):
        return run(request, lambda actor: get_graph_statistics(engine, actor, graph_id, repo=repo))

    @router.post("/graphs/{graph_id}/entities")
    def graph_create_entity(graph_id: str, request: Request, body: dict = Body(...)):
        return run(request, lambda actor: create_graph_entity(engine, actor, graph_id, body, repo=repo))

    @router.put("/graphs/{graph_id}/entities/{entity_id}")
    def graph_update_entity(graph_id: str, entity_id: str, request: Request, body: dict = Body(...)):
        return run(request, lambda actor: update_graph_entity(engine, actor, graph_id, entity_id, body, repo=repo))

    @router.delete("/graphs/{graph_id}/entities/{entity_id}")
    def graph_delete_entity(graph_id: str, entity_id: str, request: Request):
        return run(request, lambda actor: delete_graph_entity(engine, actor, graph_id, entity_id, repo=repo))

    @router.post("/graphs/{graph_id}/entities/{entity_id}/merge")
    def graph_merge_entity(graph_id: str, entity_id: str, request: Request, body: dict = Body(...)):
        return run(
            request,
            lambda actor: merge_graph_entities(
                engine, actor, graph_id, entity_id, str((body or {}).get("sourceId") or ""), repo=repo
            ),
        )

    @router.post("/graphs/{graph_id}/relations")
    def graph_create_relation(graph_id: str, request: Request, body: dict = Body(...)):
        return run(request, lambda actor: create_graph_relation(engine, actor, graph_id, body, repo=repo))

    @router.put("/graphs/{graph_id}/relations/{relation_id}")
    def graph_update_relation(graph_id: str, relation_id: str, request: Request, body: dict = Body(...)):
        return run(request, lambda actor: update_graph_relation(engine, actor, graph_id, relation_id, body, repo=repo))

    @router.delete("/graphs/{graph_id}/relations/{relation_id}")
    def graph_delete_relation(graph_id: str, relation_id: str, request: Request):
        return run(request, lambda actor: delete_graph_relation(engine, actor, graph_id, relation_id, repo=repo))

    @router.get("/graphs/{graph_id}/versions")
    def graph_versions(
        graph_id: str,
        request: Request,
        page: int | None = None,
        pageSize: int | None = None,
        q: str = "",
    ):
        return run(
            request,
            lambda actor: list_graph_versions(engine, actor, graph_id, page=page, page_size=pageSize, q=q, repo=repo),
        )

    @router.get("/graphs/{graph_id}/sources/{source_id}")
    def graph_source(graph_id: str, source_id: str, request: Request):
        return run(request, lambda actor: get_graph_source(engine, actor, graph_id, source_id, repo=repo))

    @router.post("/graphs/{graph_id}/query")
    def graph_query(graph_id: str, request: Request, body: dict = Body(...)):
        return run(request, lambda actor: query_graph(engine, actor, graph_id, body, repo=repo))

    @router.post("/graphs/{graph_id}/extract")
    async def graph_extract(graph_id: str, request: Request, body: dict = Body(...)):
        try:
            actor = await asyncio.to_thread(access, request)
            stream = await extract_graph_stream(engine, actor, graph_id, body, text_model, rebuild=False, repo=repo)
        except SessionError as exc:
            return error(request, exc, protected=True)
        return StreamingResponse(
            stream,
            media_type="text/event-stream",
            headers={"Cache-Control": "no-cache", "X-Accel-Buffering": "no"},
        )

    @router.post("/graphs/{graph_id}/rebuild")
    async def graph_rebuild(graph_id: str, request: Request, body: dict = Body(...)):
        try:
            actor = await asyncio.to_thread(access, request)
            stream = await extract_graph_stream(engine, actor, graph_id, body, text_model, rebuild=True, repo=repo)
        except SessionError as exc:
            return error(request, exc, protected=True)
        return StreamingResponse(
            stream,
            media_type="text/event-stream",
            headers={"Cache-Control": "no-cache", "X-Accel-Buffering": "no"},
        )
