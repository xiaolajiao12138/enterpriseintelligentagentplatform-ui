"""知识库策略目录、项目候选、活动统计、切片查看与重建服务（补齐 5 条历史接口）。

严格对齐 Java 源码：
- KnowledgeController.java（/api/knowledge-policies、/api/knowledge-policies/projects、
  /api/knowledge-spaces/{id}/statistics、/api/knowledge-spaces/{id}/documents/{documentId}/chunks、
  /api/knowledge-spaces/{id}/rebuild）
- KnowledgePolicy.java & KnowledgePolicyService.java & InvestmentProjectAuthorizationClient.java
- KnowledgeStatistics.java & KnowledgeService.java
"""

from __future__ import annotations

from dataclasses import dataclass
from datetime import datetime, timezone
import json
import os
from typing import Any, Callable, Mapping, Sequence
from uuid import uuid4

import httpx
from sqlalchemy import text

from repository.bootstrap import lock
from repository.knowledge_documents import current_document, enqueue_job
from repository.model_resources import directory_row, snapshots
from service.directory_management import audit
from service.docling_parser import check_docling_retry_state
from service.knowledge_jobs import job_view
from service.local_session import SessionError
from service.model_resources import current_actions, list_resources, require
from service.vector_credentials import KnowledgeVectorSettings, same_vector_store

POLICY_RESOURCE_KIND = "KNOWLEDGE_POLICY"
VALID_POLICIES = ("PLATFORM_ONLY", "INVESTMENT_PROJECT_V1")


def _now_iso() -> str:
    return datetime.now(timezone.utc).isoformat().replace("+00:00", "Z")


def _invalid(message: str) -> SessionError:
    return SessionError(400, "VALIDATION_FAILED", message)


def _validate_paging(page: int | None, page_size: int | None) -> tuple[int, int] | None:
    if page is None and page_size is None:
        return None
    p = 1 if page is None else page
    s = 20 if page_size is None else page_size
    if p < 1 or not 1 <= s <= 100 or (p - 1) * s > 2147483647:
        raise _invalid("页码须大于0，每页条数须在1到100之间")
    return p, s


def _table_columns(db, table_name: str) -> set[str]:
    """轻量探测目标表真实列名，兼容尚未执行 008/009/010 增量的既有 PostgreSQL 库。"""
    try:
        rows = db.execute(
            text(
                """
                SELECT column_name FROM information_schema.columns
                WHERE table_schema = 'newplatform' AND table_name = :table
                """
            ),
            {"table": table_name},
        ).scalars().all()
        return {str(col) for col in rows}
    except Exception:
        return set()


# =============================================================================
# 1 & 2. 知识库策略目录与投资项目候选（GET /api/knowledge-policies[ /projects]）
# =============================================================================


def list_knowledge_policies(engine, actor: Mapping[str, Any]) -> list[dict[str, Any]]:
    """仅返回当前主体具备 USE 且已发布的固定知识策略资源（TOOL / kind=KNOWLEDGE_POLICY）。"""
    resources = list_resources(
        engine,
        actor,
        {"type": "TOOL", "actions": "USE", "status": "PUBLISHED"},
    )
    return [
        item
        for item in resources
        if isinstance(item, Mapping)
        and str(item.get("toolKind") or (item.get("config") or {}).get("kind") or "").strip() == POLICY_RESOURCE_KIND
    ]


def require_knowledge_policy(
    db,
    actor: Mapping[str, Any],
    policy_resource_id: str,
    expected_policy: str,
) -> Mapping[str, Any]:
    """校验策略资源存在、已发布、当前用户具备 USE，且匹配指定固定策略代码。"""
    pid = (policy_resource_id or "").strip()
    if not pid:
        raise _invalid("policyResourceId 不能为空")
    row = directory_row(db, pid)
    require(db, row, actor, pid, "USE")
    if row["resource_type"] != "TOOL":
        raise _invalid("不是知识策略资源")
    if row.get("lifecycle_status") != "PUBLISHED" or not row.get("published_revision_id"):
        raise SessionError(409, "RESOURCE_NOT_PUBLISHED", "知识策略资源尚未发布")
    snap = snapshots(db, [row["published_revision_id"]]).get(row["published_revision_id"]) or {}
    cfg = snap.get("config") or {}
    if str(cfg.get("kind") or "").strip() != POLICY_RESOURCE_KIND:
        raise _invalid("不是知识策略资源")
    if not bool(cfg.get("readOnly", False)):
        raise _invalid("知识策略资源必须是只读资源")
    policy_type = str(cfg.get("policyType") or "").strip()
    if policy_type not in VALID_POLICIES:
        raise _invalid("策略资源代码未被平台开放")
    if policy_type != expected_policy:
        raise _invalid("所选知识策略资源与预期策略类型不匹配")
    return snap


