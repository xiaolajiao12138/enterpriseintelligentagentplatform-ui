"""个人虚拟目录、文件增强下载/预览与个人长期记忆 HTTP 路由。

对齐 Java 源码：
- PersonalFileController.java（/api/file-folders、/api/files/{id}）
- KnowledgeController.java（/api/files、/api/files/{id}/download|preview、/api/memories*）
"""

from fastapi import Body, Request

from service.local_session import SessionError
from service.personal_files_and_memory import (
    create_folder,
    create_memory,
    forget_memory,
    list_folders,
    list_memories,
    list_memory_jobs,
    list_personal_files,
    move_folder,
    recall_memories,
    remove_folder,
    remove_personal_file,
    render_enhanced_file_response,
    update_memory,
    update_personal_file,
)


def mount_personal_files_and_memory(
    router,
    engine,
    access,
    error,
    *,
    file_repo=None,
    memory_repo=None,
    memory_vector_settings=None,
    memory_embed_fn=None,
    memory_vector_search_fn=None,
    include_file_streaming: bool = False,
    file_parser_fn=None,
):
    """在共享 APIRouter（前缀 /api）上挂载个人虚拟目录、文件管理及个人长期记忆接口。

    include_file_streaming=True 时同时挂载增强版 /files/{id}/download 与 /files/{id}/preview
    （默认 False，避免与 local_session.py 中尚未替换的旧下载路由冲突；integrator 替换旧路由后可置 True
    或直接在旧路由中委托 render_enhanced_file_response）。
    """

    def run(request: Request, work):
        try:
            return work(access(request))
        except SessionError as exc:
            return error(request, exc, protected=True)

    # ---- 个人虚拟目录与文件生命周期 ----

    @router.get("/file-folders")
    def get_file_folders(request: Request):
        return run(request, lambda actor: list_folders(engine, actor, repo=file_repo))

    @router.post("/file-folders")
    def post_file_folder(request: Request, body: dict = Body(...)):
        return run(request, lambda actor: create_folder(engine, actor, (body or {}).get("path"), repo=file_repo))

    @router.put("/file-folders/{folder_id}")
    def put_file_folder(folder_id: str, request: Request, body: dict = Body(...)):
        return run(
            request, lambda actor: move_folder(engine, actor, folder_id, (body or {}).get("path"), repo=file_repo)
        )

    @router.delete("/file-folders/{folder_id}")
    def delete_file_folder(folder_id: str, request: Request):
        return run(request, lambda actor: remove_folder(engine, actor, folder_id, repo=file_repo))

    @router.get("/files")
    def get_personal_files(
        request: Request,
        page: int | None = None,
        pageSize: int | None = None,
        q: str = "",
        status: str = "",
        directoryPath: str | None = None,
    ):
        return run(
            request,
            lambda actor: list_personal_files(
                engine,
                actor,
                page=page,
                page_size=pageSize,
                q=q,
                status=status,
                directory_path=directoryPath,
                repo=file_repo,
            ),
        )

    @router.put("/files/{file_id}")
    def put_personal_file(file_id: str, request: Request, body: dict = Body(...)):
        return run(
            request,
            lambda actor: update_personal_file(
                engine,
                actor,
                file_id,
                (body or {}).get("name"),
                (body or {}).get("directoryPath"),
                repo=file_repo,
            ),
        )

    @router.delete("/files/{file_id}")
    def delete_personal_file(file_id: str, request: Request):
        return run(request, lambda actor: remove_personal_file(engine, actor, file_id, repo=file_repo))

    if include_file_streaming:
        @router.get("/files/{file_id}/download")
        @router.get("/files/{file_id}/preview")
        def enhanced_file_stream(file_id: str, request: Request):
            preview = request.url.path.endswith("/preview")
            return run(
                request,
                lambda actor: render_enhanced_file_response(
                    engine,
                    actor,
                    file_id,
                    preview=preview,
                    range_header=request.headers.get("range"),
                    parser_fn=file_parser_fn,
                ),
            )

    # ---- 个人长期记忆 ----

    @router.get("/memories")
    def get_memories(
        request: Request,
        page: int | None = None,
        pageSize: int | None = None,
        q: str = "",
        keyword: str = "",
        tag: str = "",
        status: str = "",
    ):
        return run(
            request,
            lambda actor: list_memories(
                engine,
                actor,
                page=page,
                page_size=pageSize,
                q=q,
                keyword=keyword,
                tag=tag,
                status=status,
                repo=memory_repo,
            ),
        )

    @router.post("/memories")
    def post_memory(request: Request, body: dict = Body(...)):
        return run(
            request,
            lambda actor: create_memory(
                engine, actor, body, vector_settings=memory_vector_settings, repo=memory_repo
            ),
        )

    @router.post("/memories/recall")
    def post_memory_recall(request: Request, body: dict = Body(...)):
        return run(
            request,
            lambda actor: recall_memories(
                engine,
                actor,
                body,
                vector_settings=memory_vector_settings,
                embed_fn=memory_embed_fn,
                vector_search_fn=memory_vector_search_fn,
                repo=memory_repo,
            ),
        )

    @router.get("/memories/jobs")
    def get_memory_jobs(
        request: Request,
        page: int | None = None,
        pageSize: int | None = None,
        q: str = "",
        kind: str = "",
        status: str = "",
    ):
        return run(
            request,
            lambda actor: list_memory_jobs(
                engine, actor, page=page, page_size=pageSize, q=q, kind=kind, status=status, repo=memory_repo
            ),
        )

    @router.put("/memories/{memory_id}")
    def put_memory(memory_id: str, request: Request, body: dict = Body(...)):
        return run(
            request,
            lambda actor: update_memory(
                engine, actor, memory_id, body, vector_settings=memory_vector_settings, repo=memory_repo
            ),
        )

    @router.delete("/memories/{memory_id}")
    def delete_memory(memory_id: str, request: Request):
        return run(request, lambda actor: forget_memory(engine, actor, memory_id, repo=memory_repo))
