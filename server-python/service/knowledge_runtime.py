"""生产级知识库后台索引 Worker 与向量检索服务（严格对齐 KnowledgeService.java & KnowledgeData.java）。

核心契约：
1. 从部署配置自动装配平台默认向量连接（Qdrant/Milvus/Weaviate/pgvector/Elasticsearch）、Docling 解析器与 LangChain OpenAIEmbeddings。
2. 同时支持普通知识库（DEFAULT 向量连接）与自定义向量连接（CUSTOM 专用目标摘要加密密钥）。
3. 换版与旧索引可见性：上传新版本、失败重试或整库重建进入 QUEUED/RUNNING/FAILED 期间，自动通过 kb_document.previous_*
   位图快照与旧 ACTIVE 代次保留上一代成功索引继续提供检索；新代激活成功后原子切换并入队 DELETE_INDEX 清理远端旧集合。
4. 权限与撤权实时核验：索引与检索均实时核验主体启用状态、资源 USE/VIEW/EDIT 权限及项目策略范围，撤权后立即拒绝。
"""

from __future__ import annotations

from datetime import datetime, timezone
from hashlib import sha256
import json
import logging
from time import monotonic
from typing import Any, Callable, Mapping, Sequence
from uuid import uuid4

from sqlalchemy import text
from sqlalchemy.orm import Session

from repository.bootstrap import lock
from repository.knowledge_documents import current_document, enqueue_job
from repository.model_resources import directory_row, snapshots
from service.capabilities import resolve_secret_reference
from service.docling_parser import DoclingSettings, is_text_document, parse_knowledge_document
from service.file_storage import load_file_record, read_file_bytes
from service.metal_drawing import (
    DrawingSource,
    MetalDrawingParser,
    MetalPageReportStore,
    MetalStatus,
)
from service.knowledge_chunking import (
    Segment,
    build_persisted_chunks,
    candidate_fetch_limit,
    java_name_uuid_from_bytes,
    keyword_recall_with_parent_child,
    merge_and_rerank_hits,
    parse_chunk_settings,
    vectorizable_chunks,
)
from service.knowledge_extras import (
    ProjectAuthorization,
    _reconstruct_previous_index,
    require_knowledge_policy,
)
from service.langchain_embeddings import create_langchain_embeddings, resolve_embedding_model_config
from service.local_session import LocalSessionService, SessionError
from service.model_resources import current_actions, require
from service.vector_credentials import (
    CredentialCipher as VectorCredentialCipher,
    KnowledgeVectorSettings,
    VectorStoreGateway,
    same_vector_store,
    vector_snapshot,
)


PREVIOUS_FIELDS: tuple[str, ...] = (
    "id",
    "resourceId",
    "fileId",
    "name",
    "sourceVersion",
    "status",
    "jobId",
    "collection",
    "embeddingModelId",
    "chunkCount",
    "errorCode",
    "error",
    "createdAt",
    "activeGeneration",
    "embeddingModelVersion",
    "indexConfig",
    "indexConfig.qdrantUrl",
    "indexConfig.qdrantCredentialRef",
    "indexSettings",
    "indexSettings.chunkSize",
    "indexSettings.chunkOverlap",
    "indexSettings.ocrModelId",
    "indexConfig:null",
    "indexSettings:null",
    "indexSettings.chunkStrategy",
    "indexConfig.vectorType",
    "indexSettings.parentChunkSize",
)


def _now_iso() -> str:
    return datetime.now(timezone.utc).isoformat().replace("+00:00", "Z")


def generation_uuid(doc_id: str, original_generation: str) -> str:
    """与 Java KnowledgeData.generationId 完全一致的全局代次 UUID。"""
    return java_name_uuid_from_bytes(f"kb-generation:{doc_id}:{original_generation}".encode("utf-8"))


def collection_name_of(doc_id: str, job_id: str) -> str:
    """与 Java KnowledgeService.index 完全一致的向量集合名称。"""
    return f"newplatform_k_{doc_id.replace('-', '_')}_{job_id.replace('-', '_')}"


def _encode_previous_bitmap(previous: Mapping[str, Any]) -> int:
    bits = 0
    idx_cfg = previous.get("indexConfig") if isinstance(previous.get("indexConfig"), Mapping) else {}
    idx_set = previous.get("indexSettings") if isinstance(previous.get("indexSettings"), Mapping) else {}
    for idx, field in enumerate(PREVIOUS_FIELDS):
        if field.endswith(":null"):
            key = field[:-5]
            present = key in previous and previous.get(key) is None
        elif field.startswith("indexConfig."):
            present = field.split(".", 1)[1] in idx_cfg
        elif field.startswith("indexSettings."):
            present = field.split(".", 1)[1] in idx_set
        else:
            present = field in previous
        if present:
            bits |= 1 << idx
    return bits


def preserve_previous_index_in_db(db, doc_id: str) -> str | None:
    """在文档换版、重试或重建进入 QUEUED 前保存当前活动索引到 previous_* 列，并返回仍需保留的旧 active_generation_id。"""
    row = db.execute(
        text(
            """
            SELECT d.*, v.file_id AS cur_file_id,
                   g.id AS g_id, g.original_generation_id, g.source_version AS g_source_version,
                   g.collection_name, g.embedding_model_id AS g_embedding_model_id,
                   g.embedding_model_version AS g_embedding_model_version,
                   g.vector_type AS g_vector_type, g.vector_endpoint AS g_vector_endpoint,
                   g.vector_credential_ref AS g_vector_credential_ref,
                   g.chunk_size AS g_chunk_size, g.chunk_overlap AS g_chunk_overlap,
                   g.chunk_strategy AS g_chunk_strategy, g.parent_chunk_size AS g_parent_chunk_size,
                   g.parser_options_json AS g_parser_options_json, g.chunk_count AS g_chunk_count
            FROM newplatform.kb_document d
            LEFT JOIN newplatform.kb_document_version v
              ON v.document_id = d.id AND v.source_version = d.source_version
            LEFT JOIN newplatform.kb_index_generation g
              ON g.id = d.active_generation_id AND g.status_cd = 'VALID'
            WHERE d.id = :id AND d.status_cd = 'VALID'
            """
        ),
        {"id": doc_id},
    ).mappings().first()
    if row is None:
        return None

    # 若当前代并非活动索引，但 previous_collection 已保存上一代有效索引，则原样保留，防止连续重试冲掉旧索引
    if not row.get("current_index_active"):
        if row.get("previous_collection"):
            return row.get("active_generation_id")
        return None

    collection = str(row.get("collection_name") or "").strip()
    if not collection or not row.get("g_id"):
        return None

    parser_opts = json.loads(row.get("g_parser_options_json") or "{}")
    ocr_model_id = str(parser_opts.get("ocrModelId") or "")
    idx_cfg: dict[str, Any] = {
        "qdrantUrl": str(row.get("g_vector_endpoint") or ""),
        "qdrantCredentialRef": str(row.get("g_vector_credential_ref") or ""),
    }
    if row.get("g_vector_type"):
        idx_cfg["vectorType"] = str(row["g_vector_type"])

    idx_settings: dict[str, Any] = {}
    if row.get("g_chunk_size") is not None:
        idx_settings["chunkSize"] = int(row["g_chunk_size"])
    if row.get("g_chunk_overlap") is not None:
        idx_settings["chunkOverlap"] = int(row["g_chunk_overlap"])
    if row.get("g_chunk_strategy"):
        idx_settings["chunkStrategy"] = str(row["g_chunk_strategy"])
    if row.get("g_parent_chunk_size") is not None:
        idx_settings["parentChunkSize"] = int(row["g_parent_chunk_size"])
    idx_settings["ocrModelId"] = ocr_model_id

    created_at = row.get("source_created_at_text") or (
        row["source_created_at"].isoformat().replace("+00:00", "Z") if row.get("source_created_at") else ""
    )
    prev_obj: dict[str, Any] = {
        "id": str(row["id"]),
        "resourceId": str(row["knowledge_resource_id"]),
        "fileId": str(row.get("cur_file_id") or ""),
        "name": str(row.get("name") or ""),
        "sourceVersion": int(row.get("g_source_version") or row.get("source_version") or 1),
        "status": "INDEXED",
        "jobId": str(row.get("latest_job_id") or ""),
        "collection": collection,
        "embeddingModelId": str(row.get("g_embedding_model_id") or ""),
        "chunkCount": int(row.get("g_chunk_count") or 0),
        "errorCode": "",
        "error": "",
        "createdAt": created_at,
        "activeGeneration": str(row.get("original_generation_id") or row.get("latest_job_id") or ""),
        "indexConfig": idx_cfg,
    }
    if row.get("g_embedding_model_version") is not None:
        prev_obj["embeddingModelVersion"] = int(row["g_embedding_model_version"])
    if row.get("document_index_settings_present"):
        prev_obj["indexSettings"] = idx_settings

    bitmap = _encode_previous_bitmap(prev_obj)
    db.execute(
        text(
            """
            UPDATE newplatform.kb_document SET
                previous_index_fields = :bitmap,
                previous_id = :p_id,
                previous_resource_id = :p_res,
                previous_file_id = :p_file,
                previous_name = :p_name,
                previous_source_version = :p_ver,
                previous_status = 'INDEXED',
                previous_job_id = :p_job,
                previous_collection = :p_col,
                previous_embedding_model_id = :p_emb,
                previous_chunk_count = :p_cnt,
                previous_error_code = '',
                previous_error_message = '',
                previous_created_at = :p_created,
                previous_active_generation = :p_act_gen,
                previous_embedding_model_version = :p_emb_ver,
                previous_vector_type = :p_vtype,
                previous_vector_endpoint = :p_vurl,
                previous_vector_credential_ref = :p_vref,
                previous_chunk_size = :p_csize,
                previous_chunk_overlap = :p_coverlap,
                previous_chunk_strategy = :p_cstrat,
                previous_parent_chunk_size = :p_cpsize,
                previous_ocr_model_id = :p_ocr,
                current_index_active = FALSE
            WHERE id = :doc_id
            """
        ),
        {
            "doc_id": doc_id,
            "bitmap": bitmap,
            "p_id": prev_obj["id"],
            "p_res": prev_obj["resourceId"],
            "p_file": prev_obj["fileId"] or None,
            "p_name": prev_obj["name"],
            "p_ver": prev_obj["sourceVersion"],
            "p_job": prev_obj["jobId"] or None,
            "p_col": collection,
            "p_emb": prev_obj["embeddingModelId"] or None,
            "p_cnt": prev_obj["chunkCount"],
            "p_created": created_at,
            "p_act_gen": prev_obj["activeGeneration"],
            "p_emb_ver": prev_obj.get("embeddingModelVersion"),
            "p_vtype": idx_cfg.get("vectorType"),
            "p_vurl": idx_cfg.get("qdrantUrl"),
            "p_vref": idx_cfg.get("qdrantCredentialRef"),
            "p_csize": idx_settings.get("chunkSize"),
            "p_coverlap": idx_settings.get("chunkOverlap"),
            "p_cstrat": idx_settings.get("chunkStrategy"),
            "p_cpsize": idx_settings.get("parentChunkSize"),
            "p_ocr": ocr_model_id,
        },
    )
    return str(row["g_id"])