@dataclass(frozen=True)
class ProjectCode:
    code: str
    name: str


@dataclass(frozen=True)
class ProjectAuthorization:
    allowed_project_ids: tuple[str, ...]
    evaluated_at: str


class InvestmentProjectClient:
    """投资平台 GIMS 项目授权与项目编码适配器；未配置时明确报 503 不伪造数据。"""

    def __init__(
        self,
        *,
        base_url: str | None = None,
        ak: str | None = None,
        sk: str | None = None,
        enum_item: str | None = None,
        project_code_type: int | None = None,
        http_client: httpx.Client | None = None,
    ) -> None:
        self.base_url = (
            os.getenv("NEWPLATFORM_GIMS_BASE_URL") or os.getenv("NEWPLATFORM_GIMS_ORIGIN") or ""
            if base_url is None
            else base_url
        ).strip().rstrip("/")
        self.ak = (os.getenv("NEWPLATFORM_GIMS_AK", "") if ak is None else ak).strip()
        self.sk = (os.getenv("NEWPLATFORM_GIMS_SK", "") if sk is None else sk).strip()
        raw_enum = (os.getenv("NEWPLATFORM_INVESTMENT_ENUM_ITEM", "0") if enum_item is None else enum_item).strip() or "0"
        if raw_enum not in ("0", "1", "2"):
            raise ValueError("投资项目权限 enumItem 仅支持0、1、2")
        self.enum_item = raw_enum
        self.project_code_type = (
            int(os.getenv("NEWPLATFORM_INVESTMENT_PROJECT_CODE_TYPE", "1") or "1")
            if project_code_type is None
            else int(project_code_type)
        )
        self._external_client = http_client

    def _headers(self) -> dict[str, str]:
        if not self.base_url or (self._external_client is None and not (self.ak and self.sk)):
            raise SessionError(503, "PROJECT_AUTH_UNAVAILABLE", "投资平台接口未配置")
        headers: dict[str, str] = {"Accept": "application/json"}
        if self.ak and self.sk:
            from service.http_requests import _resolve_gims_headers, normalize_origin

            headers.update(
                _resolve_gims_headers(
                    normalize_origin(self.base_url),
                    {"baseUrl": self.base_url, "ak": self.ak, "sk": self.sk},
                )
            )
        return headers

    def list_allowed_projects(self, user_name: str) -> ProjectAuthorization:
        owns = self._external_client is None
        client = self._external_client or httpx.Client(follow_redirects=False, timeout=15.0, trust_env=False)
        try:
            resp = client.post(
                f"{self.base_url}/gims/rest/getPermissionLogic",
                headers=self._headers(),
                json={"enumItem": self.enum_item, "userName": user_name},
            )
            if not (200 <= resp.status_code < 300):
                raise SessionError(503, "PROJECT_AUTH_UNAVAILABLE", "投资平台接口暂不可用")
            try:
                payload = resp.json()
                result = payload.get("result") if isinstance(payload, Mapping) else None
                if isinstance(result, str):
                    result = json.loads(result)
            except ValueError:
                raise SessionError(502, "PROJECT_AUTH_INVALID_RESPONSE", "投资平台权限接口返回格式无效") from None
        except SessionError:
            raise
        except httpx.TimeoutException as exc:
            raise SessionError(504, "PROJECT_AUTH_TIMEOUT", "投资平台接口请求超时") from exc
        except Exception as exc:
            raise SessionError(503, "PROJECT_AUTH_UNAVAILABLE", "投资平台接口暂不可用") from exc
        finally:
            if owns:
                client.close()

        if not isinstance(payload, Mapping) or payload.get("code") != 200 or not isinstance(result, list):
            raise SessionError(502, "PROJECT_AUTH_INVALID_RESPONSE", "投资平台权限接口返回格式无效")
        projects: list[str] = []
        seen: set[str] = set()
        for item in result:
            if not isinstance(item, str) or not item.strip():
                raise SessionError(502, "PROJECT_AUTH_INVALID_RESPONSE", "投资平台权限接口返回了空项目编码")
            code = item.strip()
            if code not in seen:
                seen.add(code)
                projects.append(code)
        return ProjectAuthorization(allowed_project_ids=tuple(projects), evaluated_at=_now_iso())

    def get_project_codes(self, codes: Sequence[str]) -> list[ProjectCode]:
        normalized = list(dict.fromkeys(c.strip() for c in codes if isinstance(c, str) and c.strip()))
        owns = self._external_client is None
        client = self._external_client or httpx.Client(follow_redirects=False, timeout=15.0, trust_env=False)
        try:
            resp = client.get(
                f"{self.base_url}/gims/rest/getProjectCodeAll",
                headers=self._headers(),
                params={"code": ",".join(normalized), "type": self.project_code_type},
            )
            if not (200 <= resp.status_code < 300):
                raise SessionError(503, "PROJECT_CATALOG_UNAVAILABLE", "投资平台接口暂不可用")
            payload = resp.json()
        except SessionError:
            raise
        except httpx.TimeoutException as exc:
            raise SessionError(504, "PROJECT_CATALOG_TIMEOUT", "投资平台接口请求超时") from exc
        except Exception as exc:
            raise SessionError(503, "PROJECT_CATALOG_UNAVAILABLE", "投资平台接口暂不可用") from exc
        finally:
            if owns:
                client.close()

        if not isinstance(payload, Mapping) or payload.get("code") != 200:
            raise SessionError(502, "PROJECT_AUTH_INVALID_RESPONSE", "投资平台项目编码接口返回格式无效")
        raw_list = payload.get("list")
        if raw_list is None:
            return []
        if not isinstance(raw_list, list):
            raise SessionError(502, "PROJECT_AUTH_INVALID_RESPONSE", "投资平台项目编码接口返回格式无效")
        result: list[ProjectCode] = []
        for item in raw_list:
            if (
                not isinstance(item, Mapping)
                or not isinstance(item.get("code"), str)
                or not item["code"].strip()
                or not isinstance(item.get("projectName"), str)
                or not item["projectName"].strip()
            ):
                raise SessionError(502, "PROJECT_AUTH_INVALID_RESPONSE", "投资平台项目编码接口返回了无效项目")
            result.append(ProjectCode(code=item["code"].strip(), name=item["projectName"].strip()))
        return result


