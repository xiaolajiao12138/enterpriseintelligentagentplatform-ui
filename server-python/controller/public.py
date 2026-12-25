from fastapi import APIRouter, HTTPException
from service.public import PublicService
from sqlalchemy.exc import SQLAlchemyError


def public_routes(service: PublicService) -> APIRouter:
    router = APIRouter(prefix="/api")

    @router.get("/health")
    def health():
        try:
            return service.health()
        except SQLAlchemyError:
            # 数据库驱动错误可能包含连接信息，不返回给客户端。
            raise HTTPException(503, "数据库不可用") from None

    router.add_api_route("/auth/mode", service.auth_mode, methods=["GET"])
    return router