def validate_knowledge_policy_access(
    db,
    actor: Mapping[str, Any],
    config: Mapping[str, Any],
    *,
    project_authorizer: Callable[..., Any] | None = None,
    project_scope: ProjectAuthorization | set[str] | None = None,
    scheduled_investment: bool = False,
    check_policy_resource: bool = True,
) -> None:
    """校验知识空间策略配置及主体项目权限（严格对齐 KnowledgePolicyService.requireProject 与 requireKnowledgeAuthorization）。"""
    has_policy = any(str(config.get(k) or "").strip() for k in ("policyType", "policyResourceId", "projectId"))
    if not has_policy:
        return
    policy_type = str(config.get("policyType") or "").strip() or "PLATFORM_ONLY"
    if policy_type not in ("PLATFORM_ONLY", "INVESTMENT_PROJECT_V1"):
        raise SessionError(400, "VALIDATION_FAILED", "知识库策略无效")
    if check_policy_resource:
        policy_res_id = str(config.get("policyResourceId") or "").strip()
        if not policy_res_id:
            raise SessionError(400, "VALIDATION_FAILED", "选择策略后必须绑定策略资源")
        require_knowledge_policy(db, actor, policy_res_id, policy_type)
    if policy_type != "INVESTMENT_PROJECT_V1":
        if str(config.get("projectId") or "").strip():
            raise SessionError(400, "VALIDATION_FAILED", "普通知识库不能绑定投资项目")
        return

    project_id = str(config.get("projectId") or "").strip()
    if not project_id:
        raise SessionError(400, "VALIDATION_FAILED", "项目策略必须绑定一个项目")

    if project_scope is not None:
        allowed = (
            set(project_scope.allowed_project_ids)
            if isinstance(project_scope, ProjectAuthorization)
            else {str(p).strip() for p in project_scope}
        )
        if project_id not in allowed:
            raise SessionError(403, "PROJECT_PERMISSION_DENIED", "当前用户没有该投资项目权限")
        return

    if project_authorizer is None:
        raise SessionError(503, "KNOWLEDGE_POLICY_UNAVAILABLE", "知识库策略服务不可用")

    dummy_resources = {
        "__policy_check__": {
            "type": "KNOWLEDGE",
            "config": {"policyType": "INVESTMENT_PROJECT_V1", "projectId": project_id},
        }
    }
    if scheduled_investment and hasattr(project_authorizer, "authorize_scheduled_investment"):
        raw = project_authorizer.authorize_scheduled_investment()
    else:
        raw = project_authorizer(actor, dummy_resources)
    if isinstance(raw, Mapping):
        allowed_ids = {str(p).strip() for p in (raw.get("allowedProjectIds") or []) if str(p).strip()}
    elif isinstance(raw, ProjectAuthorization):
        allowed_ids = set(raw.allowed_project_ids)
    else:
        allowed_ids = {str(p).strip() for p in (raw or []) if str(p).strip()}
    if project_id not in allowed_ids:
        raise SessionError(403, "PROJECT_PERMISSION_DENIED", "当前用户没有该投资项目权限")