def _lookup_actor_username(db, actor: Mapping[str, Any]) -> str:
    if str(actor.get("userId") or "").startswith("api-key:") or bool(actor.get("apiKeyId")):
        raise SessionError(424, "PROJECT_AUTH_IDENTITY_UNAVAILABLE", "API Key 没有可用于投资平台的 userName")
    uid = str(actor.get("userId") or "").strip()
    if not uid:
        raise SessionError(401, "UNAUTHENTICATED", "当前用户身份不可用于项目授权查询")
    row_name = db.execute(
        text("SELECT user_name FROM newplatform.iam_user WHERE id = :uid AND status_cd = 'VALID'"),
        {"uid": uid},
    ).scalar()
    user_name = str(row_name or "").strip()
    if not user_name:
        raise SessionError(424, "PROJECT_AUTH_IDENTITY_UNAVAILABLE", "当前用户缺少投资平台 userName")
    return user_name


class InvestmentProjectAuthorizer:
    def __init__(self, engine, client: InvestmentProjectClient):
        self.engine = engine
        self.client = client

    def __call__(self, actor, _resources):
        with self.engine.connect() as db:
            user_name = _lookup_actor_username(db, actor)
        scope = self.client.list_allowed_projects(user_name)
        return {"investmentProjectPolicy": True, "allowedProjectIds": scope.allowed_project_ids,
                "evaluatedAt": scope.evaluated_at}

    def authorize_scheduled_investment(self):
        return self.client.list_allowed_projects("v_liyu")


def list_policy_projects(
    engine,
    actor: Mapping[str, Any],
    policy_resource_id: str,
    *,
    project_client: Any = None,
    username_loader: Callable[[Any, Mapping[str, Any]], str] | None = None,
) -> dict[str, Any]:
    """查询当前维护者在投资项目策略下可绑定的项目列表，不返回投资平台凭证或全量清单。"""
    with engine.connect() as db:
        require_knowledge_policy(db, actor, policy_resource_id, "INVESTMENT_PROJECT_V1")
        user_name = (username_loader or _lookup_actor_username)(db, actor)

    client = project_client or InvestmentProjectClient()
    authorization = client.list_allowed_projects(user_name)
    allowed = set(authorization.allowed_project_ids)
    project_codes = client.get_project_codes(authorization.allowed_project_ids) if allowed else []
    return {
        "projectIds": list(authorization.allowed_project_ids),
        "projects": [{"code": p.code, "name": p.name} for p in project_codes if p.code in allowed],
        "evaluatedAt": authorization.evaluated_at,
    }


# =============================================================================
# 3. 知识库统计（GET /api/knowledge-spaces/{id}/statistics）
# =============================================================================


def _strategy_of(config: Mapping[str, Any]) -> str:
    raw = str(config.get("chunkStrategy") or "").strip()
    return raw if raw else "GENERAL"


