"""知识库自定义向量凭证 HTTP 路由（对齐 KnowledgeVectorCredentialController.java）。"""

from fastapi import Body, Request

from service.local_session import SessionError
from service.vector_credentials import save_vector_credential


def mount_vector_credentials(router, engine, access, error, *, cipher=None, store=None):
    """在共享 APIRouter（前缀 /api）上挂载专用向量凭证保存接口。"""

    @router.post("/knowledge-vector-credentials")
    def create_knowledge_vector_credential(request: Request, body: dict = Body(...)):
        try:
            actor = access(request)
            return save_vector_credential(engine, actor, body, cipher=cipher, store=store)
        except SessionError as exc:
            return error(request, exc, protected=True)