class ProductionKnowledgeService:
    """生产级知识库索引执行器与检索服务。"""

    def __init__(
        self,
        engine,
        *,
        sessions: LocalSessionService,
        vector_settings: KnowledgeVectorSettings,
        docling_settings: DoclingSettings,
        encryption_key: str | None = None,
        model_allowed_origins: Sequence[str] | None = None,
        project_authorizer: Callable[..., Any] | None = None,
        file_storage: Any = None,
        metal_parser: MetalDrawingParser | None = None,
        stage_observer: Callable[[str, Mapping[str, Any]], None] | None = None,
        http_client=None,
    ) -> None:
        self.engine = engine
        self.sessions = sessions
        self.vector_settings = vector_settings
        self.docling_settings = docling_settings
        self.encryption_key = encryption_key
        self.model_allowed_origins = list(model_allowed_origins) if model_allowed_origins else None
        self.project_authorizer = project_authorizer
        self.file_storage = file_storage
        self._http_client = http_client
        self.metal_parser = metal_parser or MetalDrawingParser(
            allowed_origins=self.model_allowed_origins,
            http_client=http_client,
        )
        self.stage_observer = stage_observer
        self._vector_cipher = VectorCredentialCipher(encryption_key) if encryption_key else None

    def _gateway(self) -> VectorStoreGateway:
        def _resolve_secret(ref: str) -> str:
            with self.engine.connect() as db:
                return resolve_secret_reference(db, ref, encryption_key=self.encryption_key)

        return VectorStoreGateway(
            engine=self.engine,
            settings=self.vector_settings,
            cipher=self._vector_cipher,
            secret_resolver=_resolve_secret,
            http_client=self._http_client,
        )

    def _current_actor(self, user_id: str) -> dict[str, Any]:
        if user_id.startswith("system:"):
            return {
                "userId": user_id,
                "displayName": "系统服务",
                "platformAdmin": True,
                "orgIds": [],
                "roles": ["ADMIN"],
                "roleNames": ["平台管理员"],
                "capabilities": [],
                "apiKeyId": "",
                "requestId": "",
            }
        with Session(self.engine) as db:
            return self.sessions.actor(db, user_id=user_id)

    def _verify_live_actor(self, actor: Mapping[str, Any]) -> dict[str, Any]:
        """实时复核用户未被停用且合并最新组织/角色（API Key 主体保留原样由 key 鉴权保障）。"""
        uid = str(actor.get("userId") or "")
        if not uid or uid.startswith("api-key:") or actor.get("apiKeyId") or uid.startswith("system:"):
            return dict(actor)
        live = self._current_actor(uid)
        live["requestId"] = actor.get("requestId", "")
        return live

    def mark_interrupted_on_startup(self) -> None:
        """对齐 Java KnowledgeService.markInterrupted()：启动将崩溃遗留的 INDEX 任务标为 INTERRUPTED，保留旧索引并恢复清理任务。"""
        with self.engine.begin() as db:
            stale_jobs = db.execute(
                text(
                    """
                    SELECT id, knowledge_resource_id, document_id, owner_principal_id,
                           cleanup_collection, vector_type, vector_endpoint, vector_credential_ref
                    FROM newplatform.kb_job
                    WHERE status_cd = 'VALID' AND operation = 'INDEX' AND job_status IN ('RUNNING', 'QUEUED')
                    """
                )
            ).mappings().all()
            for j in stale_jobs:
                jid = str(j["id"])
                doc_id = str(j["document_id"] or "")
                if doc_id:
                    lock(db, "knowledge-document:" + doc_id)
                db.execute(
                    text(
                        """
                        UPDATE newplatform.kb_job
                        SET job_status = 'INTERRUPTED', stage = 'INTERRUPTED',
                            error_code = 'SERVICE_RESTARTED',
                            error_message = '服务退出导致处理被中断，请显式重试',
                            row_version = row_version + 1, updated_stage_at = now(), updated_at = now()
                        WHERE id = :id
                        """
                    ),
                    {"id": jid},
                )
                if doc_id:
                    db.execute(
                        text(
                            """
                            UPDATE newplatform.kb_document
                            SET document_status = 'INTERRUPTED',
                                error_code = 'SERVICE_RESTARTED',
                                error_message = '服务退出导致处理被中断，请显式重试',
                                row_version = row_version + 1, updated_at = now()
                            WHERE id = :doc AND latest_job_id = :job AND status_cd = 'VALID'
                            """
                        ),
                        {"doc": doc_id, "job": jid},
                    )
                if j.get("cleanup_collection"):
                    self._schedule_pending_cleanup_in_tx(
                        db,
                        failed_job_id=jid,
                        resource_id=str(j["knowledge_resource_id"] or ""),
                        doc_id=doc_id,
                        owner_id=str(j["owner_principal_id"] or "system:platform"),
                        collection=str(j["cleanup_collection"]),
                        idx_cfg={
                            "vectorType": str(j.get("vector_type") or "QDRANT"),
                            "qdrantUrl": str(j.get("vector_endpoint") or ""),
                            "qdrantCredentialRef": str(j.get("vector_credential_ref") or ""),
                        },
                    )

    def _schedule_pending_cleanup_in_tx(
        self,
        db,
        *,
        failed_job_id: str,
        resource_id: str,
        doc_id: str,
        owner_id: str,
        collection: str,
        idx_cfg: Mapping[str, Any],
    ) -> None:
        if not collection:
            return
        cleanup_id = f"{failed_job_id}:cleanup"
        exists = db.execute(
            text("SELECT job_status FROM newplatform.kb_job WHERE id = :id"),
            {"id": cleanup_id},
        ).scalar()
        if exists is not None:
            return
        now = _now_iso()
        enqueue_job(
            db,
            {
                "job": cleanup_id,
                "resource": resource_id,
                "id": doc_id,
                "file": None,
                "owner": owner_id,
                "created": now,
            },
            "DELETE_INDEX",
            {"indexes": [{"collection": collection, "config": dict(idx_cfg)}]},
        )

    def _update_job_stage(self, job_id: str, stage: str, *, extra_options: Mapping[str, Any] | None = None) -> None:
        with self.engine.begin() as db:
            if extra_options is not None:
                cur_raw = db.execute(
                    text("SELECT operation_options_json FROM newplatform.kb_job WHERE id = :id"),
                    {"id": job_id},
                ).scalar()
                merged = json.loads(cur_raw or "{}")
                merged.update(extra_options)
                db.execute(
                    text(
                        """
                        UPDATE newplatform.kb_job
                        SET stage = :stage, operation_options_json = :opts,
                            row_version = row_version + 1, updated_stage_at = now(), updated_at = now()
                        WHERE id = :id
                        """
                    ),
                    {"id": job_id, "stage": stage, "opts": json.dumps(merged, ensure_ascii=False)},
                )
            else:
                db.execute(
                    text(
                        """
                        UPDATE newplatform.kb_job
                        SET stage = :stage, row_version = row_version + 1,
                            updated_stage_at = now(), updated_at = now()
                        WHERE id = :id
                        """
                    ),
                    {"id": job_id, "stage": stage},
                )

    def process_job(self, engine, job_id: str) -> str:
        """执行单条知识库后台任务（INDEX 或 DELETE_INDEX）。"""
        started = monotonic()
        with engine.connect() as db:
            job = db.execute(
                text("SELECT * FROM newplatform.kb_job WHERE id = :id AND status_cd = 'VALID'"),
                {"id": job_id},
            ).mappings().first()
            if job is None:
                raise SessionError(404, "NOT_FOUND", "任务不存在")
            if job["job_status"] not in ("QUEUED", "RUNNING"):
                return str(job["job_status"])
            operation = str(job["operation"])

        gateway = self._gateway()
        if operation == "DELETE_INDEX":
            options = json.loads(job["operation_options_json"] or "{}")
            indexes = options.get("indexes") or []
            for entry in indexes:
                if not isinstance(entry, Mapping):
                    continue
                col = str(entry.get("collection") or "").strip()
                cfg = entry.get("config") if isinstance(entry.get("config"), Mapping) else {}
                if col:
                    gateway.delete(cfg, col)
                    with engine.begin() as db:
                        db.execute(
                            text(
                                """
                                UPDATE newplatform.kb_index_generation
                                SET generation_status = 'CLEANED', row_version = row_version + 1, updated_at = now()
                                WHERE collection_name = :col AND status_cd = 'VALID'
                                """
                            ),
                            {"col": col},
                        )
            with engine.begin() as db:
                db.execute(
                    text(
                        """
                        UPDATE newplatform.kb_job
                        SET job_status = 'SUCCEEDED', stage = 'DONE',
                            error_code = NULL, error_message = NULL,
                            row_version = row_version + 1, updated_stage_at = now(), updated_at = now()
                        WHERE id = :id
                        """
                    ),
                    {"id": job_id},
                )
            return "SUCCEEDED"

        if operation != "INDEX":
            raise SessionError(422, "VALIDATION_FAILED", f"不支持的知识任务类型: {operation}")

        doc_id = str(job["document_id"] or "")
        resource_id = str(job["knowledge_resource_id"] or "")
        owner_id = str(job["owner_principal_id"] or "")
        options = json.loads(job["operation_options_json"] or "{}")
        scheduled_investment = bool(options.get("scheduledInvestmentIndex"))
        pending_collection = ""
        vec_snap: dict[str, str] = {}
        stage = "PREPARE"
        parse_ms = embed_ms = vector_ms = commit_ms = 0

        try:
            actor = self._current_actor(owner_id)
            with engine.connect() as db:
                doc = current_document(db, doc_id)
                if doc is None or str(doc["latest_job_id"] or "") != job_id:
                    with engine.begin() as wdb:
                        wdb.execute(
                            text(
                                """
                                UPDATE newplatform.kb_job
                                SET job_status = 'INTERRUPTED', stage = 'INTERRUPTED', updated_at = now()
                                WHERE id = :id
                                """
                            ),
                            {"id": job_id},
                        )
                    return "INTERRUPTED"

                res_row = directory_row(db, resource_id)
                require(db, res_row, actor, resource_id, "EDIT")
                if res_row["resource_type"] != "KNOWLEDGE":
                    raise SessionError(400, "VALIDATION_FAILED", "资源类型不是KNOWLEDGE")
                rev_id = res_row["draft_id"] if res_row.get("draft_id") else res_row["published_revision_id"]
                kb_snapshot = snapshots(db, [rev_id])[rev_id]
                raw_kb_cfg = dict(kb_snapshot.get("config") or {})
                validate_knowledge_policy_access(
                    db,
                    actor,
                    raw_kb_cfg,
                    project_authorizer=self.project_authorizer,
                    scheduled_investment=scheduled_investment,
                )
                resolved_cfg = self.vector_settings.resolve(raw_kb_cfg)
                vec_snap = vector_snapshot(resolved_cfg)
                chunk_settings = parse_chunk_settings(resolved_cfg)
                embed_id, embed_ver, embed_model_cfg = resolve_embedding_model_config(db, kb_snapshot)

                file_row = load_file_record(db, doc["file_id"])
                if not file_row:
                    raise SessionError(404, "NOT_FOUND", "关联文件不存在或已删除")
                raw_bytes = (
                    None
                    if file_row["storage_backend"] == "s3"
                    else read_file_bytes(db, file_row, file_storage=self.file_storage)
                )
                source_version = int(doc["source_version"] or 1)
                file_id = str(file_row["id"])
                att_row = db.execute(
                    text(
                        """
                        SELECT source_kind AS kind, stage_name AS "stageName", node_name AS "nodeName",
                               file_name AS "fileName"
                        FROM newplatform.kb_attachment_source_version
                        WHERE knowledge_resource_id = :rid AND document_id = :did AND source_version = :ver
                        ORDER BY created_at DESC LIMIT 1
                        """
                    ),
                    {"rid": resource_id, "did": doc_id, "ver": source_version},
                ).mappings().first()
                attachment_meta = dict(att_row) if att_row else {}
                vision_id = str(resolved_cfg.get("visionModelId") or "").strip()
                vision_ver = ""
                vision_cfg: dict[str, Any] | None = None
                vision_api_key = ""
                if attachment_meta.get("kind") == "MIMS" and vision_id:
                    v_row = directory_row(db, vision_id)
                    if v_row and v_row.get("published_revision_id"):
                        pinned = kb_snapshot.get("bindingVersions") or {}
                        pinned_ver = pinned.get(vision_id)
                        v_pub_ver = int(v_row.get("published_version") or 0)
                        target_ver = int(pinned_ver) if pinned_ver is not None else v_pub_ver
                        v_rev = f"{vision_id}:{target_ver}" if target_ver > 0 else v_row["published_revision_id"]
                        v_snap = snapshots(db, [v_rev]).get(v_rev) or snapshots(db, [v_row["published_revision_id"]]).get(
                            v_row["published_revision_id"]
                        )
                        if v_snap:
                            vision_ver = str(target_ver or v_pub_ver)
                            vision_cfg = dict(v_snap.get("config") or {})
                            v_cred = str(vision_cfg.get("credentialRef") or "").strip()
                            if v_cred:
                                vision_api_key = resolve_secret_reference(
                                    db, v_cred, encryption_key=self.encryption_key
                                )

            if raw_bytes is None:
                raw_bytes = read_file_bytes(None, file_row, file_storage=self.file_storage)

            file_name = str(
                attachment_meta.get("fileName")
                or doc.get("name")
                or file_row.get("display_name")
                or file_row.get("name")
                or "document.txt"
            )
            mime_type = str(file_row.get("mime_type") or "")
            gen_id = generation_uuid(doc_id, job_id)
            emb_rev_id = f"{embed_id}:{embed_ver}" if embed_id and embed_ver else None
            parser_opts_json = json.dumps({"ocrModelId": str(resolved_cfg.get("ocrModelId") or "")}, ensure_ascii=False)

            # 先写入 BUILDING 代次元数据，确保解析或向量化失败仍有据可查
            with engine.begin() as db:
                db.execute(
                    text(
                        """
                        INSERT INTO newplatform.kb_index_generation
                            (id, document_id, source_version, job_id, original_generation_id,
                             generation_status, vector_type, vector_endpoint, vector_credential_ref,
                             embedding_model_id, embedding_revision_id, embedding_model_version,
                             chunk_size, chunk_overlap, chunk_strategy, parent_chunk_size,
                             parser_options_json, chunk_count, created_at, updated_at)
                        VALUES
                            (:id, :doc, :ver, :job, :job,
                             'BUILDING', :vtype, :vurl, :vref,
                             :emb_id, :emb_rev, :emb_ver,
                             :csize, :coverlap, :cstrat, :cpsize,
                             :popts, 0, now(), now())
                        ON CONFLICT (id) DO UPDATE SET
                             generation_status = 'BUILDING',
                             vector_type = EXCLUDED.vector_type,
                             vector_endpoint = EXCLUDED.vector_endpoint,
                             vector_credential_ref = EXCLUDED.vector_credential_ref,
                             embedding_model_id = EXCLUDED.embedding_model_id,
                             embedding_revision_id = EXCLUDED.embedding_revision_id,
                             embedding_model_version = EXCLUDED.embedding_model_version,
                             chunk_size = EXCLUDED.chunk_size,
                             chunk_overlap = EXCLUDED.chunk_overlap,
                             chunk_strategy = EXCLUDED.chunk_strategy,
                             parent_chunk_size = EXCLUDED.parent_chunk_size,
                             parser_options_json = EXCLUDED.parser_options_json,
                             row_version = newplatform.kb_index_generation.row_version + 1,
                             updated_at = now()
                        """
                    ),
                    {
                        "id": gen_id,
                        "doc": doc_id,
                        "ver": source_version,
                        "job": job_id,
                        "vtype": vec_snap["vectorType"],
                        "vurl": vec_snap["qdrantUrl"],
                        "vref": vec_snap["qdrantCredentialRef"],
                        "emb_id": embed_id,
                        "emb_rev": emb_rev_id,
                        "emb_ver": embed_ver,
                        "csize": chunk_settings.size,
                        "coverlap": chunk_settings.overlap,
                        "cstrat": chunk_settings.strategy,
                        "cpsize": chunk_settings.parent_size if chunk_settings.strategy == "PARENT_CHILD" else None,
                        "popts": parser_opts_json,
                    },
                )
                db.execute(
                    text("UPDATE newplatform.kb_job SET generation_id = :gen, stage = 'PARSE' WHERE id = :job"),
                    {"gen": gen_id, "job": job_id},
                )

            # 文档解析：MIMS 走专用金属图纸视觉解析；普通附件走纯文本或 Docling 标准异步接口
            stage = "PARSE"
            stage_started = monotonic()
            previous_parser = options.get("parser") if isinstance(options.get("parser"), Mapping) else None
            is_metal = attachment_meta.get("kind") == "MIMS"
            if is_metal:
                def _recheck_metal_permission() -> None:
                    cur_actor = self._current_actor(owner_id)
                    with engine.connect() as cdb:
                        require(cdb, directory_row(cdb, resource_id), cur_actor, resource_id, "USE")

                parsed_metal = self.metal_parser.parse(
                    raw_bytes,
                    file_name,
                    source=DrawingSource(
                        resource_id=resource_id,
                        document_id=doc_id,
                        file_id=file_id,
                        source_version=source_version,
                        source_hash=str(file_row["sha256"]),
                    ),
                    reports=MetalPageReportStore(engine),
                    vision_model_id=vision_id,
                    model_version=vision_ver,
                    model_config=vision_cfg,
                    api_key=vision_api_key,
                    authorize=_recheck_metal_permission,
                )
                if parsed_metal.status == MetalStatus.SKIPPED_DWG:
                    raise SessionError(422, "METAL_DWG_SKIPPED", "DWG应在采集清单阶段跳过，不进入索引任务")
                if parsed_metal.status == MetalStatus.ZERO_FACTS:
                    self._finish_zero_facts(engine, resource_id, doc_id, job_id, source_version, owner_id, file_id)
                    return "SUCCEEDED"
                segments = list(parsed_metal.segments)
            elif is_text_document(file_name, mime_type):
                segments = parse_knowledge_document(
                    raw_bytes,
                    file_name,
                    mime_type,
                    headings=(chunk_settings.strategy == "HEADING"),
                    settings=self.docling_settings,
                )
            elif self.docling_settings.base_url:
                def _on_parser_state(pstate: Mapping[str, Any]) -> None:
                    phase = str(pstate.get("state") or "")
                    stage_name = {
                        "SUBMITTING": "DOCLING_SUBMIT",
                        "success": "DOCLING_RESULT",
                        "RESULT_READ": "PARSE_DONE",
                    }.get(phase, "DOCLING_POLL")
                    self._update_job_stage(job_id, stage_name, extra_options={"parser": dict(pstate)})

                def _recheck_docling_permission() -> None:
                    cur_actor = self._current_actor(owner_id)
                    with engine.connect() as cdb:
                        require(cdb, directory_row(cdb, resource_id), cur_actor, resource_id, "USE")

                segments = parse_knowledge_document(
                    raw_bytes,
                    file_name,
                    mime_type,
                    headings=(chunk_settings.strategy == "HEADING"),
                    previous=previous_parser,
                    settings=self.docling_settings,
                    authorize=_recheck_docling_permission,
                    progress=_on_parser_state,
                    http_client=self._http_client,
                )
            else:
                raise SessionError(503, "DOCLING_NOT_CONFIGURED", "复杂文档解析需要配置 Docling 服务地址")

            persisted_chunks = build_persisted_chunks(
                resource_id=resource_id,
                document_id=doc_id,
                file_id=file_id,
                source_version=source_version,
                generation_id=job_id,
                segments=segments,
                settings=chunk_settings,
                attachment=attachment_meta,
            )
            if not persisted_chunks:
                raise SessionError(422, "NO_DATA", "文档没有可入库正文")
            parse_ms = round((monotonic() - stage_started) * 1000)

            if not vec_snap.get("qdrantUrl"):
                raise SessionError(
                    503,
                    "DEPENDENCY_NOT_CONFIGURED",
                    "Embedding模型或向量服务地址未配置",
                )

            self._update_job_stage(job_id, "EMBEDDING")
            collection = collection_name_of(doc_id, job_id)

            embedder = create_langchain_embeddings(
                embed_model_cfg,
                engine=engine,
                encryption_key=self.encryption_key,
                allowed_origins=self.model_allowed_origins,
                http_client=self._http_client,
            )
            try:
                vec_chunks = vectorizable_chunks(persisted_chunks)
                collection_created = False
                vector_dim: int | None = None
                for offset in range(0, len(vec_chunks), 32):
                    batch = vec_chunks[offset : offset + 32]
                    stage = "EMBEDDING"
                    stage_started = monotonic()
                    vectors = embedder.embed_documents([str(c["text"]) for c in batch])
                    embed_ms += round((monotonic() - stage_started) * 1000)
                    if len(vectors) != len(batch) or not vectors[0]:
                        raise SessionError(502, "DOWNSTREAM_INVALID_RESPONSE", "Embedding 返回数量或维度不正确")
                    stage = "VECTOR"
                    stage_started = monotonic()
                    if not collection_created:
                        vector_dim = len(vectors[0])
                        pending_collection = collection
                        with engine.begin() as db:
                            db.execute(
                                text(
                                    """
                                    UPDATE newplatform.kb_job
                                    SET cleanup_collection = :col, vector_type = :vtype,
                                        vector_endpoint = :vurl, vector_credential_ref = :vref,
                                        row_version = row_version + 1, updated_at = now()
                                    WHERE id = :id
                                    """
                                ),
                                {
                                    "id": job_id,
                                    "col": collection,
                                    "vtype": vec_snap["vectorType"],
                                    "vurl": vec_snap["qdrantUrl"],
                                    "vref": vec_snap["qdrantCredentialRef"],
                                },
                            )
                        gateway.create(vec_snap, collection, vector_dim)
                        collection_created = True
                    points = [
                        {
                            "id": str(c["id"]),
                            "vector": vec,
                            "payload": {
                                "resourceId": resource_id,
                                "documentId": doc_id,
                                "sourceVersion": int(c["sourceVersion"]),
                                "generation": job_id,
                                "fileId": file_id,
                            },
                        }
                        for c, vec in zip(batch, vectors)
                    ]
                    self._update_job_stage(job_id, "VECTOR")
                    gateway.upsert(vec_snap, collection, points)
                    vector_ms += round((monotonic() - stage_started) * 1000)
            finally:
                embedder.close()

            # 向量全部成功后，再次校验主体权限并在文档短锁内原子切换新代索引
            stage = "COMMIT"
            stage_started = monotonic()
            actor = self._current_actor(owner_id)
            with engine.begin() as db:
                res_row = directory_row(db, resource_id)
                require(db, res_row, actor, resource_id, "EDIT")
                lock(db, "knowledge-document:" + doc_id)
                cur_doc = current_document(db, doc_id)
                if cur_doc is None or str(cur_doc["latest_job_id"] or "") != job_id:
                    raise SessionError(409, "CONFLICT", "文档版本已变化，不能切换过时索引")

                # 收集待清理的旧集合引用（之前保留在 active_generation_id 或 previous_collection 中的旧代）
                old_indexes: list[dict[str, Any]] = []
                seen_cols: set[str] = set()
                old_gen_id = cur_doc.get("active_generation_id")
                if old_gen_id and old_gen_id != gen_id:
                    old_gen = db.execute(
                        text(
                            """
                            SELECT collection_name, vector_type, vector_endpoint, vector_credential_ref
                            FROM newplatform.kb_index_generation WHERE id = :gid
                            """
                        ),
                        {"gid": old_gen_id},
                    ).mappings().first()
                    if old_gen and old_gen.get("collection_name"):
                        col_name = str(old_gen["collection_name"])
                        if col_name != collection and col_name not in seen_cols:
                            seen_cols.add(col_name)
                            old_indexes.append(
                                {
                                    "collection": col_name,
                                    "config": {
                                        "vectorType": str(old_gen.get("vector_type") or "QDRANT"),
                                        "qdrantUrl": str(old_gen.get("vector_endpoint") or ""),
                                        "qdrantCredentialRef": str(old_gen.get("vector_credential_ref") or ""),
                                    },
                                }
                            )
                    db.execute(
                        text(
                            """
                            UPDATE newplatform.kb_index_generation
                            SET generation_status = 'RETIRED', row_version = row_version + 1, updated_at = now()
                            WHERE id = :gid AND generation_status = 'ACTIVE'
                            """
                        ),
                        {"gid": old_gen_id},
                    )
                if cur_doc.get("previous_collection"):
                    pcol = str(cur_doc["previous_collection"])
                    if pcol != collection and pcol not in seen_cols:
                        seen_cols.add(pcol)
                        old_indexes.append(
                            {
                                "collection": pcol,
                                "config": {
                                    "vectorType": str(cur_doc.get("previous_vector_type") or "QDRANT"),
                                    "qdrantUrl": str(cur_doc.get("previous_vector_endpoint") or ""),
                                    "qdrantCredentialRef": str(cur_doc.get("previous_vector_credential_ref") or ""),
                                },
                            }
                        )

                # 写入新切片记录
                for c in persisted_chunks:
                    db.execute(
                        text(
                            """
                            INSERT INTO newplatform.kb_chunk
                                (id, knowledge_resource_id, owner_principal_id, document_id, document_version,
                                 generation_id, file_id, ordinal, page_number, source_location, content,
                                 chunk_role, parent_chunk_id, created_at, updated_at)
                            VALUES
                                (:id, :rid, :owner, :doc, :ver,
                                 :gen, :file, :ord, :page, :loc, :txt,
                                 :role, :pid, now(), now())
                            ON CONFLICT (id) DO UPDATE SET
                                content = EXCLUDED.content,
                                source_location = EXCLUDED.source_location,
                                chunk_role = EXCLUDED.chunk_role,
                                parent_chunk_id = EXCLUDED.parent_chunk_id,
                                row_version = newplatform.kb_chunk.row_version + 1,
                                updated_at = now()
                            """
                        ),
                        {
                            "id": c["id"],
                            "rid": resource_id,
                            "owner": cur_doc["owner_principal_id"],
                            "doc": doc_id,
                            "ver": source_version,
                            "gen": gen_id,
                            "file": file_id,
                            "ord": c["ordinal"],
                            "page": c["page"],
                            "loc": c["location"],
                            "txt": c["text"],
                            "role": c["chunkRole"],
                            "pid": c["parentChunkId"],
                        },
                    )

                # 激活新代并清空 previous_* 快照
                db.execute(
                    text(
                        """
                        UPDATE newplatform.kb_index_generation
                        SET collection_name = :col, generation_status = 'ACTIVE',
                            vector_dimension = :dim, chunk_count = :cnt,
                            activated_at = COALESCE(activated_at, now()),
                            row_version = row_version + 1, updated_at = now()
                        WHERE id = :gen
                        """
                    ),
                    {"gen": gen_id, "col": collection, "dim": vector_dim, "cnt": len(persisted_chunks)},
                )
                db.execute(
                    text(
                        """
                        UPDATE newplatform.kb_document
                        SET document_status = 'INDEXED',
                            active_generation_id = :gen,
                            current_index_active = TRUE,
                            document_index_settings_present = TRUE,
                            document_embedding_model_id = :emb_id,
                            document_chunk_count = :cnt,
                            error_code = NULL,
                            error_message = NULL,
                            previous_index_fields = NULL,
                            previous_collection = NULL,
                            previous_active_generation = NULL,
                            row_version = row_version + 1,
                            updated_at = now()
                        WHERE id = :doc AND latest_job_id = :job
                        """
                    ),
                    {
                        "doc": doc_id,
                        "job": job_id,
                        "gen": gen_id,
                        "emb_id": embed_id,
                        "cnt": len(persisted_chunks),
                    },
                )
                db.execute(
                    text(
                        """
                        UPDATE newplatform.kb_document_version
                        SET source_status = 'INDEXED',
                            source_collection = :col,
                            source_embedding_model_id = :emb_id,
                            source_generation_id = :orig_gen,
                            source_chunk_count = :cnt,
                            source_index_settings_present = TRUE,
                            source_error_code = NULL,
                            source_error_message = NULL,
                            row_version = row_version + 1,
                            updated_at = now()
                        WHERE document_id = :doc AND source_version = :ver
                        """
                    ),
                    {
                        "doc": doc_id,
                        "ver": source_version,
                        "col": collection,
                        "emb_id": embed_id,
                        "orig_gen": job_id,
                        "cnt": len(persisted_chunks),
                    },
                )
                db.execute(
                    text(
                        """
                        UPDATE newplatform.kb_job
                        SET job_status = 'SUCCEEDED', stage = 'DONE',
                            cleanup_collection = NULL, error_code = NULL, error_message = NULL,
                            row_version = row_version + 1, updated_stage_at = now(), updated_at = now()
                        WHERE id = :job
                        """
                    ),
                    {"job": job_id},
                )
                if old_indexes:
                    enqueue_job(
                        db,
                        {
                            "job": str(uuid4()),
                            "resource": resource_id,
                            "id": doc_id,
                            "file": file_id,
                            "owner": owner_id,
                            "created": _now_iso(),
                        },
                        "DELETE_INDEX",
                        {"indexes": old_indexes},
                    )
            commit_ms = round((monotonic() - stage_started) * 1000)
            if self.stage_observer is not None:
                self.stage_observer(
                    job_id,
                    {
                        "parseMs": parse_ms,
                        "embedMs": embed_ms,
                        "vectorWriteMs": vector_ms,
                        "dbCommitMs": commit_ms,
                        "elapsedMs": round((monotonic() - started) * 1000),
                    },
                )
            logging.getLogger(__name__).info(
                "knowledge_index jobId=%s outcome=SUCCEEDED parseMs=%d embedMs=%d vectorMs=%d commitMs=%d elapsedMs=%d",
                job_id, parse_ms, embed_ms, vector_ms, commit_ms, (monotonic() - started) * 1000,
            )
            return "SUCCEEDED"

        except Exception as exc:
            logging.getLogger(__name__).warning(
                "knowledge_index jobId=%s outcome=FAILED stage=%s errorCode=%s elapsedMs=%d",
                job_id, stage, exc.code if isinstance(exc, SessionError) else type(exc).__name__,
                (monotonic() - started) * 1000,
            )
            if pending_collection:
                with engine.begin() as db:
                    self._schedule_pending_cleanup_in_tx(
                        db,
                        failed_job_id=job_id,
                        resource_id=resource_id,
                        doc_id=doc_id,
                        owner_id=owner_id or "system:platform",
                        collection=pending_collection,
                        idx_cfg=vec_snap,
                    )
            if isinstance(exc, SessionError):
                raise
            raise SessionError(500, "DOCUMENT_PROCESSING_FAILED", type(exc).__name__) from exc

    def _finish_zero_facts(
        self,
        engine,
        resource_id: str,
        doc_id: str,
        job_id: str,
        source_version: int,
        owner_id: str,
        file_id: str,
    ) -> None:
        """对齐 Java KnowledgeService.finishZeroFacts：零事实收敛为 NO_FACTS 终态并清理旧切片与旧向量。"""
        actor = self._current_actor(owner_id)
        with engine.begin() as db:
            require(db, directory_row(db, resource_id), actor, resource_id, "USE")
            lock(db, "knowledge-document:" + doc_id)
            cur_doc = current_document(db, doc_id)
            if cur_doc is None or str(cur_doc["latest_job_id"] or "") != job_id:
                raise SessionError(409, "CONFLICT", "文档版本已变化，不能保存过时识读结果")

            old_indexes: list[dict[str, Any]] = []
            seen_cols: set[str] = set()
            old_gen_id = cur_doc.get("active_generation_id")
            if old_gen_id:
                old_gen = db.execute(
                    text(
                        """
                        SELECT collection_name, vector_type, vector_endpoint, vector_credential_ref
                        FROM newplatform.kb_index_generation WHERE id = :gid
                        """
                    ),
                    {"gid": old_gen_id},
                ).mappings().first()
                if old_gen and old_gen.get("collection_name"):
                    col = str(old_gen["collection_name"])
                    if col not in seen_cols:
                        seen_cols.add(col)
                        old_indexes.append(
                            {
                                "collection": col,
                                "config": {
                                    "vectorType": str(old_gen.get("vector_type") or "QDRANT"),
                                    "qdrantUrl": str(old_gen.get("vector_endpoint") or ""),
                                    "qdrantCredentialRef": str(old_gen.get("vector_credential_ref") or ""),
                                },
                            }
                        )
            if cur_doc.get("previous_collection"):
                pcol = str(cur_doc["previous_collection"])
                if pcol not in seen_cols:
                    seen_cols.add(pcol)
                    old_indexes.append(
                        {
                            "collection": pcol,
                            "config": {
                                "vectorType": str(cur_doc.get("previous_vector_type") or "QDRANT"),
                                "qdrantUrl": str(cur_doc.get("previous_vector_endpoint") or ""),
                                "qdrantCredentialRef": str(cur_doc.get("previous_vector_credential_ref") or ""),
                            },
                        }
                    )

            db.execute(
                text(
                    """
                    UPDATE newplatform.kb_index_generation
                    SET generation_status = 'RETIRED', row_version = row_version + 1, updated_at = now()
                    WHERE document_id = :doc AND generation_status IN ('ACTIVE', 'BUILDING') AND status_cd = 'VALID'
                    """
                ),
                {"doc": doc_id},
            )
            db.execute(
                text(
                    """
                    UPDATE newplatform.kb_chunk
                    SET status_cd = 'DELETED', row_version = row_version + 1, updated_at = now()
                    WHERE document_id = :doc AND status_cd = 'VALID'
                    """
                ),
                {"doc": doc_id},
            )
            db.execute(
                text(
                    """
                    UPDATE newplatform.kb_document
                    SET document_status = 'NO_FACTS',
                        active_generation_id = NULL,
                        current_index_active = FALSE,
                        document_index_settings_present = FALSE,
                        document_embedding_model_id = NULL,
                        document_chunk_count = 0,
                        error_code = NULL,
                        error_message = NULL,
                        previous_index_fields = NULL,
                        previous_collection = NULL,
                        previous_active_generation = NULL,
                        row_version = row_version + 1,
                        updated_at = now()
                    WHERE id = :doc AND latest_job_id = :job
                    """
                ),
                {"doc": doc_id, "job": job_id},
            )
            db.execute(
                text(
                    """
                    UPDATE newplatform.kb_document_version
                    SET source_status = 'NO_FACTS',
                        source_collection = '',
                        source_embedding_model_id = NULL,
                        source_generation_id = NULL,
                        source_chunk_count = 0,
                        source_index_settings_present = FALSE,
                        source_error_code = NULL,
                        source_error_message = NULL,
                        row_version = row_version + 1,
                        updated_at = now()
                    WHERE document_id = :doc AND source_version = :ver
                    """
                ),
                {"doc": doc_id, "ver": source_version},
            )
            db.execute(
                text(
                    """
                    UPDATE newplatform.kb_job
                    SET job_status = 'SUCCEEDED', stage = 'NO_FACTS',
                        cleanup_collection = NULL, error_code = NULL, error_message = NULL,
                        row_version = row_version + 1, updated_stage_at = now(), updated_at = now()
                    WHERE id = :job
                    """
                ),
                {"job": job_id},
            )
            if old_indexes:
                enqueue_job(
                    db,
                    {
                        "job": str(uuid4()),
                        "resource": resource_id,
                        "id": doc_id,
                        "file": file_id,
                        "owner": owner_id,
                        "created": _now_iso(),
                    },
                    "DELETE_INDEX",
                    {"indexes": old_indexes},
                )

    def search(
        self,
        engine,
        actor: Mapping[str, Any],
        resource_id: str,
        query_or_body: str | Mapping[str, Any],
        limit: int = 8,
        *,
        project_scope: ProjectAuthorization | set[str] | None = None,
        scope: Any = None,
    ) -> dict[str, Any]:
        """执行知识空间检索，兼容直接 HTTP 管理检索与 Agent/Workflow 运行快照检索。"""
        if scope is not None:
            scoped_kb = getattr(scope, "project_knowledge_resource_id", "") or ""
            if scoped_kb and resource_id != scoped_kb:
                raise SessionError(403, "PROJECT_KNOWLEDGE_SCOPE_DENIED", "当前Run只能检索已选择项目的知识库")
            if project_scope is None and getattr(scope, "allowed_projects", None) is not None:
                project_scope = set(scope.allowed_projects)

        if isinstance(query_or_body, Mapping):
            query = str(query_or_body.get("query") or "")
            raw_limit = query_or_body.get("topK", limit)
            top_k = 8 if raw_limit is None else int(raw_limit)
        else:
            query = str(query_or_body or "")
            top_k = 8 if limit is None else int(limit)

        if not query.strip():
            raise SessionError(400, "VALIDATION_FAILED", "检索内容不能为空")
        top_k = max(1, min(top_k, 50))

        live_actor = self._verify_live_actor(actor)
        with engine.connect() as db:
            res_row = directory_row(db, resource_id)
            if scope is not None:
                from service.agent_runtime import require_scope_use
                require_scope_use(db, scope, resource_id)
                if res_row is None:
                    raise SessionError(404, "NOT_FOUND", "记录不存在或已删除")
            else:
                require(db, res_row, live_actor, resource_id, "USE")
            if res_row["resource_type"] != "KNOWLEDGE":
                raise SessionError(400, "VALIDATION_FAILED", "资源类型不是KNOWLEDGE")
            actions = current_actions(db, res_row, live_actor, resource_id)
            can_view_original = "VIEW" in actions
            if scope is not None and isinstance(scope.resources.get(resource_id), Mapping):
                kb_snap = dict(scope.resources[resource_id])
            else:
                if not res_row.get("published_revision_id") and "EDIT" not in actions:
                    raise SessionError(409, "RESOURCE_NOT_PUBLISHED", "知识库尚未发布")
                rev_id = res_row.get("published_revision_id") or res_row["draft_id"]
                if "EDIT" in actions and res_row.get("draft_id") and not res_row.get("published_revision_id"):
                    rev_id = res_row["draft_id"]
                kb_snap = snapshots(db, [rev_id])[rev_id]
            raw_kb_cfg = dict(kb_snap.get("config") or {})
            validate_knowledge_policy_access(
                db,
                live_actor,
                raw_kb_cfg,
                project_authorizer=self.project_authorizer,
                project_scope=project_scope,
                check_policy_resource=False,
            )
            resolved_cfg = self.vector_settings.resolve(raw_kb_cfg)
            fallback = bool(resolved_cfg.get("keywordFallback", True))
            embed_id = str(resolved_cfg.get("embeddingModelId") or "").strip()
            expected_embed_ver: int | None = None
            embed_model_cfg: dict[str, Any] | None = None
            if embed_id:
                _, expected_embed_ver, embed_model_cfg = resolve_embedding_model_config(db, kb_snap)

            doc_rows = db.execute(
                text(
                    """
                    SELECT d.*,
                           g.id AS g_id, g.original_generation_id, g.source_version AS g_source_version,
                           g.collection_name, g.embedding_model_id AS g_embedding_model_id,
                           g.embedding_model_version AS g_embedding_model_version,
                           g.vector_type AS g_vector_type, g.vector_endpoint AS g_vector_endpoint,
                           g.vector_credential_ref AS g_vector_credential_ref
                    FROM newplatform.kb_document d
                    LEFT JOIN newplatform.kb_index_generation g
                      ON g.id = d.active_generation_id AND g.status_cd = 'VALID'
                    WHERE d.knowledge_resource_id = :rid AND d.status_cd = 'VALID'
                    ORDER BY d.created_at, d.id
                    """
                ),
                {"rid": resource_id},
            ).mappings().all()

        query_vector: list[float] | None = None
        if embed_id and resolved_cfg.get("qdrantUrl") and embed_model_cfg is not None:
            embedder = create_langchain_embeddings(
                embed_model_cfg,
                engine=engine,
                encryption_key=self.encryption_key,
                allowed_origins=self.model_allowed_origins,
                http_client=self._http_client,
            )
            try:
                query_vector = embedder.embed_query(query)
            finally:
                embedder.close()
        elif not fallback:
            raise SessionError(503, "DEPENDENCY_NOT_CONFIGURED", "Embedding 模型或向量服务地址未配置")

        gateway = self._gateway()
        all_items: list[dict[str, Any]] = []
        warnings: list[dict[str, Any]] = []
        vector_searched = False
        keyword_searched = False

        for drow in doc_rows:
            doc_id = str(drow["id"])
            doc_status = str(drow.get("document_status") or "")
            if doc_status == "NO_FACTS":
                continue

            # 解析当前有效索引（current_index_active 为真取当前代；否则回退取 previousIndex / 旧 ACTIVE 代次）
            active_col = ""
            active_orig_gen = ""
            active_ver = int(drow.get("source_version") or 1)
            active_emb_id = ""
            active_emb_ver: int | None = None
            active_vec_cfg: dict[str, Any] = {}

            if drow.get("current_index_active") and drow.get("collection_name"):
                active_col = str(drow["collection_name"])
                active_orig_gen = str(drow.get("original_generation_id") or drow.get("latest_job_id") or "")
                active_ver = int(drow.get("g_source_version") or active_ver)
                active_emb_id = str(drow.get("g_embedding_model_id") or "")
                active_emb_ver = (
                    int(drow["g_embedding_model_version"])
                    if drow.get("g_embedding_model_version") is not None
                    else None
                )
                active_vec_cfg = {
                    "vectorType": str(drow.get("g_vector_type") or "QDRANT"),
                    "qdrantUrl": str(drow.get("g_vector_endpoint") or ""),
                    "qdrantCredentialRef": str(drow.get("g_vector_credential_ref") or ""),
                }
            else:
                prev = _reconstruct_previous_index(drow)
                if prev and str(prev.get("collection") or "").strip():
                    active_col = str(prev["collection"])
                    active_orig_gen = str(prev.get("activeGeneration") or prev.get("jobId") or "")
                    active_ver = int(prev.get("sourceVersion") or active_ver)
                    active_emb_id = str(prev.get("embeddingModelId") or "")
                    active_emb_ver = (
                        int(prev["embeddingModelVersion"])
                        if prev.get("embeddingModelVersion") is not None
                        else None
                    )
                    active_vec_cfg = dict(prev.get("indexConfig") or {})

            gen_uuid = generation_uuid(doc_id, active_orig_gen) if active_orig_gen else ""
            indexed = bool(active_col and query_vector is not None)
            if indexed:
                if embed_id != active_emb_id:
                    raise SessionError(409, "INDEX_REBUILD_REQUIRED", "Embedding 模型变更后请先重建知识索引")
                if expected_embed_ver is not None and active_emb_ver != expected_embed_ver:
                    raise SessionError(409, "INDEX_REBUILD_REQUIRED", "Embedding 模型发布版本已变化，请重建知识索引")
                if not same_vector_store(resolved_cfg, active_vec_cfg):
                    raise SessionError(409, "INDEX_REBUILD_REQUIRED", "向量库类型或服务地址已变化，请重建知识索引")

            with engine.connect() as db:
                # 若全局附件所有来源均已下线退役则跳过该文档
                retired_global = db.execute(
                    text(
                        """
                        SELECT EXISTS (
                            SELECT 1 FROM newplatform.kb_attachment_source_version sv
                            WHERE sv.knowledge_resource_id = :rid AND sv.document_id = :did AND sv.source_version = :ver
                              AND sv.source_kind = 'GLOBAL'
                        ) AND NOT EXISTS (
                            SELECT 1 FROM newplatform.kb_attachment_source_version sv
                            JOIN newplatform.kb_attachment_source s ON s.id = sv.source_id AND s.current_revision = sv.revision
                            WHERE sv.knowledge_resource_id = :rid AND sv.document_id = :did AND sv.source_version = :ver
                              AND s.active = TRUE
                        )
                        """
                    ),
                    {"rid": resource_id, "did": doc_id, "ver": active_ver},
                ).scalar()
                if retired_global:
                    continue

                att_sources = [
                    dict(r)
                    for r in db.execute(
                        text(
                            """
                            SELECT sv.source_kind AS kind, sv.project_id AS "projectId", sv.project_name AS "projectName",
                                   sv.stage_code AS "stageCode", sv.stage_name AS "stageName", sv.node_name AS "nodeName",
                                   sv.external_id AS "externalId", sv.source_path AS "sourcePath",
                                   sv.category, sv.file_name AS "fileName", sv.source_updated_at AS "updatedAt"
                            FROM newplatform.kb_attachment_source_version sv
                            JOIN newplatform.kb_attachment_source s
                              ON s.id = sv.source_id AND s.current_revision = sv.revision AND s.active = TRUE
                            WHERE sv.knowledge_resource_id = :rid AND sv.document_id = :did AND sv.source_version = :ver
                            ORDER BY sv.created_at
                            """
                        ),
                        {"rid": resource_id, "did": doc_id, "ver": active_ver},
                    ).mappings()
                ]

                chunk_rows = (
                    db.execute(
                        text(
                            """
                            SELECT id, knowledge_resource_id, document_id, file_id, document_version,
                                   ordinal, page_number, source_location, content, chunk_role, parent_chunk_id
                            FROM newplatform.kb_chunk
                            WHERE knowledge_resource_id = :rid AND document_id = :did
                              AND generation_id = :gen AND document_version = :ver AND status_cd = 'VALID'
                            ORDER BY ordinal, id
                            """
                        ),
                        {"rid": resource_id, "did": doc_id, "gen": gen_uuid, "ver": active_ver},
                    ).mappings().all()
                    if gen_uuid
                    else []
                )

            local_chunks: dict[str, dict[str, Any]] = {}
            for crow in chunk_rows:
                entry: dict[str, Any] = {
                    "id": str(crow["id"]),
                    "resourceId": str(crow["knowledge_resource_id"]),
                    "documentId": str(crow["document_id"]),
                    "fileId": str(crow["file_id"]),
                    "sourceVersion": int(crow["document_version"] or 1),
                    "generation": active_orig_gen,
                    "ordinal": int(crow["ordinal"] or 0),
                    "index": int(crow["ordinal"] or 0),
                    "page": crow["page_number"],
                    "location": str(crow["source_location"] or ""),
                    "text": str(crow["content"] or ""),
                }
                if crow.get("chunk_role"):
                    entry["chunkRole"] = str(crow["chunk_role"])
                if crow.get("parent_chunk_id"):
                    entry["parentChunkId"] = str(crow["parent_chunk_id"])
                local_chunks[entry["id"]] = entry

            citations = self._format_citations(att_sources, can_view_original)
            if indexed and query_vector is not None:
                vector_searched = True
                candidates = candidate_fetch_limit(local_chunks, top_k)
                raw_hits = gateway.search(active_vec_cfg, active_col, query_vector, doc_id, active_ver, candidates)
                doc_hits = merge_and_rerank_hits(
                    raw_hits,
                    local_chunks,
                    top_k=top_k,
                    query=query,
                    retrieval_mode="VECTOR",
                    sources=citations,
                )
                for h in doc_hits:
                    if citations:
                        src_obj = dict(h.get("source") or {})
                        src_obj["sources"] = citations
                        src_obj.update(citations[0])
                        h["source"] = src_obj
                all_items.extend(doc_hits)
            elif fallback and local_chunks:
                keyword_searched = True
                doc_hits = keyword_recall_with_parent_child(
                    query,
                    local_chunks,
                    top_k=top_k,
                    sources=citations,
                )
                for h in doc_hits:
                    if citations:
                        src_obj = dict(h.get("source") or {})
                        src_obj["sources"] = citations
                        src_obj.update(citations[0])
                        h["source"] = src_obj
                all_items.extend(doc_hits)
                warnings.append(
                    {
                        "documentId": doc_id,
                        "code": "VECTOR_INDEX_NOT_READY",
                        "message": "当前为关键词检索，未宣称向量入库成功",
                        "status": doc_status,
                    }
                )

        # 跨文档按切片 ID 去重排序并二次复核权限（防止检索期间撤权）
        unique: dict[str, dict[str, Any]] = {}
        for item in all_items:
            cid = str(item["id"])
            prev_item = unique.get(cid)
            if prev_item is None or float(item["score"]) > float(prev_item["score"]):
                unique[cid] = item
        ordered = sorted(unique.values(), key=lambda x: (-float(x["score"]), str(x["id"])))[:top_k]

        live_actor = self._verify_live_actor(actor)
        with engine.connect() as db:
            require(db, directory_row(db, resource_id), live_actor, resource_id, "USE")

        mode = "MIXED" if (vector_searched and keyword_searched) else ("VECTOR" if vector_searched else "KEYWORD")
        return {"items": ordered, "warnings": warnings, "query": query, "mode": mode}

    @staticmethod
    def _format_citations(sources: Sequence[Mapping[str, Any]], view_original: bool) -> list[dict[str, Any]]:
        out: list[dict[str, Any]] = []
        fields = (
            "kind",
            "projectId",
            "projectName",
            "stageCode",
            "stageName",
            "nodeName",
            "externalId",
            "category",
            "fileName",
            "updatedAt",
        )
        for src in sources:
            c: dict[str, Any] = {f: src[f] for f in fields if src.get(f) is not None}
            if view_original and src.get("sourcePath") is not None:
                c["sourcePath"] = src["sourcePath"]
            out.append(c)
        return out
