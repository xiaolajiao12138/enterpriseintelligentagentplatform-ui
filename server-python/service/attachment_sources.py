"""Java 附件来源的标准部署适配。来源地址只由服务端配置，原件经文件存储服务与既有权限校验。"""

from __future__ import annotations

from dataclasses import dataclass
from datetime import datetime, timezone
from hashlib import sha256
import json
from typing import Any
from urllib.parse import parse_qs, quote, unquote, urlsplit, urlunsplit
from uuid import uuid4

import httpx
from sqlalchemy import text

from repository.bootstrap import lock
from repository.knowledge_documents import (
    bind_document_version,
    cleanup_references,
    current_document,
    enqueue_job,
    retire_document,
)
from service.capabilities import resolve_secret_reference
from service.file_storage import FileStorageService, load_file_record, persist_migration_file, read_file_bytes
from service.http_requests import _resolve_gims_headers, normalize_origin
from service.knowledge_documents import FILE_LIMIT, detect_image_mime
from service.knowledge_jobs import retry_job
from service.knowledge_runtime import generation_uuid, validate_knowledge_policy_access
from service.local_session import SessionError
from service.mims_cursor import (
    MimsScanProgress,
    advance_mims_cursor,
    is_mims_dwg,
    parse_mims_time,
    resolve_mims_window,
)
from service.model_resources import directory_row, require, resource_write, snapshots
from service.vector_credentials import (
    CredentialCipher as VectorCredentialCipher,
    KnowledgeVectorSettings,
    VectorStoreGateway,
)


GLOBAL_CATEGORIES = ("POLICY_DOCUMENT", "ANALYSIS_MATERIAL", "INSTITUTIONAL_DOCUMENT")
PROJECT_STAGES = ("初期研判", "项目立项", "前期工作", "投资决策", "建前准备")
MIMS_DOWNLOAD = "/mims/rest/open/attachments/download/"
MIMS_TIME = "%Y-%m-%d %H:%M:%S"


@dataclass(frozen=True)
class Source:
    kind: str
    path: str
    name: str
    external: str = ""
    updated: str = ""
    project: str = ""
    project_name: str = ""
    stage: int | None = None
    node: str = ""
    category: str = ""
    withdrawn: bool = False
    file_type: str = ""

    @property
    def key(self):
        if self.kind == "PROJECT":
            identity = [self.kind, self.project, self.stage, self.node, self.path]
        elif self.kind == "GLOBAL":
            identity = [self.kind, self.category, self.external or self.path]
        else:
            identity = [self.kind, self.external]
        return sha256(json.dumps(identity, ensure_ascii=False, separators=(",", ":")).encode()).hexdigest()


def _source_failure(code, message):
    return SessionError(502, code, message)


def _filename(path):
    url = urlsplit(path)
    return parse_qs(url.query).get("fileName", [unquote(url.path.rsplit("/", 1)[-1])])[0]


def _detect_mime(name: str, content: bytes) -> str:
    img = detect_image_mime(content)
    if img is not None:
        return img
    if content.startswith(b"%PDF-"):
        return "application/pdf"
    ext = name.rsplit(".", 1)[-1].lower() if "." in name else ""
    known = {
        "txt": "text/plain",
        "md": "text/markdown",
        "csv": "text/csv",
        "html": "text/html",
        "htm": "text/html",
        "json": "application/json",
        "xml": "application/xml",
        "yaml": "application/yaml",
        "yml": "application/yaml",
        "pdf": "application/pdf",
        "png": "image/png",
        "jpg": "image/jpeg",
        "jpeg": "image/jpeg",
        "bmp": "image/bmp",
        "gif": "image/gif",
        "webp": "image/webp",
        "docx": "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
        "xlsx": "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
        "pptx": "application/vnd.openxmlformats-officedocument.presentationml.presentation",
    }
    return known.get(ext, "application/octet-stream")


def _gims_download_url(base, source):
    parsed = urlsplit(source.path)
    relative = parsed.path.removeprefix("/gims") if parsed.path.startswith("/gims/upload/") else parsed.path
    decoded = unquote(relative)
    if (
        parsed.fragment
        or parsed.username is not None
        or ((parsed.netloc or parsed.scheme) and normalize_origin(source.path) != normalize_origin(base))
        or not decoded.startswith("/upload/")
        or "\\" in decoded
        or any(part in (".", "..") for part in decoded.split("/"))
        or any(ord(c) < 32 or 127 <= ord(c) <= 159 for c in decoded + unquote(parsed.query))
    ):
        raise SessionError(422, "ATTACHMENT_PATH_INVALID", "附件下载地址超出 GIMS 配置范围")
    configured = urlsplit(base)
    return urlunsplit((configured.scheme, configured.netloc, "/gims" + relative, parsed.query, ""))