def _int_of(data: Mapping[str, Any], key: str, fallback: int) -> int:
    val = data.get(key)
    if val is None or isinstance(val, bool) or not isinstance(val, (int, float)):
        return fallback
    return int(val)


def summarize_knowledge_statistics(
    documents: Sequence[Mapping[str, Any]],
    chunk_counts: Mapping[tuple[str, str], tuple[int, int]],
    config: Mapping[str, Any],
    model_version: int,
) -> dict[str, Any]:
    """对齐 KnowledgeStatistics.summarize：汇总文档、活动切片、向量覆盖率与配置漂移。"""
    total_chunks = 0
    vectorizable_chunks = 0
    vector_count = 0
    indexed_docs = 0
    failures = 0
    mismatches = 0

    chunk_strategy = _strategy_of(config)
    chunk_overlap = 0 if chunk_strategy == "HEADING" else _int_of(config, "chunkOverlap", 150)
    chunk_size = _int_of(config, "chunkSize", 1000)
    parent_chunk_size = _int_of(config, "parentChunkSize", 4000)
    embedding_model_id = str(config.get("embeddingModelId") or "")
    ocr_model_id = str(config.get("ocrModelId") or "")

    for doc in documents:
        prev = doc.get("previousIndex") if isinstance(doc.get("previousIndex"), Mapping) else {}
        active = prev if (not str(doc.get("collection") or "").strip() and prev) else doc
        generation = str(active.get("activeGeneration") or "").strip() or str(doc.get("jobId") or "").strip()
        counts = chunk_counts.get((str(doc.get("id") or ""), generation))
        vectorizable = 0
        if counts is not None:
            total_chunks += int(counts[0])
            vectorizable = int(counts[1])
        vectorizable_chunks += vectorizable

        if str(doc.get("status") or "") in ("FAILED", "INTERRUPTED"):
            failures += 1

        if str(active.get("collection") or "").strip() and str(active.get("activeGeneration") or "").strip():
            indexed_docs += 1
            vector_count += min(vectorizable, _int_of(active, "chunkCount", 0))
            settings = active.get("indexSettings") if isinstance(active.get("indexSettings"), Mapping) else {}
            index_cfg = active.get("indexConfig") if isinstance(active.get("indexConfig"), Mapping) else {}
            if (
                _int_of(active, "sourceVersion", -1) != _int_of(doc, "sourceVersion", -1)
                or embedding_model_id != str(active.get("embeddingModelId") or "")
                or model_version != _int_of(active, "embeddingModelVersion", -1)
                or not same_vector_store(config, index_cfg)
                or not settings
                or chunk_strategy != _strategy_of(settings)
                or chunk_size != _int_of(settings, "chunkSize", -1)
                or chunk_overlap != _int_of(settings, "chunkOverlap", -1)
                or (chunk_strategy == "PARENT_CHILD" and parent_chunk_size != _int_of(settings, "parentChunkSize", -1))
                or ocr_model_id != str(settings.get("ocrModelId") or "")
            ):
                mismatches += 1

    doc_count = len(documents)
    warnings = (
        []
        if mismatches == 0
        else [{"code": "INDEX_REBUILD_REQUIRED", "message": "活动索引配置与当前配置不一致或缺少策略快照，请重建"}]
    )
    return {
        "documentCount": doc_count,
        "chunkCount": total_chunks,
        "vectorCount": vector_count,
        "indexedDocumentCount": indexed_docs,
        "failedDocumentCount": failures,
        "indexMismatchCount": mismatches,
        "rebuildRequired": mismatches > 0,
        "vectorCoverage": 0.0 if vectorizable_chunks == 0 else vector_count * 100.0 / vectorizable_chunks,
        "documentVectorCoverage": 0.0 if doc_count == 0 else indexed_docs * 100.0 / doc_count,
        "evidence": "COMMITTED_DOCUMENT_INDEX_METADATA",
        "warnings": warnings,
    }


def _reconstruct_previous_index(row: Mapping[str, Any]) -> dict[str, Any]:
    bits = row.get("previous_index_fields")
    if bits is None:
        return {}
    mask = int(bits)

    def has_bit(idx: int) -> bool:
        return (mask & (1 << idx)) != 0

    prev: dict[str, Any] = {}
    simple_fields = (
        (0, "id", "previous_id"),
        (1, "resourceId", "previous_resource_id"),
        (2, "fileId", "previous_file_id"),
        (3, "name", "previous_name"),
        (4, "sourceVersion", "previous_source_version"),
        (5, "status", "previous_status"),
        (6, "jobId", "previous_job_id"),
        (7, "collection", "previous_collection"),
        (8, "embeddingModelId", "previous_embedding_model_id"),
        (9, "chunkCount", "previous_chunk_count"),
        (10, "errorCode", "previous_error_code"),
        (11, "error", "previous_error_message"),
        (12, "createdAt", "previous_created_at"),
        (13, "activeGeneration", "previous_active_generation"),
        (14, "embeddingModelVersion", "previous_embedding_model_version"),
    )
    for bit_idx, key, col in simple_fields:
        if has_bit(bit_idx):
            prev[key] = row.get(col)
    if has_bit(15):
        if has_bit(22):
            prev["indexConfig"] = None
        else:
            cfg: dict[str, Any] = {}
            if has_bit(16):
                cfg["qdrantUrl"] = row.get("previous_vector_endpoint") or ""
            if has_bit(17):
                cfg["qdrantCredentialRef"] = row.get("previous_vector_credential_ref") or ""
            if has_bit(25) and "previous_vector_type" in row:
                cfg["vectorType"] = row.get("previous_vector_type")
            prev["indexConfig"] = cfg
    if has_bit(18):
        if has_bit(23):
            prev["indexSettings"] = None
        else:
            st: dict[str, Any] = {}
            if has_bit(19):
                st["chunkSize"] = row.get("previous_chunk_size")
            if has_bit(20):
                st["chunkOverlap"] = row.get("previous_chunk_overlap")
            if has_bit(21):
                st["ocrModelId"] = row.get("previous_ocr_model_id") or ""
            if has_bit(24) and "previous_chunk_strategy" in row:
                st["chunkStrategy"] = row.get("previous_chunk_strategy")
            if has_bit(26) and "previous_parent_chunk_size" in row:
                st["parentChunkSize"] = row.get("previous_parent_chunk_size")
            prev["indexSettings"] = st
    return prev


def _load_statistics_inputs(db, resource_id: str) -> tuple[list[dict[str, Any]], dict[tuple[str, str], tuple[int, int]]]:
    doc_cols = _table_columns(db, "kb_document")
    gen_cols = _table_columns(db, "kb_index_generation")
    chunk_cols = _table_columns(db, "kb_chunk")

    extra_doc_cols = [c for c in ("previous_vector_type", "previous_chunk_strategy", "previous_parent_chunk_size") if c in doc_cols]
    extra_gen_cols = [c for c in ("vector_type", "chunk_strategy", "parent_chunk_size") if c in gen_cols]

    doc_select = ", ".join([f"d.{c}" for c in extra_doc_cols])
    gen_select = ", ".join([f"g.{c} AS g_{c}" for c in extra_gen_cols])
    extra_sql = "".join(f", {part}" for part in (doc_select, gen_select) if part)

    doc_rows = db.execute(
        text(
            f"""
            SELECT d.id, d.source_version, d.document_status, d.latest_job_id,
                   d.current_index_active, d.document_index_settings_present,
                   d.document_embedding_model_id, d.document_chunk_count,
                   d.previous_index_fields, d.previous_id, d.previous_resource_id, d.previous_file_id,
                   d.previous_name, d.previous_source_version, d.previous_status, d.previous_job_id,
                   d.previous_collection, d.previous_embedding_model_id, d.previous_chunk_count,
                   d.previous_error_code, d.previous_error_message, d.previous_created_at,
                   d.previous_active_generation, d.previous_embedding_model_version,
                   d.previous_vector_endpoint, d.previous_vector_credential_ref,
                   d.previous_chunk_size, d.previous_chunk_overlap, d.previous_ocr_model_id,
                   g.id AS gen_id, g.original_generation_id, g.source_version AS g_source_version,
                   g.collection_name, g.embedding_model_id AS g_embedding_model_id,
                   g.embedding_model_version AS g_embedding_model_version,
                   g.vector_endpoint, g.vector_credential_ref, g.chunk_size, g.chunk_overlap,
                   g.parser_options_json, g.chunk_count AS g_chunk_count
                   {extra_sql}
            FROM newplatform.kb_document d
            LEFT JOIN newplatform.kb_index_generation g
              ON g.id = d.active_generation_id AND d.current_index_active AND g.status_cd = 'VALID'
            WHERE d.knowledge_resource_id = :rid AND d.status_cd = 'VALID'
            ORDER BY d.created_at, d.id
            """
        ),
        {"rid": resource_id},
    ).mappings().all()

    documents: list[dict[str, Any]] = []
    for r in doc_rows:
        item: dict[str, Any] = {
            "id": str(r["id"]),
            "sourceVersion": int(r["source_version"] or 1),
            "status": str(r["document_status"] or ""),
            "jobId": str(r["latest_job_id"] or ""),
            "collection": "",
            "embeddingModelId": str(r["document_embedding_model_id"] or ""),
            "chunkCount": int(r["document_chunk_count"] or 0),
        }
        if r.get("gen_id") and r.get("current_index_active"):
            item["activeGeneration"] = str(r["original_generation_id"] or r["gen_id"])
            item["sourceVersion"] = int(r["g_source_version"] or item["sourceVersion"])
            item["collection"] = str(r["collection_name"] or "")
            item["embeddingModelId"] = str(r["g_embedding_model_id"] or "")
            if r.get("g_embedding_model_version") is not None:
                item["embeddingModelVersion"] = int(r["g_embedding_model_version"])
            item["chunkCount"] = int(r["g_chunk_count"] or 0)
            idx_cfg: dict[str, Any] = {
                "qdrantUrl": str(r["vector_endpoint"] or ""),
                "qdrantCredentialRef": str(r["vector_credential_ref"] or ""),
            }
            if r.get("g_vector_type") is not None:
                idx_cfg["vectorType"] = str(r["g_vector_type"])
            item["indexConfig"] = idx_cfg

            if r.get("document_index_settings_present"):
                settings = json.loads(r["parser_options_json"] or "{}")
                if r.get("chunk_size") is not None:
                    settings["chunkSize"] = int(r["chunk_size"])
                if r.get("chunk_overlap") is not None:
                    settings["chunkOverlap"] = int(r["chunk_overlap"])
                if r.get("g_chunk_strategy") is not None:
                    settings["chunkStrategy"] = str(r["g_chunk_strategy"])
                if r.get("g_parent_chunk_size") is not None:
                    settings["parentChunkSize"] = int(r["g_parent_chunk_size"])
                item["indexSettings"] = settings
        prev = _reconstruct_previous_index(r)
        if prev:
            item["previousIndex"] = prev
        documents.append(item)

    has_role = "chunk_role" in chunk_cols
    vec_expr = (
        "SUM(CASE WHEN COALESCE(c.chunk_role, '') <> 'PARENT' THEN 1 ELSE 0 END)"
        if has_role
        else "COUNT(*)"
    )
    count_rows = db.execute(
        text(
            f"""
            SELECT c.document_id,
                   COALESCE(g.original_generation_id, c.generation_id) AS generation,
                   COUNT(*) AS chunk_count,
                   {vec_expr} AS vectorizable_count
            FROM newplatform.kb_chunk c
            LEFT JOIN newplatform.kb_index_generation g ON g.id = c.generation_id
            WHERE c.knowledge_resource_id = :rid AND c.status_cd = 'VALID'
            GROUP BY c.document_id, COALESCE(g.original_generation_id, c.generation_id)
            """
        ),
        {"rid": resource_id},
    ).mappings().all()

    chunk_counts = {
        (str(r["document_id"]), str(r["generation"])): (int(r["chunk_count"] or 0), int(r["vectorizable_count"] or 0))
        for r in count_rows
    }
    return documents, chunk_counts