class AttachmentIndexAudit:
    """迁移续办专用索引对账（对齐 AttachmentIndexAudit.java，在数据库事务外核对向量点数）。"""

    def __init__(
        self,
        engine,
        *,
        vector_settings: KnowledgeVectorSettings | None = None,
        encryption_key: str | None = None,
        http_client: httpx.Client | None = None,
    ) -> None:
        self.engine = engine
        self.vector_settings = vector_settings
        self.encryption_key = encryption_key
        self._http_client = http_client

    def _gateway(self) -> VectorStoreGateway | None:
        if self.vector_settings is None:
            return None
        cipher = VectorCredentialCipher(self.encryption_key) if self.encryption_key else None

        def _resolve(ref: str) -> str:
            with self.engine.connect() as db:
                return resolve_secret_reference(db, ref, encryption_key=self.encryption_key)

        return VectorStoreGateway(
            engine=self.engine,
            settings=self.vector_settings,
            cipher=cipher,
            secret_resolver=_resolve,
            http_client=self._http_client,
        )

    def incomplete(self, resource_id: str, document_id: str, source_version: int) -> bool:
        with self.engine.connect() as db:
            row = db.execute(
                text(
                    """
                    SELECT d.knowledge_resource_id, d.source_version, d.document_status,
                           d.current_index_active, d.active_generation_id,
                           g.original_generation_id, g.collection_name,
                           g.vector_type, g.vector_endpoint, g.vector_credential_ref
                    FROM newplatform.kb_document d
                    LEFT JOIN newplatform.kb_index_generation g
                      ON g.id = d.active_generation_id AND g.status_cd = 'VALID'
                    WHERE d.id = :doc AND d.status_cd = 'VALID'
                    """
                ),
                {"doc": document_id},
            ).mappings().first()
            if row is None or str(row["knowledge_resource_id"]) != resource_id:
                return False
            if int(row["source_version"] or 0) != source_version or str(row["document_status"] or "") != "INDEXED":
                return False
            gen_id = str(row.get("active_generation_id") or "").strip()
            orig_gen = str(row.get("original_generation_id") or "").strip()
            collection = str(row.get("collection_name") or "").strip()
            if not row.get("current_index_active") or not gen_id or not orig_gen or not collection:
                return True
            expected = int(
                db.execute(
                    text(
                        """
                        SELECT COUNT(*) FROM newplatform.kb_chunk
                        WHERE document_id = :doc AND generation_id = :gen AND document_version = :ver
                          AND status_cd = 'VALID' AND COALESCE(chunk_role, '') <> 'PARENT'
                        """
                    ),
                    {"doc": document_id, "gen": gen_id, "ver": source_version},
                ).scalar_one()
            )
            if expected == 0:
                return True
            idx_cfg = {
                "vectorType": str(row.get("vector_type") or "QDRANT"),
                "qdrantUrl": str(row.get("vector_endpoint") or ""),
                "qdrantCredentialRef": str(row.get("vector_credential_ref") or ""),
            }

        gateway = self._gateway()
        if gateway is None or not idx_cfg["qdrantUrl"]:
            return False
        # 事务外检查远端向量数；对未实现 /points/count 仅实现 /collections/{col} 的简化 mock 避免误判
        if idx_cfg["vectorType"] == "QDRANT":
            vtype, url, cred, _ = gateway._connection(idx_cfg, collection)
            resp = gateway._call_http(
                vtype,
                url,
                cred,
                "POST",
                f"/collections/{collection}/points/count",
                {
                    "exact": True,
                    "filter": {
                        "must": [
                            {"key": "documentId", "match": {"value": document_id}},
                            {"key": "sourceVersion", "match": {"value": source_version}},
                        ]
                    },
                },
                missing_allowed=True,
            )
            if resp is None:
                # 仅当集合本身也不存在（GET 404）才视为索引缺失
                exists = gateway._call_http(vtype, url, cred, "GET", f"/collections/{collection}", missing_allowed=True)
                return exists is None
            actual = int((gateway._qdrant(resp).get("result") or {}).get("count", -1))
            return actual != expected
        return gateway.count(idx_cfg, collection, document_id, source_version) != expected