def get_knowledge_statistics(
    engine,
    actor: Mapping[str, Any],
    resource_id: str,
    *,
    vector_settings: KnowledgeVectorSettings | None = None,
    stats_loader: Callable[[Any, str], tuple[list[dict[str, Any]], dict[tuple[str, str], tuple[int, int]]]] | None = None,
) -> dict[str, Any]:
    """汇总已授权知识空间的活动索引统计；仅 USE 即可看计数，不返回原文。"""
    active_vector_settings = vector_settings or KnowledgeVectorSettings.from_env()
    with engine.connect() as db:
        row = directory_row(db, resource_id)
        if row is None:
            raise SessionError(404, "NOT_FOUND", "记录不存在或已删除")
        actions = current_actions(db, row, actor, resource_id)
        if "VIEW" not in actions and "USE" not in actions:
            raise SessionError(403, "PERMISSION_DENIED", "没有执行该操作的权限")
        if row["resource_type"] != "KNOWLEDGE":
            raise _invalid("资源类型不是KNOWLEDGE")

        revision_id = row["draft_id"]
        if "EDIT" not in actions and (row.get("published_version") or 0) > 0:
            revision_id = row.get("published_revision_id") or f"{resource_id}:{row['published_version']}"
        snap = snapshots(db, [revision_id]).get(revision_id) or {}
        config = active_vector_settings.resolve(snap.get("config") or {})

        model_id = str(config.get("embeddingModelId") or "").strip()
        pinned = snap.get("bindingVersions") if isinstance(snap.get("bindingVersions"), Mapping) else {}
        latest = -1
        if model_id:
            model_row = directory_row(db, model_id)
            if model_row is not None:
                latest = int(model_row.get("published_version") or 0)
        model_version = _int_of(pinned, model_id, latest) if model_id and model_id in pinned else latest

        documents, chunk_counts = (stats_loader or _load_statistics_inputs)(db, resource_id)

    return summarize_knowledge_statistics(documents, chunk_counts, config, model_version)