class ConfiguredAttachmentCollector:
    def __init__(
        self,
        engine,
        settings,
        gims,
        project_client,
        project_authorizer,
        *,
        mims_base="",
        files_backend="database",
        file_storage: FileStorageService | None = None,
        vector_settings: KnowledgeVectorSettings | None = None,
        encryption_key: str | None = None,
        http_client: httpx.Client | None = None,
    ):
        self.engine = engine
        self.settings = settings
        self.gims = gims or {}
        self.project_client = project_client
        self.project_authorizer = project_authorizer
        self.mims_base = mims_base.rstrip("/")
        if self.mims_base:
            normalize_origin(self.mims_base)
        self.files_backend = (files_backend or "database").lower()
        self.file_storage = file_storage
        self.vector_settings = vector_settings
        self.encryption_key = encryption_key
        self._http_client = http_client
        self.index_audit = (
            AttachmentIndexAudit(
                engine,
                vector_settings=vector_settings,
                encryption_key=encryption_key,
                http_client=http_client,
            )
            if engine is not None
            else None
        )

    def _storage(self) -> FileStorageService:
        if self.file_storage is not None:
            return self.file_storage
        if self.files_backend != "database":
            raise SessionError(503, "FILE_STORAGE_UNAVAILABLE", "S3 文件存储服务未装配")
        return FileStorageService()

    def _target(self, kind, key):
        if kind == "PROJECT":
            projects = self.settings.get("project-resource-ids") or {}
            configured = projects.get(key, "") if isinstance(projects, dict) else ""
        else:
            configured = self.settings.get(kind.lower() + "-resource-id", "")
        with self.engine.connect() as db:
            registered = db.execute(
                text(
                    """SELECT knowledge_resource_id FROM newplatform.kb_attachment_target
                    WHERE source_kind=:kind AND target_key=:key"""
                ),
                {"kind": kind, "key": key},
            ).scalar_one_or_none()
        if registered and configured and registered != configured:
            raise SessionError(409, "ATTACHMENT_TARGET_CONFLICT", "附件配置与已登记的目标知识库不一致")
        target = registered or configured
        if not isinstance(target, str) or not target.strip():
            raise SessionError(503, "ATTACHMENT_TARGET_UNCONFIGURED", "请选择已发布的附件目标知识库")
        return target.strip()

    def _gims_json(self, client, method, path, **kwargs):
        base = str(self.gims.get("baseUrl") or "").rstrip("/")
        if not base:
            raise SessionError(503, "ATTACHMENT_SOURCE_UNCONFIGURED", "GIMS 附件来源未配置")
        headers = _resolve_gims_headers(normalize_origin(base), self.gims)
        return self._request_json(client, method, base + path, headers=headers, **kwargs)

    @staticmethod
    def _request_json(client, method, url, **kwargs):
        try:
            response = client.request(method, url, **kwargs)
            response.raise_for_status()
            return response.json()
        except (httpx.HTTPError, ValueError):
            raise _source_failure("ATTACHMENT_LIST_FAILED", "附件来源清单请求失败") from None

    def _global(self, client, category):
        files = self._gims_json(client, "GET", "/gims/rest/getLoadDocData", params={"type": category})
        if not isinstance(files, list):
            raise _source_failure("ATTACHMENT_LIST_INVALID", "GIMS 全局附件清单格式无效")
        for item in files:
            if not isinstance(item, dict):
                raise _source_failure("ATTACHMENT_LIST_INVALID", "GIMS 全局附件条目格式无效")
            path = str(item.get("fileUrl") or "")
            identifier = str(item["id"]) if item.get("id") is not None else ""
            withdrawn = item.get("isDeleted") not in (None, 0, "0")
            if not (identifier or path) or (not withdrawn and not path):
                raise _source_failure("ATTACHMENT_LIST_INVALID", "GIMS 全局附件缺少来源标识或下载路径")
            version = item.get("version")
            marker = str(item.get("updatedAt") or "") + (f"\nversion:{version}" if version not in (None, "") else "")
            yield Source(
                "GLOBAL",
                path,
                str(item.get("fileName") or _filename(path)),
                identifier,
                marker,
                category=category,
                withdrawn=withdrawn,
            )

    def _project(self, client, code, name, stage):
        payload = {"code": code, "type": stage}
        response = self._gims_json(client, "POST", "/gims/rest/getAttachmentCollection", json=payload)
        if not isinstance(response, dict) or response.get("code") != 200:
            raise _source_failure("ATTACHMENT_LIST_INVALID", "GIMS 项目阶段清单未返回成功业务码")
        rows = response.get("list") or []
        if not isinstance(rows, list):
            raise _source_failure("ATTACHMENT_LIST_INVALID", "GIMS 项目阶段清单格式无效")
        for item in rows:
            if (
                not isinstance(item, dict)
                or item.get("code") != code
                or not item.get("name")
                or not isinstance(item.get("file") or [], list)
            ):
                raise _source_failure("ATTACHMENT_LIST_INVALID", "GIMS 项目附件归属或清单格式无效")
            for path in item.get("file") or []:
                if not isinstance(path, str) or not path.strip():
                    raise _source_failure("ATTACHMENT_LIST_INVALID", "GIMS 项目附件路径缺失")
                yield Source(
                    "PROJECT",
                    path,
                    _filename(path),
                    updated=str(item.get("updateAt") or ""),
                    project=code,
                    project_name=name,
                    stage=stage,
                    node=str(item["name"]),
                )

    def _mims(self, client, since, progress: MimsScanProgress | None = None):
        if not self.mims_base:
            raise SessionError(503, "ATTACHMENT_SOURCE_UNCONFIGURED", "MIMS 附件来源未配置")
        page = 1
        seen_pages = set()
        while True:
            response = self._request_json(
                client,
                "POST",
                self.mims_base + "/mims/rest/open/attachments/list",
                json={"page": page, "size": 20, "date": since},
            )
            if (
                not isinstance(response, dict)
                or str(response.get("code")) != "200"
                or not isinstance(response.get("data"), list)
            ):
                raise _source_failure("ATTACHMENT_LIST_INVALID", "MIMS 附件清单格式无效")
            rows = response["data"]
            if not rows:
                if progress is not None:
                    progress.complete = True
                return
            if any(
                not isinstance(item, dict)
                or not isinstance(item.get("id"), str)
                or not item["id"].strip()
                or not isinstance(item.get("fileName"), str)
                or not item["fileName"].strip()
                for item in rows
            ):
                raise _source_failure("ATTACHMENT_LIST_INVALID", "MIMS 附件缺少字符串 ID 或文件名")
            identifiers = tuple(item["id"] for item in rows)
            if identifiers in seen_pages:
                raise _source_failure("MIMS_LIST_REPEATED", "MIMS 附件来源返回重复页")
            seen_pages.add(identifiers)
            for item in rows:
                updated = parse_mims_time(item.get("createdTime"))
                path = MIMS_DOWNLOAD + quote(item["id"], safe="")
                yield Source(
                    "MIMS",
                    path,
                    item["fileName"],
                    item["id"],
                    updated,
                    file_type=str(item.get("fileType") or ""),
                )
            page += 1

    @staticmethod
    def _date(value):
        return parse_mims_time(value)

    def _current(self, db, target, source):
        return db.execute(
            text(
                """SELECT s.id, s.active, v.revision, v.file_id, v.document_id, v.job_id,
                    v.sha256, v.size_bytes, v.etag, v.source_updated_at, v.source_version, v.source_path
                FROM newplatform.kb_attachment_source s
                JOIN newplatform.kb_attachment_source_version v ON v.source_id=s.id AND v.revision=s.current_revision
                WHERE s.knowledge_resource_id=:resource AND s.source_key=:key"""
            ),
            {"resource": target, "key": source.key},
        ).mappings().one_or_none()

    def _get_file(self, client, source, etag):
        if source.kind == "MIMS":
            url, headers = self.mims_base + source.path, {}
        else:
            url = _gims_download_url(self.gims["baseUrl"], source)
            headers = _resolve_gims_headers(normalize_origin(url), self.gims)
        if etag:
            headers["If-None-Match"] = etag
        try:
            with client.stream("GET", url, headers=headers) as response:
                if response.status_code == 304 and etag:
                    return None, etag
                response.raise_for_status()
                content = bytearray()
                for chunk in response.iter_bytes():
                    content.extend(chunk)
                    if len(content) > FILE_LIMIT:
                        raise SessionError(413, "VALIDATION_FAILED", "附件超过平台上传限制")
                if not content:
                    raise _source_failure("ATTACHMENT_DOWNLOAD_FAILED", "附件来源返回空文件")
                return bytes(content), response.headers.get("etag", "")
        except httpx.HTTPError:
            raise _source_failure("ATTACHMENT_DOWNLOAD_FAILED", "下载附件原件失败") from None

    @staticmethod
    def _receipt(source, target, current, *, unchanged, withdrawn=False, reconciled=False, existing_document=False):
        receipt = {
            "kind": source.kind,
            "resourceId": target,
            "sourceId": current.get("id", ""),
            "fileId": current["file_id"],
            "documentId": current["document_id"],
            "jobId": current["job_id"],
            "sourceVersion": current["source_version"],
            "unchanged": unchanged,
            "withdrawn": withdrawn,
        }
        if reconciled:
            receipt["reconciled"] = True
        if existing_document:
            receipt["existingDocument"] = True
        return receipt

    def _check_target(self, db, actor, kind, project_id, target, allowed):
        row = directory_row(db, target)
        require(db, row, actor, target, "EDIT")
        if row["resource_type"] != "KNOWLEDGE" or not row["published_revision_id"]:
            raise SessionError(409, "RESOURCE_NOT_PUBLISHED", "附件目标必须是已发布的知识库")
        config = snapshots(db, [row["draft_id"]])[row["draft_id"]]["config"]
        if kind == "PROJECT" and (
            config.get("policyType") != "INVESTMENT_PROJECT_V1" or config.get("projectId") != project_id
        ):
            raise SessionError(403, "PROJECT_PERMISSION_DENIED", "附件项目与目标知识库策略不一致")
        if kind != "PROJECT" and config.get("policyType") == "INVESTMENT_PROJECT_V1":
            raise SessionError(403, "PROJECT_PERMISSION_DENIED", "非项目附件不可写入项目知识库")
        validate_knowledge_policy_access(
            db, actor, config, project_scope=allowed, project_authorizer=self.project_authorizer
        )
        return row, config

    def _is_full_rebuild(self, actor, kind, request, scheduled) -> bool:
        return (
            not scheduled
            and bool(actor.get("platformAdmin"))
            and bool(request.get("rebuild"))
            and request.get("limitPerKind") is None
            and (kind != "MIMS" or (not request.get("incremental") and not str(request.get("mimsFrom") or "").strip()))
        )

    def _prepare_target(self, actor, kind, project_id, target, request, allowed, scheduled) -> bool:
        """校验目标库、检测 Embedding 模型换版重建保护，并在全量重建时更新/重发布目标库冻结版本。"""
        full_rebuild = self._is_full_rebuild(actor, kind, request, scheduled)
        req_emb = str(request.get("embeddingModelId") or "").strip()
        req_vis = str(request.get("visionModelId") or "").strip() if kind == "MIMS" else ""

        with self.engine.connect() as db:
            row, draft_cfg = self._check_target(db, actor, kind, project_id, target, allowed)
            pub_snap = snapshots(db, [row["published_revision_id"]])[row["published_revision_id"]]
            pub_cfg = dict(pub_snap.get("config") or {})
            pinned = dict(pub_snap.get("bindingVersions") or {})
            effective_emb = req_emb or str(draft_cfg.get("embeddingModelId") or pub_cfg.get("embeddingModelId") or "").strip()
            effective_vis = req_vis or (
                str(draft_cfg.get("visionModelId") or pub_cfg.get("visionModelId") or "").strip() if kind == "MIMS" else ""
            )

            emb_latest_ver = 0
            if effective_emb:
                emb_row = directory_row(db, effective_emb)
                if not emb_row or emb_row["resource_type"] != "MODEL" or not emb_row.get("published_revision_id"):
                    raise SessionError(400, "VALIDATION_FAILED", "Embedding 模型资源须已发布")
                emb_latest_ver = int(emb_row.get("published_version") or 0)

            vis_latest_ver = 0
            if effective_vis:
                vis_row = directory_row(db, effective_vis)
                if not vis_row or vis_row["resource_type"] != "MODEL" or not vis_row.get("published_revision_id"):
                    raise SessionError(400, "VALIDATION_FAILED", "Vision 模型资源须已发布")
                vis_latest_ver = int(vis_row.get("published_version") or 0)

            doc_count = int(
                db.execute(
                    text(
                        "SELECT COUNT(*) FROM newplatform.kb_document WHERE knowledge_resource_id=:rid AND status_cd='VALID'"
                    ),
                    {"rid": target},
                ).scalar_one()
            )
            gen_mismatch = False
            if doc_count > 0 and effective_emb:
                gen_mismatch = bool(
                    db.execute(
                        text(
                            """
                            SELECT EXISTS (
                                SELECT 1 FROM newplatform.kb_document d
                                JOIN newplatform.kb_index_generation g ON g.id = d.active_generation_id
                                WHERE d.knowledge_resource_id = :rid AND d.status_cd = 'VALID'
                                  AND d.current_index_active = TRUE AND g.status_cd = 'VALID'
                                  AND (COALESCE(g.embedding_model_id, '') <> :emb
                                       OR COALESCE(g.embedding_model_version, -1) <> :ver)
                            )
                            """
                        ),
                        {"rid": target, "emb": effective_emb, "ver": emb_latest_ver},
                    ).scalar_one()
                )

            pinned_emb_ver = int(pinned.get(effective_emb) or 0) if effective_emb else 0
            embedding_changed = bool(
                effective_emb
                and (
                    effective_emb != str(pub_cfg.get("embeddingModelId") or "").strip()
                    or (pinned_emb_ver > 0 and pinned_emb_ver != emb_latest_ver)
                    or gen_mismatch
                )
            )
            pinned_vis_ver = int(pinned.get(effective_vis) or 0) if effective_vis else 0
            vision_changed = bool(
                effective_vis
                and (
                    effective_vis != str(pub_cfg.get("visionModelId") or "").strip()
                    or (pinned_vis_ver > 0 and pinned_vis_ver != vis_latest_ver)
                )
            )

            if embedding_changed and doc_count > 0 and not full_rebuild:
                raise SessionError(
                    409,
                    "ATTACHMENT_EMBEDDING_REBUILD_REQUIRED",
                    f"目标知识库 {target} 的Embedding绑定或冻结版本已变化；已有文档保持原模型和索引。"
                    "请由平台管理员通过显式迁移入口设置 rebuild:true，移除 limitPerKind；"
                    "MIMS还须移除 mimsFrom 并设置 incremental:false，执行该库全量重建",
                )

            need_update = bool(
                (req_emb and req_emb != str(draft_cfg.get("embeddingModelId") or "").strip())
                or (req_vis and req_vis != str(draft_cfg.get("visionModelId") or "").strip())
            )
            need_publish = need_update or embedding_changed or vision_changed
            record_version = int(row.get("row_version") or 1)

        # 显式全量重建且模型变化时，先更新并重新发布目标知识库以冻结新模型版本
        if need_update:
            updated_cfg = dict(draft_cfg)
            if req_emb:
                updated_cfg["embeddingModelId"] = req_emb
            if req_vis:
                updated_cfg["visionModelId"] = req_vis
            updated = resource_write(
                self.engine,
                actor,
                "update",
                {"config": updated_cfg, "recordVersion": record_version},
                target,
                project_authorizer=self.project_authorizer,
            )
            record_version = int(updated.get("recordVersion") or record_version + 1)
        if need_publish:
            resource_write(
                self.engine,
                actor,
                "publish",
                {"recordVersion": record_version},
                target,
                project_authorizer=self.project_authorizer,
            )
        return full_rebuild

    def _is_retired_global(self, db, resource_id: str, document_id: str, source_version: int) -> bool:
        return bool(
            db.execute(
                text(
                    """
                    SELECT EXISTS (
                        SELECT 1 FROM newplatform.kb_attachment_source_version sv
                        WHERE sv.knowledge_resource_id = :rid AND sv.document_id = :did
                          AND sv.source_version = :ver AND sv.source_kind = 'GLOBAL'
                    ) AND NOT EXISTS (
                        SELECT 1 FROM newplatform.kb_attachment_source_version sv
                        JOIN newplatform.kb_attachment_source s
                          ON s.id = sv.source_id AND s.current_revision = sv.revision AND s.active = TRUE
                        WHERE sv.knowledge_resource_id = :rid AND sv.document_id = :did
                          AND sv.source_version = :ver AND sv.source_kind = 'GLOBAL'
                    )
                    """
                ),
                {"rid": resource_id, "did": document_id, "ver": source_version},
            ).scalar_one()
        )

    def _follow_document(self, actor, target: str, current: dict[str, Any], *, rebuild: bool, repair: bool, allowed):
        """对齐 AttachmentLedger.follow：处理失败重试、显式重建与索引不完整恢复，不递增 source_version。"""
        with self.engine.connect() as db:
            doc = current_document(db, current["document_id"])
            if (
                doc is None
                or str(doc["knowledge_resource_id"]) != target
                or int(doc["source_version"] or 0) != int(current["source_version"] or 0)
                or str(doc["file_id"]) != str(current["file_id"])
            ):
                raise SessionError(409, "ATTACHMENT_DOCUMENT_MISSING", "附件目标文档或版本缺失，须重新登记原件")
            status = str(doc["document_status"] or "")
            job_id = str(doc["latest_job_id"] or "")
            has_active_gen = bool(doc.get("current_index_active") and doc.get("active_generation_id"))
            job_status = (
                db.execute(
                    text("SELECT job_status FROM newplatform.kb_job WHERE id=:id AND status_cd='VALID'"),
                    {"id": job_id},
                ).scalar_one_or_none()
                if job_id
                else None
            )

        need_retry = False
        if repair and status not in ("QUEUED", "RUNNING"):
            meta_incomplete = status == "INDEXED" and (not has_active_gen or job_status != "SUCCEEDED")
            vector_incomplete = (
                status == "INDEXED"
                and not meta_incomplete
                and not rebuild
                and self.index_audit is not None
                and self.index_audit.incomplete(target, current["document_id"], int(current["source_version"]))
            )
            if status in ("FAILED", "INTERRUPTED") or rebuild or meta_incomplete or vector_incomplete:
                need_retry = True

        if need_retry:
            retried = retry_job(
                self.engine,
                actor,
                resource=target,
                document=current["document_id"],
                project_authorizer=self.project_authorizer,
                project_scope=allowed,
            )
            new_job = str(retried["id"])
            with self.engine.begin() as db:
                db.execute(
                    text(
                        """
                        UPDATE newplatform.kb_attachment_source_version
                        SET job_id = :job
                        WHERE knowledge_resource_id = :rid AND document_id = :did AND source_version = :ver
                        """
                    ),
                    {
                        "job": new_job,
                        "rid": target,
                        "did": current["document_id"],
                        "ver": int(current["source_version"]),
                    },
                )
            return {**current, "job_id": new_job}, False

        if job_id and job_id != current.get("job_id"):
            with self.engine.begin() as db:
                db.execute(
                    text(
                        """
                        UPDATE newplatform.kb_attachment_source_version
                        SET job_id = :job
                        WHERE knowledge_resource_id = :rid AND document_id = :did AND source_version = :ver
                        """
                    ),
                    {
                        "job": job_id,
                        "rid": target,
                        "did": current["document_id"],
                        "ver": int(current["source_version"]),
                    },
                )
            return {**current, "job_id": job_id}, True
        return current, True

    def _withdraw_source_row(self, db, actor, target: str, source_row: dict[str, Any]) -> dict[str, Any]:
        db.execute(
            text("UPDATE newplatform.kb_attachment_source SET active=FALSE,updated_at=now() WHERE id=:id"),
            {"id": source_row["id"]},
        )
        previous = current_document(db, source_row["document_id"])
        shared = db.execute(
            text(
                """SELECT EXISTS(SELECT 1 FROM newplatform.kb_attachment_source s
                JOIN newplatform.kb_attachment_source_version v ON (v.source_id,v.revision)=(s.id,s.current_revision)
                WHERE s.active AND v.document_id=:id)"""
            ),
            {"id": source_row["document_id"]},
        ).scalar_one()
        updated = dict(source_row)
        if previous and not shared:
            identifier = source_row["document_id"]
            lock(db, "knowledge-document:" + identifier)
            job = str(uuid4())
            enqueue_job(
                db,
                {
                    "id": identifier,
                    "resource": target,
                    "job": job,
                    "owner": actor["userId"],
                    "file": previous["file_id"],
                    "created": datetime.now(timezone.utc).isoformat().replace("+00:00", "Z"),
                },
                "DELETE_INDEX",
                {"indexes": cleanup_references(db, identifier)},
            )
            retire_document(db, identifier)
            updated["job_id"] = job
        return updated

    def _ensure_original_file(self, actor, target: str, source: Source, content: bytes, digest: str) -> dict[str, Any]:
        """对齐 AttachmentLedger + FileService.persistMigration：短锁预留 original，事务外写原件（支持 S3/DB）。"""
        size = len(content)
        with self.engine.begin() as db:
            lock(db, f"attachment-original:{target}:{digest}:{size}")
            original = db.execute(
                text(
                    """SELECT id, file_id, document_id FROM newplatform.kb_attachment_original
                    WHERE knowledge_resource_id=:resource AND sha256=:digest AND size_bytes=:size"""
                ),
                {"resource": target, "digest": digest, "size": size},
            ).mappings().one_or_none()
            if original is None:
                original = {"id": str(uuid4()), "file_id": str(uuid4()), "document_id": None}
                db.execute(
                    text(
                        """INSERT INTO newplatform.kb_attachment_original
                        (id,knowledge_resource_id,sha256,size_bytes,file_id)
                        VALUES (:id,:resource,:digest,:size,:file_id)"""
                    ),
                    {**original, "resource": target, "digest": digest, "size": size},
                )
            else:
                original = dict(original)

        mime_type = _detect_mime(source.name, content)
        persist_migration_file(
            self.engine,
            actor,
            original["file_id"],
            source.name,
            mime_type,
            content,
            file_storage=self._storage(),
        )
        return original

    def _save(self, actor, source, target, content, etag, allowed, scheduled, *, rebuild=False):
        if source.withdrawn:
            with self.engine.begin() as db:
                lock(db, "resource:" + target)
                self._check_target(db, actor, source.kind, source.project, target, allowed)
                current = self._current(db, target, source)
                if not current or not current["active"]:
                    return None
                updated = self._withdraw_source_row(db, actor, target, dict(current))
                return self._receipt(source, target, updated, unchanged=False, withdrawn=True)

        if content is None:
            with self.engine.connect() as db:
                current = self._current(db, target, source)
                if not current or not current["active"]:
                    raise _source_failure("ATTACHMENT_DOWNLOAD_FAILED", "未找到可用于条件下载的原件")
                file_row = load_file_record(db, current["file_id"])
                if file_row is None:
                    raise SessionError(409, "ATTACHMENT_DOWNLOAD_REQUIRED", "附件原件缺失，须无条件下载")
                file_snapshot = dict(file_row)
                if file_snapshot["storage_backend"] != "s3":
                    read_file_bytes(db, file_snapshot, file_storage=self._storage())
            if file_snapshot["storage_backend"] == "s3":
                read_file_bytes(None, file_snapshot, file_storage=self._storage())
            followed, unchanged = self._follow_document(
                actor, target, dict(current), rebuild=rebuild, repair=(not scheduled), allowed=allowed
            )
            return self._receipt(source, target, followed, unchanged=unchanged)

        digest = sha256(content).hexdigest()
        # 先检查同来源同内容是否已登记；若是则直接续办（含失败恢复/显式重建/索引对账），不新建版本
        with self.engine.begin() as db:
            lock(db, "resource:" + target)
            self._check_target(db, actor, source.kind, source.project, target, allowed)
            current = self._current(db, target, source)
            if current and current["active"] and digest == current["sha256"] and len(content) == current["size_bytes"]:
                db.execute(
                    text(
                        """UPDATE newplatform.kb_attachment_source_version
                        SET etag=:etag,source_updated_at=:marker WHERE source_id=:id AND revision=:revision"""
                    ),
                    {"etag": etag, "marker": source.updated, "id": current["id"], "revision": current["revision"]},
                )
                same_current = dict(current)
            else:
                same_current = None

        if same_current is not None:
            followed, unchanged = self._follow_document(
                actor, target, same_current, rebuild=rebuild, repair=(not scheduled), allowed=allowed
            )
            return self._receipt(source, target, followed, unchanged=unchanged)

        # 新内容或新来源：事务外先持久化原件（S3 条件创建 / 数据库正文）
        original = self._ensure_original_file(actor, target, source, content, digest)

        with self.engine.begin() as db:
            lock(db, "resource:" + target)
            self._check_target(db, actor, source.kind, source.project, target, allowed)
            current = self._current(db, target, source)
            # 锁内重读 original.document_id，防止并发刚建同内容全局文档
            orig_row = db.execute(
                text(
                    """SELECT id,file_id,document_id FROM newplatform.kb_attachment_original
                    WHERE knowledge_resource_id=:resource AND sha256=:digest AND size_bytes=:size"""
                ),
                {"resource": target, "digest": digest, "size": len(content)},
            ).mappings().one()
            original = dict(orig_row)

            shared_doc = (
                current_document(db, original["document_id"])
                if source.kind == "GLOBAL" and original["document_id"]
                else None
            )
            reused_existing_doc = False
            if shared_doc and shared_doc["file_id"] == original["file_id"]:
                document, version, job = shared_doc["id"], shared_doc["source_version"], shared_doc["latest_job_id"]
                reused_existing_doc = True
            else:
                previous = current_document(db, current["document_id"]) if current and current["active"] else None
                if previous and source.kind == "GLOBAL":
                    shared = db.execute(
                        text(
                            """SELECT EXISTS(SELECT 1 FROM newplatform.kb_attachment_source s
                            JOIN newplatform.kb_attachment_source_version v ON (v.source_id,v.revision)=(s.id,s.current_revision)
                            WHERE s.active AND v.document_id=:id AND s.id<>:source)"""
                        ),
                        {"id": previous["id"], "source": current["id"]},
                    ).scalar_one()
                    if shared:
                        previous = None
                if previous and previous["document_status"] in ("QUEUED", "RUNNING"):
                    raise SessionError(409, "CONFLICT", "附件文档已有处理中版本")
                document = previous["id"] if previous else str(uuid4())
                lock(db, "knowledge-document:" + document)
                version, job = (previous["source_version"] + 1 if previous else 1), str(uuid4())
                values = {
                    "id": document,
                    "resource": target,
                    "job": job,
                    "file": original["file_id"],
                    "name": source.name[-240:],
                    "owner": actor["userId"],
                    "version": version,
                    "version_id": f"{document}:{version}",
                    "created": datetime.now(timezone.utc).isoformat().replace("+00:00", "Z"),
                }
                bind_document_version(db, values, previous)
                enqueue_job(db, values, "INDEX", {"scheduledInvestmentIndex": scheduled and source.kind == "PROJECT"})
                if source.kind == "GLOBAL":
                    db.execute(
                        text("UPDATE newplatform.kb_attachment_original SET document_id=:doc WHERE id=:id"),
                        {"doc": document, "id": original["id"]},
                    )

            source_id = current["id"] if current else str(uuid4())
            revision = current["revision"] + 1 if current else 1
            db.execute(
                text(
                    """INSERT INTO newplatform.kb_attachment_source
                    (id, knowledge_resource_id, source_key, source_kind, current_revision)
                    VALUES (:id,:resource,:key,:kind,:revision)
                    ON CONFLICT (id) DO UPDATE SET current_revision=EXCLUDED.current_revision,active=TRUE,updated_at=now()"""
                ),
                {"id": source_id, "resource": target, "key": source.key, "kind": source.kind, "revision": revision},
            )
            params = {
                "id": source_id,
                "revision": revision,
                "resource": target,
                "kind": source.kind,
                "original": original["id"],
                "file_id": original["file_id"],
                "document_id": document,
                "source_version": version,
                "job_id": job,
                "digest": digest,
                "size": len(content),
                "etag": etag,
                "project": source.project,
                "project_name": source.project_name,
                "stage": source.stage,
                "stage_name": PROJECT_STAGES[source.stage] if source.stage is not None else "",
                "node": source.node,
                "external": source.external,
                "path": source.path,
                "category": source.category,
                "filename": source.name[-240:],
                "marker": source.updated,
            }
            db.execute(
                text(
                    """INSERT INTO newplatform.kb_attachment_source_version
                    (source_id,revision,knowledge_resource_id,source_kind,original_id,file_id,document_id,source_version,
                     job_id,sha256,size_bytes,etag,project_id,project_name,stage_code,stage_name,node_name,external_id,
                     source_path,category,file_name,source_updated_at)
                    VALUES (:id,:revision,:resource,:kind,:original,:file_id,:document_id,:source_version,
                            :job_id,:digest,:size,:etag,:project,:project_name,:stage,:stage_name,:node,:external,
                            :path,:category,:filename,:marker)"""
                ),
                params,
            )

        if reused_existing_doc and not scheduled:
            followed, unchanged = self._follow_document(
                actor, target, params, rebuild=rebuild, repair=True, allowed=allowed
            )
            return self._receipt(source, target, followed, unchanged=unchanged)
        return self._receipt(source, target, params, unchanged=False)

    def _rebuild_existing(self, actor, kind: str, project_id: str, target: str, audited_docs: set[tuple[str, int]], allowed, items: list, failures: list):
        """对齐 AttachmentMigrationService.rebuildExisting：覆盖本次清单未返回的现存有效文档。"""
        with self.engine.connect() as db:
            docs = db.execute(
                text(
                    """
                    SELECT d.id, d.name, d.source_version, d.document_status, d.latest_job_id, v.file_id
                    FROM newplatform.kb_document d
                    JOIN newplatform.kb_document_version v ON v.document_id = d.id AND v.source_version = d.source_version
                    WHERE d.knowledge_resource_id = :rid AND d.status_cd = 'VALID'
                    ORDER BY d.created_at, d.id
                    """
                ),
                {"rid": target},
            ).mappings().all()
            pending = [
                dict(d)
                for d in docs
                if (str(d["id"]), int(d["source_version"] or 1)) not in audited_docs
                and not self._is_retired_global(db, target, str(d["id"]), int(d["source_version"] or 1))
            ]

        for doc in pending:
            doc_id = str(doc["id"])
            version = int(doc["source_version"] or 1)
            audited_docs.add((doc_id, version))
            try:
                status = str(doc["document_status"] or "")
                job_id = str(doc["latest_job_id"] or "")
                if status not in ("QUEUED", "RUNNING"):
                    retried = retry_job(
                        self.engine,
                        actor,
                        resource=target,
                        document=doc_id,
                        project_authorizer=self.project_authorizer,
                        project_scope=allowed,
                    )
                    job_id = str(retried["id"])
                    status = "QUEUED"
                with self.engine.begin() as db:
                    db.execute(
                        text(
                            """
                            UPDATE newplatform.kb_attachment_source_version
                            SET job_id = :job
                            WHERE knowledge_resource_id = :rid AND document_id = :did AND source_version = :ver
                            """
                        ),
                        {"job": job_id, "rid": target, "did": doc_id, "ver": version},
                    )
                items.append(
                    {
                        "kind": kind,
                        "resourceId": target,
                        "projectId": project_id,
                        "fileName": str(doc["name"] or ""),
                        "fileId": str(doc["file_id"]),
                        "documentId": doc_id,
                        "sourceVersion": version,
                        "jobId": job_id,
                        "status": status,
                        "unchanged": False,
                        "withdrawn": False,
                        "existingDocument": True,
                    }
                )
            except SessionError as exc:
                failures.append({"kind": kind, "scope": doc_id, "stage": "REBUILD", "reason": exc.code})

    def _reconcile_project_orphans(
        self, actor, project_code: str, target: str, seen_keys: set[str], allowed, items: list
    ) -> None:
        """项目对账：撤回并停用本次完整扫描中已消失的孤立项目来源。"""
        with self.engine.begin() as db:
            lock(db, "resource:" + target)
            self._check_target(db, actor, "PROJECT", project_code, target, allowed)
            active_rows = db.execute(
                text(
                    """
                    SELECT s.id, s.source_key, v.file_id, v.document_id, v.job_id, v.source_version,
                           v.source_path, v.file_name, v.stage_code, v.node_name
                    FROM newplatform.kb_attachment_source s
                    JOIN newplatform.kb_attachment_source_version v
                      ON v.source_id = s.id AND v.revision = s.current_revision
                    WHERE s.knowledge_resource_id = :rid AND s.source_kind = 'PROJECT' AND s.active = TRUE
                    """
                ),
                {"rid": target},
            ).mappings().all()
            for row in active_rows:
                if str(row["source_key"]) in seen_keys:
                    continue
                updated = self._withdraw_source_row(db, actor, target, dict(row))
                orphan_src = Source(
                    "PROJECT",
                    str(row.get("source_path") or ""),
                    str(row.get("file_name") or ""),
                    project=project_code,
                    stage=row.get("stage_code"),
                    node=str(row.get("node_name") or ""),
                    withdrawn=True,
                )
                items.append(
                    self._receipt(orphan_src, target, updated, unchanged=False, withdrawn=True, reconciled=True)
                )

    def collect(self, actor, kind, request, *, scheduled=False):
        self._storage()
        items, failures, skipped, targets, seen = [], [], [], {}, set()
        prepared_targets: dict[str, bool] = {}
        audited_docs: set[tuple[str, int]] = set()
        allowed = None
        limit = request.get("limitPerKind")
        rebuild = bool(request.get("rebuild")) and not scheduled
        reconcile = bool(request.get("reconcile"))
        mims_window = resolve_mims_window(self.engine, request) if kind == "MIMS" else None
        mims_progress = MimsScanProgress() if kind == "MIMS" else None

        def ensure_target(project_key: str) -> str:
            if project_key not in targets:
                targets[project_key] = self._target(kind, project_key)
            target_id = targets[project_key]
            if project_key not in prepared_targets:
                prepared_targets[project_key] = self._prepare_target(
                    actor, kind, project_key, target_id, request, allowed, scheduled
                )
            return target_id

        def accept(sources, *, project_seen_keys: set[str] | None = None):
            for source in sources:
                if limit is not None and len(items) >= limit:
                    break
                if source.key in seen:
                    if project_seen_keys is not None:
                        project_seen_keys.add(source.key)
                    continue
                seen.add(source.key)
                if project_seen_keys is not None:
                    project_seen_keys.add(source.key)
                if mims_progress is not None:
                    mims_progress.observe(source.updated)
                if is_mims_dwg(source.name, source.file_type):
                    skipped.append({"kind": kind, "fileName": source.name, "reason": "DWG 暂无转换能力"})
                    continue
                try:
                    target = ensure_target(source.project)
                    with self.engine.connect() as db:
                        self._check_target(db, actor, source.kind, source.project, target, allowed)
                        current = self._current(db, target, source)
                    if source.withdrawn:
                        content, etag = None, ""
                    else:
                        etag = (
                            current["etag"]
                            if current and current["active"] and current.get("source_path") == source.path
                            else ""
                        )
                        content, etag = self._get_file(client, source, etag)
                    saved = self._save(actor, source, target, content, etag, allowed, scheduled, rebuild=rebuild)
                    if saved is not None:
                        audited_docs.add((str(saved["documentId"]), int(saved["sourceVersion"])))
                        items.append(saved)
                except SessionError as exc:
                    if exc.code == "ATTACHMENT_EMBEDDING_REBUILD_REQUIRED":
                        raise
                    failures.append({"kind": kind, "stage": "INGEST", "reason": exc.code})

        with httpx.Client(timeout=30, trust_env=False, follow_redirects=False) as client:
            if kind == "PROJECT":
                if self.project_client is None or self.project_authorizer is None:
                    raise SessionError(503, "PROJECT_AUTH_UNAVAILABLE", "GIMS 项目授权服务未配置")
                if scheduled:
                    allowed = set(self.project_authorizer.authorize_scheduled_investment().allowed_project_ids)
                else:
                    allowed = set(self.project_authorizer(actor, {})["allowedProjectIds"])
                requested = set(request.get("projectCodes") or [])
                if requested - allowed:
                    raise SessionError(403, "PROJECT_PERMISSION_DENIED", "当前用户没有所请求项目的权限")
                codes = requested or allowed
                for item in self.project_client.get_project_codes(sorted(codes)) if codes else []:
                    if item.code not in codes:
                        continue
                    target_id = ensure_target(item.code)
                    staged_keys: set[tuple[str, str]] = set()
                    project_seen_keys: set[str] = set()
                    stage_failed = False
                    for stage in range(len(PROJECT_STAGES)):
                        if limit is not None and len(items) >= limit:
                            break
                        try:
                            stage_sources = list(self._project(client, item.code, item.name, stage))
                            for src in stage_sources:
                                staged_keys.add((src.node, src.path))
                            accept(stage_sources, project_seen_keys=project_seen_keys)
                        except SessionError as exc:
                            if exc.code == "ATTACHMENT_EMBEDDING_REBUILD_REQUIRED":
                                raise
                            stage_failed = True
                            failures.append({"kind": kind, "stage": "COLLECT", "reason": exc.code})

                    if reconcile and limit is None:
                        # 1) 全阶段清单对账（对齐 GimsAttachmentCollector.java）
                        try:
                            full_sources = list(self._project(client, item.code, item.name, None))
                            all_keys = {(src.node, src.path) for src in full_sources}
                            for missing_key in sorted(all_keys - staged_keys):
                                failures.append(
                                    {
                                        "kind": kind,
                                        "scope": f"{item.code}/RECONCILE",
                                        "stage": "RECONCILE",
                                        "reason": "ATTACHMENT_MISSING_FROM_STAGE",
                                        "message": f"全阶段独有附件，阶段归属待核：{list(missing_key)}",
                                    }
                                )
                            for extra_key in sorted(staged_keys - all_keys):
                                failures.append(
                                    {
                                        "kind": kind,
                                        "scope": f"{item.code}/RECONCILE",
                                        "stage": "RECONCILE",
                                        "reason": "ATTACHMENT_MISSING_FROM_FULL_LIST",
                                        "message": f"五阶段独有附件，需回查全阶段清单：{list(extra_key)}",
                                    }
                                )
                        except SessionError as exc:
                            failures.append(
                                {
                                    "kind": kind,
                                    "scope": f"{item.code}/RECONCILE",
                                    "stage": "RECONCILE",
                                    "reason": exc.code,
                                }
                            )
                        # 2) 五阶段全部成功时，撤回并停用已消失的孤立项目来源
                        if not stage_failed:
                            self._reconcile_project_orphans(
                                actor, item.code, target_id, project_seen_keys, allowed, items
                            )
            elif kind == "GLOBAL":
                ensure_target("")
                for category in GLOBAL_CATEGORIES:
                    if limit is not None and len(items) >= limit:
                        break
                    try:
                        accept(self._global(client, category))
                    except SessionError as exc:
                        if exc.code == "ATTACHMENT_EMBEDDING_REBUILD_REQUIRED":
                            raise
                        failures.append({"kind": kind, "stage": "COLLECT", "reason": exc.code})
            else:
                ensure_target("")
                try:
                    accept(self._mims(client, mims_window.since, mims_progress))
                except SessionError as exc:
                    if exc.code == "ATTACHMENT_EMBEDDING_REBUILD_REQUIRED":
                        raise
                    failures.append({"kind": kind, "stage": "COLLECT", "reason": exc.code})

        # 显式全量重建时，覆盖本次清单未返回的现存有效文档
        for project_key, is_full_rebuild in prepared_targets.items():
            if is_full_rebuild and project_key in targets:
                self._rebuild_existing(
                    actor, kind, project_key, targets[project_key], audited_docs, allowed, items, failures
                )

        if kind == "MIMS" and mims_window is not None and mims_progress is not None:
            advance_mims_cursor(
                self.engine,
                targets.get("", ""),
                mims_window,
                mims_progress,
                limit_per_kind=limit,
                failures=failures,
            )
        return items, failures, skipped, [
            {"kind": kind, "key": key, "resourceId": value} for key, value in targets.items()
        ]