# =============================================================================
# 4. 文档切片查看（GET /api/knowledge-spaces/{id}/documents/{documentId}/chunks）
# =============================================================================


def _load_document_chunks(
    db,
    resource_id: str,
    document_id: str,
    generation: str,
    query: str,
    paging: tuple[int, int] | None,
) -> tuple[list[dict[str, Any]], int | None]:
    chunk_cols = _table_columns(db, "kb_chunk")
    role_select = ", c.chunk_role, c.parent_chunk_id" if "chunk_role" in chunk_cols else ""
    params: dict[str, Any] = {
        "rid": resource_id,
        "doc": document_id,
        "gen": generation,
        "q": query,
    }
    where_sql = """
        FROM newplatform.kb_chunk c
        LEFT JOIN newplatform.kb_index_generation g ON g.id = c.generation_id
        WHERE c.knowledge_resource_id = :rid
          AND c.document_id = :doc
          AND c.status_cd = 'VALID'
          AND (c.generation_id = :gen OR g.original_generation_id = :gen)
          AND (:q = '' OR strpos(lower(COALESCE(c.content, '')), lower(:q)) > 0)
    """
    limit_sql = ""
    if paging is not None:
        page, size = paging
        params["size"] = size
        params["offset"] = (page - 1) * size
        limit_sql = " LIMIT :size OFFSET :offset"

    rows = db.execute(
        text(
            f"""
            SELECT c.id, c.knowledge_resource_id, c.document_id, c.file_id, c.document_version,
                   COALESCE(g.original_generation_id, c.generation_id) AS generation,
                   c.ordinal, c.page_number, c.source_location, c.content
                   {role_select}
            {where_sql}
            ORDER BY c.ordinal, c.id
            {limit_sql}
            """
        ),
        params,
    ).mappings().all()

    items: list[dict[str, Any]] = []
    for r in rows:
        entry: dict[str, Any] = {
            "id": str(r["id"]),
            "resourceId": str(r["knowledge_resource_id"]),
            "documentId": str(r["document_id"]),
            "fileId": str(r["file_id"]),
            "sourceVersion": int(r["document_version"] or 1),
            "generation": str(r["generation"] or ""),
            "ordinal": int(r["ordinal"] or 0),
            "page": r["page_number"],
            "location": str(r["source_location"] or ""),
            "text": str(r["content"] or ""),
        }
        if r.get("chunk_role") is not None:
            entry["chunkRole"] = str(r["chunk_role"])
        if r.get("parent_chunk_id") is not None:
            entry["parentChunkId"] = str(r["parent_chunk_id"])
        items.append(entry)

    total = None
    if paging is not None:
        total = int(db.execute(text("SELECT count(*) " + where_sql), params).scalar_one())
    return items, total


def list_document_chunks(
    engine,
    actor: Mapping[str, Any],
    resource_id: str,
    document_id: str,
    *,
    page: int | None = None,
    page_size: int | None = None,
    q: str = "",
    keyword: str = "",
    doc_loader: Callable[[Any, str], Mapping[str, Any] | None] | None = None,
    chunks_loader: Callable[..., tuple[list[dict[str, Any]], int | None]] | None = None,
) -> Any:
    """查看文档活动代次切片；严格校验知识空间 VIEW 权限，不把 USE 提升为原文查看权。"""
    try:
        paging = _validate_paging(page, page_size)
        needle = (q or "").strip() or (keyword or "").strip()
        with engine.connect() as db:
            row = directory_row(db, resource_id)
            require(db, row, actor, resource_id, "VIEW")
            if row["resource_type"] != "KNOWLEDGE":
                raise _invalid("资源类型不是KNOWLEDGE")

            doc = (doc_loader or current_document)(db, document_id)
            if doc is None:
                raise SessionError(404, "NOT_FOUND", "记录不存在或已删除")
            if str(doc["knowledge_resource_id"]) != resource_id:
                raise SessionError(404, "NO_DATA", "知识空间中不存在该文档")

            generation = str(doc.get("active_generation_id") or "").strip() or str(doc.get("latest_job_id") or "").strip()
            items, total = (chunks_loader or _load_document_chunks)(db, resource_id, document_id, generation, needle, paging)
            if paging is None:
                result: Any = items
            else:
                p, s = paging
                total_count = int(total or 0)
                result = {
                    "items": items,
                    "total": total_count,
                    "page": p,
                    "pageSize": s,
                    "totalPages": (total_count + s - 1) // s if total_count else 0,
                }
    except SessionError as exc:
        audit(engine, actor, "KNOWLEDGE_DOCUMENT_CHUNKS_READ", ("KNOWLEDGE_DOCUMENT", document_id, None), exc)
        raise
    audit(engine, actor, "KNOWLEDGE_DOCUMENT_CHUNKS_READ", ("KNOWLEDGE_DOCUMENT", document_id, None), None)
    return result


# =============================================================================
# 5. 知识空间索引重建（POST /api/knowledge-spaces/{id}/rebuild）
# =============================================================================


def _load_space_documents(db, resource_id: str) -> list[dict[str, Any]]:
    rows = db.execute(
        text(
            """
            SELECT d.*, v.file_id
            FROM newplatform.kb_document d
            LEFT JOIN newplatform.kb_document_version v
              ON v.document_id = d.id AND v.source_version = d.source_version
            WHERE d.knowledge_resource_id = :rid AND d.status_cd = 'VALID'
            ORDER BY d.created_at, d.id
            """
        ),
        {"rid": resource_id},
    ).mappings().all()
    return [dict(r) for r in rows]


def _load_job_options(db, job_id: str) -> dict[str, Any]:
    if not job_id:
        return {}
    raw = db.execute(
        text("SELECT operation_options_json FROM newplatform.kb_job WHERE id = :id AND status_cd = 'VALID'"),
        {"id": job_id},
    ).scalar()
    if not raw:
        return {}
    try:
        parsed = json.loads(raw)
        return parsed if isinstance(parsed, dict) else {}
    except ValueError:
        return {}


def rebuild_knowledge_space(
    engine,
    actor: Mapping[str, Any],
    resource_id: str,
    *,
    docs_loader: Callable[[Any, str], list[dict[str, Any]]] | None = None,
    job_options_loader: Callable[[Any, str], dict[str, Any]] | None = None,
    enqueue_fn: Callable[[Any, Mapping[str, Any], str, Mapping[str, Any]], dict[str, Any]] | None = None,
) -> dict[str, list[dict[str, Any]]]:
    """为知识空间下每个有效文档显式创建新一代索引任务；未成功的旧索引不冒充新代。"""
    try:
        with engine.begin() as db:
            row = directory_row(db, resource_id)
            require(db, row, actor, resource_id, "EDIT")
            if row["resource_type"] != "KNOWLEDGE":
                raise _invalid("资源类型不是KNOWLEDGE")

            docs = (docs_loader or _load_space_documents)(db, resource_id)
            jobs: list[dict[str, Any]] = []
            for doc in docs:
                doc_id = str(doc["id"])
                lock(db, "knowledge-document:" + doc_id)
                if str(doc.get("document_status") or "") in ("QUEUED", "RUNNING"):
                    raise SessionError(409, "CONFLICT", "文档正在处理，不能重复启动")

                old_options = (job_options_loader or _load_job_options)(db, str(doc.get("latest_job_id") or ""))
                parser_state = old_options.get("parser") if isinstance(old_options.get("parser"), Mapping) else None
                next_details = check_docling_retry_state(parser_state)

                job_id = str(uuid4())
                now = _now_iso()
                values = {
                    "id": doc_id,
                    "resource": resource_id,
                    "job": job_id,
                    "owner": actor["userId"],
                    "file": str(doc.get("file_id") or ""),
                    "created": now,
                }
                if enqueue_fn is not None:
                    job_record = enqueue_fn(db, values, "INDEX", next_details)
                else:
                    from service.knowledge_runtime import preserve_previous_index_in_db

                    preserve_previous_index_in_db(db, doc_id)
                    enqueue_job(db, values, "INDEX", next_details)
                    db.execute(
                        text(
                            """
                            UPDATE newplatform.kb_document
                            SET document_status = 'QUEUED', latest_job_id = :job,
                                error_code = NULL, error_message = NULL,
                                current_index_active = FALSE,
                                row_version = row_version + 1, updated_at = now()
                            WHERE id = :id
                            """
                        ),
                        values,
                    )
                    saved = db.execute(
                        text("SELECT * FROM newplatform.kb_job WHERE id = :job"),
                        values,
                    ).mappings().one()
                    job_record = {**job_view(saved), "details": next_details}
                jobs.append(job_record)
            result = {"jobs": jobs}
    except SessionError as exc:
        audit(engine, actor, "KNOWLEDGE_REBUILD_REQUESTED", ("KNOWLEDGE", resource_id, None), exc)
        raise
    audit(engine, actor, "KNOWLEDGE_REBUILD_REQUESTED", ("KNOWLEDGE", resource_id, None), None)
    return result
