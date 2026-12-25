"""个人虚拟目录管理、文件增强预览/下载（Range + HTML 水印）与个人长期记忆服务。

对齐 Java 源码：
- PersonalFileCatalog.java & PersonalFileController.java
- FileService.java & KnowledgeController.java（Range / HTML 沙箱动态姓名+北京时间水印，不改写原件）
- MemoryService.java（显式保存/修改/遗忘墓碑清空/关键词与向量召回/本人绝对隔离）
"""

from __future__ import annotations

import codecs
from dataclasses import dataclass
from datetime import datetime, timezone
from hashlib import sha256
import html
import logging
import math
import os
import re
from typing import Any, Callable, Mapping, Sequence
from urllib.parse import quote
from uuid import uuid4
from zoneinfo import ZoneInfo

from fastapi import Response
from sqlalchemy import text

from repository.bootstrap import lock
from repository.package_files import read_content
from service.directory_management import audit
from service.docling_parser import decode_text_bytes
from service.file_storage import load_file_record, read_file_bytes
from service.knowledge_documents import require_file_reader
from service.local_session import SessionError

log = logging.getLogger(__name__)

BEIJING_TZ = ZoneInfo("Asia/Shanghai")
_DRIVE_PREFIX_RE = re.compile(r"^[A-Za-z]:.*")
_ISO_CONTROL_RE = re.compile(r"[\x00-\x1f\x7f-\x9f]")
_META_CHARSET_RE = re.compile(
    rb"<meta\b[^>]*\bcharset\s*=\s*[\"']?\s*([a-zA-Z0-9][a-zA-Z0-9._:-]*)",
    re.IGNORECASE | re.DOTALL,
)
_CONTENT_TYPE_CHARSET_RE = re.compile(r"charset\s*=\s*[\"']?([a-zA-Z0-9._:-]+)", re.IGNORECASE)
_RANGE_RE = re.compile(r"^bytes=(\d*)-(\d*)$")

HTML_PREVIEW_CSP = (
    "sandbox allow-scripts; default-src 'none'; "
    "style-src 'unsafe-inline'; script-src 'unsafe-inline'; "
    "img-src data: blob:; font-src data:; base-uri 'none'; form-action 'none'"
)
DEFAULT_FILE_CSP = "sandbox; default-src 'none'"


def _now_iso() -> str:
    return datetime.now(timezone.utc).isoformat().replace("+00:00", "Z")


def _invalid(message: str) -> SessionError:
    return SessionError(400, "VALIDATION_FAILED", message)


def _invalid_path() -> SessionError:
    return _invalid("只允许不含穿越、绝对路径或控制字符的相对目录和文件名")


def _validate_paging(page: int | None, page_size: int | None) -> tuple[int, int] | None:
    if page is None and page_size is None:
        return None
    p = 1 if page is None else page
    s = 20 if page_size is None else page_size
    if p < 1 or not 1 <= s <= 100 or (p - 1) * s > 2147483647:
        raise _invalid("页码须大于0，每页条数须在1到100之间")
    return p, s


def validate_relative_path(raw: str | None) -> str:
    """校验虚拟目录相对路径，拒绝绝对路径、盘符、穿越与控制字符。"""
    if raw is None or not str(raw).strip():
        return ""
    value = str(raw).replace("\\", "/")
    if len(value) > 2048 or value.startswith("/") or value.endswith("/") or _DRIVE_PREFIX_RE.match(value):
        raise _invalid_path()
    for part in value.split("/"):
        if not part.strip() or part in (".", "..") or len(part) > 240 or _ISO_CONTROL_RE.search(part):
            raise _invalid_path()
    return value


def validate_display_name(raw: str | None) -> str:
    """校验文件显示名：必须为非空单一文件名，不含路径分隔符。"""
    value = validate_relative_path(raw)
    if not value or "/" in value:
        raise _invalid_path()
    return value


def _within(value: str, parent: str) -> bool:
    return value == parent or value.startswith(parent + "/")


def _require_owner(actor: Mapping[str, Any], owner_id: str) -> None:
    if str(actor.get("userId") or "") != str(owner_id or ""):
        raise SessionError(403, "PERMISSION_DENIED", "只能访问或维护本人拥有的个人文件与目录")


# =============================================================================
# HTML 动态姓名 + 北京时间水印（绝不修改原件）与 HTTP Range 切片
# =============================================================================


def _lookup_charset(name: str | None) -> str | None:
    if not name:
        return None
    try:
        return codecs.lookup(name.strip()).name
    except LookupError:
        return None


def detect_html_charset(raw: bytes, mime_type: str = "text/html") -> str:
    """按 BOM > Content-Type charset > 前 4096 字节 <meta charset> > UTF-8 检测编码。"""
    if raw.startswith(b"\xef\xbb\xbf"):
        return "utf-8"
    if raw.startswith(b"\xff\xfe"):
        return "utf-16-le"
    if raw.startswith(b"\xfe\xff"):
        return "utf-16-be"
    ct_match = _CONTENT_TYPE_CHARSET_RE.search(mime_type or "")
    if ct_match:
        found = _lookup_charset(ct_match.group(1))
        if found:
            return found
    head = raw[:4096]
    meta_match = _META_CHARSET_RE.search(head)
    if meta_match:
        found = _lookup_charset(meta_match.group(1).decode("latin-1", errors="ignore"))
        if found:
            return found
    return "utf-8"


def inject_html_watermark(
    raw: bytes,
    actor_display_name: str,
    mime_type: str = "text/html",
    *,
    now: datetime | None = None,
) -> tuple[bytes, str]:
    """在响应副本动态注入访问者姓名与北京时间（Asia/Shanghai）水印，绝不修改存储原件。"""
    charset = detect_html_charset(raw, mime_type)
    document = raw.decode(charset, errors="replace")
    beijing_now = (now or datetime.now(BEIJING_TZ)).astimezone(BEIJING_TZ)
    timestamp = beijing_now.strftime("%Y-%m-%d %H:%M:%S")
    label = html.escape(f"{actor_display_name}  {timestamp}", quote=True)
    watermark = (
        '<style id="newplatform-html-watermark-style">'
        "#newplatform-html-watermark{position:fixed;inset:-30%;display:grid;"
        "grid-template-columns:repeat(8,180px);grid-auto-rows:110px;column-gap:48px;row-gap:32px;align-content:center;"
        "justify-content:center;pointer-events:none;user-select:none;z-index:2147483647;overflow:hidden;"
        "transform:rotate(-28deg);transform-origin:center;}"
        "#newplatform-html-watermark span{color:rgba(95,112,135,.16);pointer-events:none;"
        "font:400 15px/1.4 Arial,sans-serif;letter-spacing:0;white-space:pre-wrap;text-align:center;}"
        '</style><div id="newplatform-html-watermark" aria-hidden="true">'
        + (f"<span>{label}</span>" * 64)
        + "</div>"
    )
    lower = document.lower()
    body_end = lower.rfind("</body>")
    marked = document + watermark if body_end < 0 else document[:body_end] + watermark + document[body_end:]
    encoded = marked.encode(charset, errors="replace")
    base_mime = (mime_type or "text/html").split(";", 1)[0].strip() or "text/html"
    return encoded, f"{base_mime}; charset={charset}"


class RangeNotSatisfiableError(Exception):
    def __init__(self, total_size: int) -> None:
        super().__init__("Requested range not satisfiable")
        self.total_size = total_size


def parse_http_range(range_header: str | None, total_size: int) -> tuple[int, int] | None:
    """解析单段 HTTP Range 请求头（bytes=start-end / bytes=start- / bytes=-suffix）。

    - 未提供 Range 或非 bytes 单位：返回 None（整文件 200）。
    - 合法单段：返回闭区间 (start, end)。
    - 越界或空文件范围请求：抛出 RangeNotSatisfiableError（响应 416）。
    """
    if not range_header or not range_header.strip():
        return None
    spec = range_header.strip()
    if not spec.lower().startswith("bytes="):
        return None
    if "," in spec:
        raise RangeNotSatisfiableError(total_size)
    match = _RANGE_RE.match(spec.lower())
    if not match or total_size <= 0:
        raise RangeNotSatisfiableError(total_size)
    raw_start, raw_end = match.group(1), match.group(2)
    if not raw_start and not raw_end:
        raise RangeNotSatisfiableError(total_size)
    if not raw_start:
        suffix = int(raw_end)
        if suffix <= 0:
            raise RangeNotSatisfiableError(total_size)
        start = max(0, total_size - suffix)
        end = total_size - 1
    else:
        start = int(raw_start)
        if start >= total_size:
            raise RangeNotSatisfiableError(total_size)
        end = total_size - 1 if not raw_end else min(int(raw_end), total_size - 1)
        if start > end:
            raise RangeNotSatisfiableError(total_size)
    return start, end


def _is_html_mime(mime_type: str) -> bool:
    base = (mime_type or "").split(";", 1)[0].strip().lower()
    return base in ("text/html", "application/xhtml+xml")


def _is_binary_preview_mime(mime_type: str) -> bool:
    base = (mime_type or "").split(";", 1)[0].strip().lower()
    return (
        base == "application/pdf"
        or (base.startswith("image/") and "svg" not in base)
        or base.startswith("audio/")
        or base.startswith("video/")
    )


def render_enhanced_file_response(
    engine,
    actor: Mapping[str, Any],
    file_id: str,
    *,
    preview: bool = False,
    range_header: str | None = None,
    parser_fn: Callable[[bytes, str, str], str] | None = None,
    now: datetime | None = None,
    file_loader: Callable[[Any, str], Mapping[str, Any] | None] | None = None,
    content_loader: Callable[[Any, str, str], Any] | None = None,
    project_authorizer: Callable[..., Any] | None = None,
    file_storage: Any = None,
) -> Response:
    """增强版文件下载/预览响应构造：校验权限与完整性，支持数据库/S3 原件、HTTP Range 与 HTML 沙箱动态水印。"""
    action = "FILE_PREVIEW_OPENED" if preview else "FILE_DOWNLOAD_OPENED"
    load_file = file_loader or load_file_record

    try:
        with engine.connect() as db:
            file_row = load_file(db, file_id)
            if file_row is None:
                raise SessionError(404, "NOT_FOUND", "记录不存在或已删除")
            require_file_reader(db, actor, file_row, file_id, project_authorizer=project_authorizer)
            if file_row["storage_backend"] == "s3":
                # 先在连接关闭前完成权限校验，S3 读取在读连接外也同样只用冻结引用
                file_snapshot = dict(file_row)
                raw = None
            else:
                file_snapshot = dict(file_row)
                raw = read_file_bytes(
                    db,
                    file_snapshot,
                    file_storage=file_storage,
                    content_loader=content_loader,
                )
        if raw is None:
            raw = read_file_bytes(None, file_snapshot, file_storage=file_storage)
        mime = str(file_snapshot["mime_type"] or "application/octet-stream")
        display_name = str(file_snapshot.get("display_name") or file_snapshot["name"] or "file")
    except SessionError as exc:
        audit(engine, actor, action, ("FILE", None, None), exc)
        raise

    audit(engine, actor, action, ("FILE", file_id, None), None)

    is_html = _is_html_mime(mime)
    is_html_preview = preview and is_html
    disposition = ("inline" if preview else "attachment") + "; filename*=UTF-8''" + quote(display_name, safe="")
    headers = {
        "X-Content-Type-Options": "nosniff",
        "Content-Security-Policy": HTML_PREVIEW_CSP if is_html_preview else DEFAULT_FILE_CSP,
        "Cache-Control": "private, no-store",
        "Content-Disposition": disposition,
    }

    # 非 HTML 非原生二进制预览格式（如 TXT/MD/CSV/DOCX 等）返回解析纯文本
    if preview and not is_html and not _is_binary_preview_mime(mime):
        if parser_fn is not None:
            extracted = parser_fn(raw, display_name, mime)
        else:
            extracted = decode_text_bytes(raw)
        body_text = extracted if extracted.strip() else "此文件无可解析文字，扫描件或图片需要配置OCR/视觉模型。"
        return Response(content=body_text.encode("utf-8"), media_type="text/plain; charset=utf-8", headers=headers)

    # HTML 下载与预览均动态注入访问者姓名与北京时间水印，绝不修改存储原件
    if is_html:
        marked_bytes, content_type = inject_html_watermark(
            raw, str(actor.get("displayName") or actor.get("userId") or ""), mime, now=now
        )
        headers["Content-Length"] = str(len(marked_bytes))
        return Response(content=marked_bytes, media_type=content_type, headers=headers)

    # 其他二进制/媒体文件支持 HTTP Range（音视频拖动播放与断点续传）
    total = len(raw)
    headers["Accept-Ranges"] = "bytes"
    try:
        byte_range = parse_http_range(range_header, total)
    except RangeNotSatisfiableError:
        return Response(
            content=b"",
            status_code=416,
            headers={**headers, "Content-Range": f"bytes */{total}"},
        )

    if byte_range is not None:
        start, end = byte_range
        sliced = raw[start : end + 1]
        headers["Content-Range"] = f"bytes {start}-{end}/{total}"
        headers["Content-Length"] = str(len(sliced))
        return Response(content=sliced, status_code=206, media_type=mime, headers=headers)

    headers["Content-Length"] = str(total)
    return Response(content=raw, status_code=200, media_type=mime, headers=headers)


# =============================================================================
# 个人虚拟目录与文件生命周期仓储与领域服务
# =============================================================================


class PersonalFileRepository:
    """基于 PostgreSQL file_folder / file_personal_entry / file_object 的个人文件仓储。"""

    def list_folders_by_owner(self, db, owner_id: str) -> list[dict[str, Any]]:
        rows = db.execute(
            text(
                """
                SELECT id, owner_principal_id, parent_folder_id, name
                FROM newplatform.file_folder
                WHERE owner_principal_id = :owner AND status_cd = 'VALID'
                """
            ),
            {"owner": owner_id},
        ).mappings().all()
        by_id = {str(r["id"]): dict(r) for r in rows}
        cache: dict[str, str] = {}

        def build_path(fid: str, stack: set[str]) -> str:
            if fid in cache:
                return cache[fid]
            row = by_id[fid]
            pid = row.get("parent_folder_id")
            if pid and str(pid) in by_id and str(pid) not in stack:
                stack.add(fid)
                full = build_path(str(pid), stack) + "/" + str(row["name"])
            else:
                full = str(row["name"])
            cache[fid] = full
            return full

        out = [
            {
                "id": fid,
                "ownerId": str(row["owner_principal_id"]),
                "parentId": str(row["parent_folder_id"]) if row.get("parent_folder_id") else None,
                "name": str(row["name"]),
                "path": build_path(fid, set()),
            }
            for fid, row in by_id.items()
        ]
        out.sort(key=lambda item: item["path"])
        return out

    def get_folder(self, db, folder_id: str) -> dict[str, Any] | None:
        row = db.execute(
            text(
                """
                SELECT id, owner_principal_id, parent_folder_id, name
                FROM newplatform.file_folder
                WHERE id = :id AND status_cd = 'VALID'
                """
            ),
            {"id": folder_id},
        ).mappings().first()
        if not row:
            return None
        owner_id = str(row["owner_principal_id"])
        for folder in self.list_folders_by_owner(db, owner_id):
            if folder["id"] == folder_id:
                return folder
        return None

    def ensure_folders(self, db, owner_id: str, directory: str) -> str | None:
        if not directory:
            return None
        parent_id: str | None = None
        for part in directory.split("/"):
            existing = db.execute(
                text(
                    """
                    SELECT id FROM newplatform.file_folder
                    WHERE owner_principal_id = :owner
                      AND parent_folder_id IS NOT DISTINCT FROM CAST(:parent AS varchar)
                      AND name = :name AND status_cd = 'VALID'
                    """
                ),
                {"owner": owner_id, "parent": parent_id, "name": part},
            ).scalar()
            if existing is None:
                existing = str(uuid4())
                db.execute(
                    text(
                        """
                        INSERT INTO newplatform.file_folder
                            (id, owner_principal_id, parent_folder_id, name, created_at, updated_at)
                        VALUES (:id, :owner, :parent, :name, now(), now())
                        """
                    ),
                    {"id": existing, "owner": owner_id, "parent": parent_id, "name": part},
                )
            parent_id = str(existing)
        return parent_id

    def move_folder_row(self, db, folder_id: str, new_parent_id: str | None, new_name: str) -> None:
        db.execute(
            text(
                """
                UPDATE newplatform.file_folder
                SET parent_folder_id = :parent, name = :name, row_version = row_version + 1, updated_at = now()
                WHERE id = :id AND status_cd = 'VALID'
                """
            ),
            {"id": folder_id, "parent": new_parent_id, "name": new_name},
        )

    def delete_folder_row(self, db, folder_id: str) -> None:
        db.execute(
            text(
                "UPDATE newplatform.file_folder SET status_cd = 'DELETED', row_version = row_version + 1, updated_at = now() WHERE id = :id"
            ),
            {"id": folder_id},
        )

    def get_file(self, db, file_id: str) -> dict[str, Any] | None:
        row = db.execute(
            text(
                """
                SELECT f.id, f.owner_principal_id, f.name, f.size_bytes, f.mime_type, f.sha256,
                       f.category, f.run_id, f.file_created_at_iso, f.created_at,
                       p.folder_id, p.display_name, p.placement_lifecycle, p.placement_updated_at_iso
                FROM newplatform.file_object f
                LEFT JOIN newplatform.file_personal_entry p
                  ON p.file_id = f.id AND p.owner_principal_id = f.owner_principal_id AND p.status_cd = 'VALID'
                WHERE f.id = :id AND f.status_cd = 'VALID'
                """
            ),
            {"id": file_id},
        ).mappings().first()
        if not row:
            return None
        return dict(row)

    def list_files_by_owner(self, db, owner_id: str) -> list[dict[str, Any]]:
        rows = db.execute(
            text(
                """
                SELECT f.id, f.owner_principal_id, f.name, f.size_bytes, f.mime_type, f.sha256,
                       f.category, f.run_id, f.file_created_at_iso, f.created_at,
                       p.folder_id, p.display_name, p.placement_lifecycle, p.placement_updated_at_iso
                FROM newplatform.file_object f
                LEFT JOIN newplatform.file_personal_entry p
                  ON p.file_id = f.id AND p.owner_principal_id = f.owner_principal_id AND p.status_cd = 'VALID'
                WHERE f.owner_principal_id = :owner AND f.status_cd = 'VALID'
                ORDER BY f.created_at DESC, f.id
                """
            ),
            {"owner": owner_id},
        ).mappings().all()
        return [dict(r) for r in rows]

    def save_personal_entry(
        self,
        db,
        owner_id: str,
        file_id: str,
        folder_id: str | None,
        display_name: str,
        lifecycle: str,
        updated_at: str,
    ) -> None:
        existing = db.execute(
            text(
                """
                SELECT id FROM newplatform.file_personal_entry
                WHERE file_id = :file_id AND owner_principal_id = :owner AND status_cd = 'VALID'
                """
            ),
            {"file_id": file_id, "owner": owner_id},
        ).scalar()
        if existing is not None:
            db.execute(
                text(
                    """
                    UPDATE newplatform.file_personal_entry
                    SET folder_id = :folder_id, display_name = :display_name,
                        placement_lifecycle = :lifecycle, placement_updated_at_iso = :updated_at,
                        row_version = row_version + 1, updated_at = now()
                    WHERE id = :id
                    """
                ),
                {
                    "id": existing,
                    "folder_id": folder_id,
                    "display_name": display_name,
                    "lifecycle": lifecycle,
                    "updated_at": updated_at,
                },
            )
        else:
            db.execute(
                text(
                    """
                    INSERT INTO newplatform.file_personal_entry
                        (id, file_id, owner_principal_id, folder_id, display_name,
                         placement_lifecycle, placement_updated_at_iso, created_at, updated_at)
                    VALUES (:id, :file_id, :owner, :folder_id, :display_name, :lifecycle, :updated_at, now(), now())
                    """
                ),
                {
                    "id": file_id,
                    "file_id": file_id,
                    "owner": owner_id,
                    "folder_id": folder_id,
                    "display_name": display_name,
                    "lifecycle": lifecycle,
                    "updated_at": updated_at,
                },
            )

    def delete_file_object(self, db, file_id: str) -> None:
        db.execute(
            text("UPDATE newplatform.file_object SET status_cd = 'DELETED', row_version = row_version + 1, updated_at = now() WHERE id = :id"),
            {"id": file_id},
        )

    def reference_kinds(self, db, file_row: Mapping[str, Any]) -> list[str]:
        """检测文件是否仍被知识来源、运行附件、智能体头像或运行成果引用。"""
        fid = str(file_row["id"])
        refs: list[str] = []
        kb_ref = db.execute(
            text(
                """
                SELECT 1 FROM newplatform.kb_document_version
                WHERE file_id = :fid AND status_cd = 'VALID'
                LIMIT 1
                """
            ),
            {"fid": fid},
        ).scalar()
        if kb_ref:
            refs.append("KNOWLEDGE_SOURCE")
        run_ref = db.execute(
            text(
                """
                SELECT 1 FROM newplatform.runtime_run_attachment
                WHERE file_id = :fid AND status_cd = 'VALID'
                LIMIT 1
                """
            ),
            {"fid": fid},
        ).scalar()
        if run_ref:
            refs.append("RUN_ATTACHMENT")
        avatar_ref = db.execute(
            text(
                """
                SELECT 1 FROM newplatform.agent_definition
                WHERE avatar_file_id = :fid AND status_cd = 'VALID'
                LIMIT 1
                """
            ),
            {"fid": fid},
        ).scalar()
        if avatar_ref:
            refs.append("AGENT_AVATAR")
        if str(file_row.get("run_id") or "").strip() or str(file_row.get("category") or "") == "ARTIFACT":
            refs.append("ARTIFACT")
        return refs


def _placement_payload(file_id: str, display_name: str, directory: str, lifecycle: str, updated_at: str) -> dict[str, Any]:
    return {
        "id": file_id,
        "displayName": display_name,
        "directoryPath": directory,
        "relativePath": display_name if not directory else f"{directory}/{display_name}",
        "lifecycle": lifecycle,
        "updatedAt": updated_at,
    }


def _folder_public(folder: Mapping[str, Any]) -> dict[str, str]:
    return {"id": str(folder["id"]), "path": str(folder["path"]), "name": str(folder["name"])}


def list_folders(engine, actor: Mapping[str, Any], *, repo: PersonalFileRepository | None = None) -> list[dict[str, str]]:
    active_repo = repo or PersonalFileRepository()
    with engine.connect() as db:
        return [_folder_public(f) for f in active_repo.list_folders_by_owner(db, actor["userId"])]


def create_folder(
    engine,
    actor: Mapping[str, Any],
    path_raw: str | None,
    *,
    repo: PersonalFileRepository | None = None,
) -> dict[str, str]:
    active_repo = repo or PersonalFileRepository()
    try:
        directory = validate_relative_path(path_raw)
        if not directory:
            raise _invalid_path()
        with engine.begin() as db:
            lock(db, "personal-files:" + actor["userId"])
            active_repo.ensure_folders(db, actor["userId"], directory)
            found = next(
                (f for f in active_repo.list_folders_by_owner(db, actor["userId"]) if f["path"] == directory),
                None,
            )
            if found is None:
                raise SessionError(500, "INTERNAL_ERROR", "虚拟目录创建失败")
            result = _folder_public(found)
    except SessionError as exc:
        audit(engine, actor, "FILE_FOLDER_CREATED", ("FILE_FOLDER", None, None), exc)
        raise
    audit(engine, actor, "FILE_FOLDER_CREATED", ("FILE_FOLDER", result["id"], None), None)
    return result


def move_folder(
    engine,
    actor: Mapping[str, Any],
    folder_id: str,
    target_raw: str | None,
    *,
    repo: PersonalFileRepository | None = None,
) -> dict[str, str]:
    active_repo = repo or PersonalFileRepository()
    try:
        target = validate_relative_path(target_raw)
        if not target:
            raise _invalid_path()
        with engine.begin() as db:
            lock(db, "personal-files:" + actor["userId"])
            folder = active_repo.get_folder(db, folder_id)
            if folder is None:
                raise SessionError(404, "NOT_FOUND", "记录不存在或已删除")
            _require_owner(actor, folder["ownerId"])
            old_path = folder["path"]
            if old_path == target:
                result = _folder_public(folder)
            else:
                all_folders = active_repo.list_folders_by_owner(db, actor["userId"])
                if target.startswith(old_path + "/") or any(f["path"] == target for f in all_folders):
                    raise SessionError(409, "CONFLICT", "目标目录已存在或位于自身子目录")
                parent_path = target.rsplit("/", 1)[0] if "/" in target else ""
                new_name = target.rsplit("/", 1)[-1]
                parent_id = active_repo.ensure_folders(db, actor["userId"], parent_path)
                active_repo.move_folder_row(db, folder_id, parent_id, new_name)
                result = {"id": folder_id, "path": target, "name": new_name}
    except SessionError as exc:
        audit(engine, actor, "FILE_FOLDER_MOVED", ("FILE_FOLDER", folder_id, None), exc)
        raise
    audit(engine, actor, "FILE_FOLDER_MOVED", ("FILE_FOLDER", folder_id, None), None)
    return result


def _remove_owned_file_in_tx(db, repo: PersonalFileRepository, actor: Mapping[str, Any], file_id: str) -> dict[str, Any]:
    file_row = repo.get_file(db, file_id)
    if file_row is None:
        raise SessionError(404, "NOT_FOUND", "记录不存在或已删除")
    _require_owner(actor, str(file_row["owner_principal_id"]))
    refs = repo.reference_kinds(db, file_row)
    folders = {f["id"]: f["path"] for f in repo.list_folders_by_owner(db, actor["userId"])}
    display_name = str(file_row.get("display_name") or file_row["name"])
    folder_id = str(file_row["folder_id"]) if file_row.get("folder_id") else None
    lifecycle = str(file_row.get("placement_lifecycle") or "ACTIVE")
    if lifecycle != "DELETED":
        repo.save_personal_entry(db, actor["userId"], file_id, folder_id, display_name, "DELETED", _now_iso())
    if not refs:
        repo.delete_file_object(db, file_id)
    return {
        "deleted": True,
        "lifecycle": "DELETED",
        "retainedForReferences": bool(refs),
        "referenceKinds": refs,
    }


def remove_folder(
    engine,
    actor: Mapping[str, Any],
    folder_id: str,
    *,
    repo: PersonalFileRepository | None = None,
) -> dict[str, Any]:
    active_repo = repo or PersonalFileRepository()
    try:
        with engine.begin() as db:
            lock(db, "personal-files:" + actor["userId"])
            folder = active_repo.get_folder(db, folder_id)
            if folder is None:
                raise SessionError(404, "NOT_FOUND", "记录不存在或已删除")
            _require_owner(actor, folder["ownerId"])
            target_dir = folder["path"]
            owner_folders = active_repo.list_folders_by_owner(db, actor["userId"])
            folder_path_by_id = {f["id"]: f["path"] for f in owner_folders}

            removed = 0
            for frow in active_repo.list_files_by_owner(db, actor["userId"]):
                lifecycle = str(frow.get("placement_lifecycle") or "ACTIVE")
                fid_dir = folder_path_by_id.get(str(frow.get("folder_id") or ""), "")
                if lifecycle != "DELETED" and _within(fid_dir, target_dir):
                    _remove_owned_file_in_tx(db, active_repo, actor, str(frow["id"]))
                    removed += 1

            for child in owner_folders:
                if _within(child["path"], target_dir):
                    active_repo.delete_folder_row(db, child["id"])
            result = {"deleted": True, "removedFiles": removed}
    except SessionError as exc:
        audit(engine, actor, "FILE_FOLDER_REMOVED", ("FILE_FOLDER", folder_id, None), exc)
        raise
    audit(engine, actor, "FILE_FOLDER_REMOVED", ("FILE_FOLDER", folder_id, None), None)
    return result


def list_personal_files(
    engine,
    actor: Mapping[str, Any],
    *,
    page: int | None = None,
    page_size: int | None = None,
    q: str = "",
    status: str = "",
    directory_path: str | None = None,
    repo: PersonalFileRepository | None = None,
) -> Any:
    active_repo = repo or PersonalFileRepository()
    paging = _validate_paging(page, page_size)
    normalized_dir = None if directory_path is None else validate_relative_path(directory_path)
    needle = (q or "").strip().lower()
    want_status = (status or "").strip().upper()

    with engine.connect() as db:
        folder_paths = {f["id"]: f["path"] for f in active_repo.list_folders_by_owner(db, actor["userId"])}
        items: list[dict[str, Any]] = []
        for row in active_repo.list_files_by_owner(db, actor["userId"]):
            lifecycle = str(row.get("placement_lifecycle") or "ACTIVE")
            if want_status:
                if lifecycle != want_status:
                    continue
            elif lifecycle == "DELETED":
                continue

            dir_path = folder_paths.get(str(row.get("folder_id") or ""), "")
            if normalized_dir is not None and dir_path != normalized_dir:
                continue

            display_name = str(row.get("display_name") or row["name"])
            if needle and needle not in f"{display_name} {row['name']} {dir_path}".lower():
                continue

            fid = str(row["id"])
            created_at = str(
                row.get("file_created_at_iso")
                or (row["created_at"].isoformat().replace("+00:00", "Z") if row.get("created_at") else "")
            )
            updated_at = str(row.get("placement_updated_at_iso") or created_at)
            items.append(
                {
                    "id": fid,
                    "name": display_name,
                    "size": int(row["size_bytes"]),
                    "mimeType": str(row["mime_type"]),
                    "sha256": str(row["sha256"]),
                    "runId": str(row.get("run_id") or ""),
                    "category": str(row.get("category") or "UPLOAD"),
                    "createdAt": created_at,
                    "downloadUrl": f"/api/files/{fid}/download",
                    "previewUrl": f"/api/files/{fid}/preview",
                    "displayName": display_name,
                    "directoryPath": dir_path,
                    "relativePath": display_name if not dir_path else f"{dir_path}/{display_name}",
                    "lifecycle": lifecycle,
                    "updatedAt": updated_at,
                    "referenceKinds": active_repo.reference_kinds(db, row),
                }
            )

    if paging is None:
        return items
    p, s = paging
    total = len(items)
    offset = (p - 1) * s
    return {
        "items": items[offset : offset + s],
        "total": total,
        "page": p,
        "pageSize": s,
        "totalPages": (total + s - 1) // s if total else 0,
    }


def update_personal_file(
    engine,
    actor: Mapping[str, Any],
    file_id: str,
    display_name: str | None,
    directory_path: str | None,
    *,
    repo: PersonalFileRepository | None = None,
) -> dict[str, Any]:
    active_repo = repo or PersonalFileRepository()
    try:
        name = validate_display_name(display_name)
        directory = validate_relative_path(directory_path)
        with engine.begin() as db:
            lock(db, "personal-files:" + actor["userId"])
            file_row = active_repo.get_file(db, file_id)
            if file_row is None:
                raise SessionError(404, "NOT_FOUND", "记录不存在或已删除")
            _require_owner(actor, str(file_row["owner_principal_id"]))
            if str(file_row.get("placement_lifecycle") or "ACTIVE") == "DELETED":
                raise SessionError(404, "NO_DATA", "个人文件入口已移除")
            folder_id = active_repo.ensure_folders(db, actor["userId"], directory)
            updated_at = _now_iso()
            active_repo.save_personal_entry(db, actor["userId"], file_id, folder_id, name, "ACTIVE", updated_at)
            result = _placement_payload(file_id, name, directory, "ACTIVE", updated_at)
    except SessionError as exc:
        audit(engine, actor, "FILE_METADATA_UPDATED", ("FILE", file_id, None), exc)
        raise
    audit(engine, actor, "FILE_METADATA_UPDATED", ("FILE", file_id, None), None)
    return result


def remove_personal_file(
    engine,
    actor: Mapping[str, Any],
    file_id: str,
    *,
    repo: PersonalFileRepository | None = None,
) -> dict[str, Any]:
    active_repo = repo or PersonalFileRepository()
    try:
        with engine.begin() as db:
            lock(db, "personal-files:" + actor["userId"])
            result = _remove_owned_file_in_tx(db, active_repo, actor, file_id)
    except SessionError as exc:
        audit(engine, actor, "FILE_REMOVED", ("FILE", file_id, None), exc)
        raise
    audit(engine, actor, "FILE_REMOVED", ("FILE", file_id, None), None)
    return result


# =============================================================================
# 个人长期记忆（读写、遗忘清空墓碑、关键词/向量召回与本人严格隔离）
# =============================================================================


@dataclass(frozen=True)
class MemoryVectorSettings:
    embedding_model_id: str = ""
    embedding_model_version: int = 0
    qdrant_url: str = ""
    qdrant_credential_ref: str = ""

    @classmethod
    def from_env(cls, env: Mapping[str, str] | None = None) -> "MemoryVectorSettings":
        src = os.environ if env is None else env
        return cls(
            embedding_model_id=src.get("NEWPLATFORM_MEMORY_EMBEDDING_MODEL_ID", "").strip(),
            embedding_model_version=int(src.get("NEWPLATFORM_MEMORY_EMBEDDING_MODEL_VERSION", "0") or "0"),
            qdrant_url=src.get("NEWPLATFORM_MEMORY_QDRANT_URL", "").strip().rstrip("/"),
            qdrant_credential_ref=src.get("NEWPLATFORM_MEMORY_QDRANT_CREDENTIAL_REF", "").strip(),
        )

    @property
    def configured(self) -> bool:
        return bool(self.embedding_model_id and self.qdrant_url)

    def vector_config(self) -> dict[str, str]:
        return {
            "qdrantUrl": self.qdrant_url,
            "qdrantCredentialRef": self.qdrant_credential_ref,
        }


class MemoryRepository:
    """基于 PostgreSQL personal_memory / memory_tag / memory_audit / memory_vector_job 的仓储。"""

    def _load_tags(self, db, memory_ids: Sequence[str]) -> dict[str, list[str]]:
        if not memory_ids:
            return {}
        rows = db.execute(
            text(
                """
                SELECT memory_id, tag FROM newplatform.memory_tag
                WHERE memory_id = ANY(:ids) AND status_cd = 'VALID'
                ORDER BY memory_id, ordinal
                """
            ),
            {"ids": list(memory_ids)},
        ).mappings().all()
        grouped: dict[str, list[str]] = {}
        for r in rows:
            grouped.setdefault(str(r["memory_id"]), []).append(str(r["tag"]))
        return grouped

    def _row_to_memory(self, r: Mapping[str, Any], tags: list[str]) -> dict[str, Any]:
        return {
            "id": str(r["id"]),
            "ownerId": str(r["owner_principal_id"]),
            "content": str(r["content"] or ""),
            "tags": tags,
            "contentHash": str(r["content_hash"] or ""),
            "contentRevisionToken": str(r["content_revision_token"] or ""),
            "status": str(r["memory_status"]),
            "indexStatus": str(r["index_status"] or ""),
            "collection": str(r["vector_collection"] or ""),
            "indexDimensions": int(r["vector_dimension"] or 0),
            "indexModelId": str(r["embedding_model_id"] or ""),
            "indexRevisionId": str(r["embedding_revision_id"] or ""),
            "indexModelVersion": int(r["embedding_model_version"] or 0),
            "indexConfig": {
                "qdrantUrl": str(r["vector_endpoint"] or ""),
                "qdrantCredentialRef": str(r["vector_credential_ref"] or ""),
            },
            "createdAt": str(r["memory_created_at_iso"] or ""),
            "updatedAt": str(r["memory_updated_at_iso"] or ""),
        }

    def list_memories(self, db, owner_id: str) -> list[dict[str, Any]]:
        rows = db.execute(
            text(
                """
                SELECT * FROM newplatform.personal_memory
                WHERE owner_principal_id = :owner AND status_cd = 'VALID'
                ORDER BY updated_at DESC, id
                """
            ),
            {"owner": owner_id},
        ).mappings().all()
        tags = self._load_tags(db, [str(r["id"]) for r in rows])
        return [self._row_to_memory(r, tags.get(str(r["id"]), [])) for r in rows]

    def find_memory(self, db, memory_id: str) -> dict[str, Any] | None:
        row = db.execute(
            text("SELECT * FROM newplatform.personal_memory WHERE id = :id AND status_cd = 'VALID'"),
            {"id": memory_id},
        ).mappings().first()
        if not row:
            return None
        tags = self._load_tags(db, [memory_id]).get(memory_id, [])
        return self._row_to_memory(row, tags)

    def save_memory(self, db, memory: Mapping[str, Any]) -> dict[str, Any]:
        mid = str(memory["id"])
        idx_cfg = memory.get("indexConfig") or {}
        db.execute(
            text(
                """
                INSERT INTO newplatform.personal_memory
                    (id, owner_principal_id, content, content_hash, content_revision_token, content_updated_at,
                     memory_status, index_status, vector_collection, vector_dimension, embedding_model_id,
                     embedding_revision_id, embedding_model_version, vector_endpoint, vector_credential_ref,
                     memory_created_at_iso, memory_updated_at_iso, content_updated_at_iso, created_at, updated_at)
                VALUES (:id, :owner, :content, :content_hash, :rev_token, now(),
                        :status, :index_status, :collection, :dim, :model_id, :rev_id, :model_ver,
                        :endpoint, :cred_ref, :created_iso, :updated_iso, :updated_iso, now(), now())
                ON CONFLICT (id) DO UPDATE SET
                    content = EXCLUDED.content,
                    content_hash = EXCLUDED.content_hash,
                    content_revision_token = EXCLUDED.content_revision_token,
                    content_updated_at = now(),
                    memory_status = EXCLUDED.memory_status,
                    index_status = EXCLUDED.index_status,
                    vector_collection = EXCLUDED.vector_collection,
                    vector_dimension = EXCLUDED.vector_dimension,
                    embedding_model_id = EXCLUDED.embedding_model_id,
                    embedding_revision_id = EXCLUDED.embedding_revision_id,
                    embedding_model_version = EXCLUDED.embedding_model_version,
                    vector_endpoint = EXCLUDED.vector_endpoint,
                    vector_credential_ref = EXCLUDED.vector_credential_ref,
                    memory_updated_at_iso = EXCLUDED.memory_updated_at_iso,
                    content_updated_at_iso = EXCLUDED.content_updated_at_iso,
                    row_version = newplatform.personal_memory.row_version + 1,
                    updated_at = now()
                """
            ),
            {
                "id": mid,
                "owner": str(memory["ownerId"]),
                "content": str(memory.get("content") or ""),
                "content_hash": str(memory.get("contentHash") or ""),
                "rev_token": str(memory.get("contentRevisionToken") or ""),
                "status": str(memory.get("status") or "ACTIVE"),
                "index_status": str(memory.get("indexStatus") or ""),
                "collection": str(memory.get("collection") or "") or None,
                "dim": int(memory.get("indexDimensions") or 0) or None,
                "model_id": str(memory.get("indexModelId") or "") or None,
                "rev_id": str(memory.get("indexRevisionId") or "") or None,
                "model_ver": int(memory.get("indexModelVersion") or 0) or None,
                "endpoint": str(idx_cfg.get("qdrantUrl") or "") or None,
                "cred_ref": str(idx_cfg.get("qdrantCredentialRef") or "") or None,
                "created_iso": str(memory.get("createdAt") or _now_iso()),
                "updated_iso": str(memory.get("updatedAt") or _now_iso()),
            },
        )
        db.execute(text("DELETE FROM newplatform.memory_tag WHERE memory_id = :mid"), {"mid": mid})
        for idx, tag in enumerate(memory.get("tags") or []):
            db.execute(
                text(
                    """
                    INSERT INTO newplatform.memory_tag (memory_id, tag, ordinal, created_at, updated_at)
                    VALUES (:mid, :tag, :ord, now(), now())
                    """
                ),
                {"mid": mid, "tag": str(tag), "ord": idx},
            )
        return dict(memory)

    def create_audit(self, db, owner_id: str, memory_id: str, action: str, content_hash: str) -> None:
        now = _now_iso()
        db.execute(
            text(
                """
                INSERT INTO newplatform.memory_audit
                    (id, memory_id, source_memory_id, owner_principal_id, action_code, content_hash,
                     occurred_at, occurred_at_iso, created_at, updated_at)
                VALUES (:id, :mid, :mid, :owner, :action, :hash, now(), :now_iso, now(), now())
                """
            ),
            {"id": str(uuid4()), "mid": memory_id, "owner": owner_id, "action": action, "hash": content_hash, "now_iso": now},
        )

    def save_vector_job(self, db, job: Mapping[str, Any]) -> dict[str, Any]:
        details = job.get("details") or {}
        cfg = job.get("config") or details.get("config") or {}
        db.execute(
            text(
                """
                INSERT INTO newplatform.memory_vector_job
                    (id, memory_id, source_memory_id, owner_principal_id, operation, job_status, attempts,
                     vector_collection, vector_endpoint, vector_credential_ref, embedding_model_id,
                     embedding_revision_id, embedding_model_version, vector_dimension,
                     expected_content_hash, expected_content_revision_token, error_code, error_message,
                     job_created_at_iso, state_updated_at_iso, created_at, updated_at)
                VALUES (:id, :mid, :mid, :owner, :kind, :status, :attempts,
                        :collection, :endpoint, :cred_ref, :model_id, :rev_id, :model_ver, :dim,
                        :exp_hash, :exp_token, :err_code, :err_msg, :created_iso, :updated_iso, now(), now())
                ON CONFLICT (id) DO UPDATE SET
                    job_status = EXCLUDED.job_status,
                    attempts = EXCLUDED.attempts,
                    vector_collection = EXCLUDED.vector_collection,
                    vector_endpoint = EXCLUDED.vector_endpoint,
                    vector_credential_ref = EXCLUDED.vector_credential_ref,
                    embedding_model_id = EXCLUDED.embedding_model_id,
                    embedding_revision_id = EXCLUDED.embedding_revision_id,
                    embedding_model_version = EXCLUDED.embedding_model_version,
                    vector_dimension = EXCLUDED.vector_dimension,
                    error_code = EXCLUDED.error_code,
                    error_message = EXCLUDED.error_message,
                    state_updated_at_iso = EXCLUDED.state_updated_at_iso,
                    row_version = newplatform.memory_vector_job.row_version + 1,
                    updated_at = now()
                """
            ),
            {
                "id": str(job["id"]),
                "mid": str(job["memoryId"]),
                "owner": str(job["ownerId"]),
                "kind": str(job["kind"]),
                "status": str(job["status"]),
                "attempts": int(job.get("attempts") or 0),
                "collection": str(job.get("collection") or details.get("collection") or "") or None,
                "endpoint": str(cfg.get("qdrantUrl") or "") or None,
                "cred_ref": str(cfg.get("qdrantCredentialRef") or "") or None,
                "model_id": str(job.get("indexModelId") or details.get("indexModelId") or "") or None,
                "rev_id": str(job.get("indexRevisionId") or details.get("indexRevisionId") or "") or None,
                "model_ver": int(job.get("indexModelVersion") or details.get("indexModelVersion") or 0) or None,
                "dim": int(job.get("indexDimensions") or details.get("indexDimensions") or 0) or None,
                "exp_hash": str(details.get("contentHash") or "") or None,
                "exp_token": str(details.get("contentUpdatedAt") or "") or None,
                "err_code": str(job.get("errorCode") or "") or None,
                "err_msg": str(job.get("error") or "") or None,
                "created_iso": str(job.get("createdAt") or _now_iso()),
                "updated_iso": str(job.get("updatedAt") or _now_iso()),
            },
        )
        return dict(job)

    def _row_to_job(self, r: Mapping[str, Any]) -> dict[str, Any]:
        return {
            "id": str(r["id"]),
            "memoryId": str(r["source_memory_id"] or r["memory_id"] or ""),
            "ownerId": str(r["owner_principal_id"] or ""),
            "kind": str(r["operation"]),
            "status": str(r["job_status"]),
            "attempts": int(r["attempts"] or 0),
            "collection": str(r["vector_collection"] or ""),
            "errorCode": str(r["error_code"] or ""),
            "error": str(r["error_message"] or ""),
            "createdAt": str(r["job_created_at_iso"] or ""),
            "updatedAt": str(r["state_updated_at_iso"] or r["job_created_at_iso"] or ""),
            "details": {
                "collection": str(r["vector_collection"] or ""),
                "config": {
                    "qdrantUrl": str(r["vector_endpoint"] or ""),
                    "qdrantCredentialRef": str(r["vector_credential_ref"] or ""),
                },
                "contentHash": str(r["expected_content_hash"] or ""),
                "contentUpdatedAt": str(r["expected_content_revision_token"] or ""),
            },
        }

    def list_jobs_by_owner(self, db, owner_id: str) -> list[dict[str, Any]]:
        rows = db.execute(
            text(
                """
                SELECT * FROM newplatform.memory_vector_job
                WHERE owner_principal_id = :owner AND status_cd = 'VALID'
                ORDER BY created_at DESC, id
                """
            ),
            {"owner": owner_id},
        ).mappings().all()
        return [self._row_to_job(r) for r in rows]

    def list_jobs_by_memory(self, db, memory_id: str) -> list[dict[str, Any]]:
        rows = db.execute(
            text(
                """
                SELECT * FROM newplatform.memory_vector_job
                WHERE (memory_id = :mid OR source_memory_id = :mid) AND status_cd = 'VALID'
                ORDER BY created_at, id
                """
            ),
            {"mid": memory_id},
        ).mappings().all()
        return [self._row_to_job(r) for r in rows]


def _public_memory(record: Mapping[str, Any]) -> dict[str, Any]:
    out = dict(record)
    for hidden in ("indexConfig", "collection", "contentRevisionToken", "contentUpdatedAt"):
        out.pop(hidden, None)
    return out


def _public_job(job: Mapping[str, Any]) -> dict[str, Any]:
    out = dict(job)
    out.pop("details", None)
    out.pop("config", None)
    return out


def _memory_hash(content: str) -> str:
    return sha256(content.encode("utf-8")).hexdigest()


def _clean_tags(raw: Any) -> list[str]:
    if raw is None:
        return []
    if not isinstance(raw, list):
        raise _invalid("tags 必须为数组")
    return [str(t).strip() for t in raw if t is not None and str(t).strip()]


def _require_memory_content(body: Mapping[str, Any]) -> str:
    content = body.get("content")
    if not isinstance(content, str) or not content.strip():
        raise _invalid("记忆正文不能为空")
    return content


def _owned_memory(db, repo: MemoryRepository, actor: Mapping[str, Any], memory_id: str) -> dict[str, Any]:
    mem = repo.find_memory(db, memory_id)
    # 管理员也不能跨用户读取或修改他人记忆，统一返回 404 NO_DATA 避免探测他人记忆 ID
    if mem is None or str(mem.get("ownerId") or "") != str(actor.get("userId") or ""):
        raise SessionError(404, "NO_DATA", "记忆不存在")
    return mem


def _enqueue_memory_job(db, repo: MemoryRepository, owner_id: str, memory_id: str, kind: str, details: Mapping[str, Any]) -> dict[str, Any]:
    now = _now_iso()
    job = {
        "id": str(uuid4()),
        "memoryId": memory_id,
        "ownerId": owner_id,
        "kind": kind,
        "status": "QUEUED",
        "attempts": 0,
        "collection": str(details.get("collection") or ""),
        "details": dict(details),
        "createdAt": now,
        "updatedAt": now,
    }
    return repo.save_vector_job(db, job)


def _enqueue_memory_cleanup(db, repo: MemoryRepository, owner_id: str, memory_id: str, indexed: Mapping[str, Any]) -> None:
    collection = str(indexed.get("collection") or "").strip()
    if not collection:
        return
    cfg = indexed.get("config") if "config" in indexed else indexed.get("indexConfig") or {}
    details: dict[str, Any] = {"collection": collection, "config": dict(cfg)}
    for field in ("indexModelId", "indexRevisionId", "indexModelVersion", "indexDimensions"):
        if field in indexed and indexed[field]:
            details[field] = indexed[field]
    _enqueue_memory_job(db, repo, owner_id, memory_id, "MEMORY_DELETE", details)


def _queue_memory_deletions(db, repo: MemoryRepository, memory: Mapping[str, Any]) -> None:
    _enqueue_memory_cleanup(db, repo, memory["ownerId"], memory["id"], memory)
    for job in repo.list_jobs_by_memory(db, memory["id"]):
        if job.get("kind") == "MEMORY_INDEX":
            _enqueue_memory_cleanup(db, repo, memory["ownerId"], memory["id"], job)


def _finish_forgetting(db, repo: MemoryRepository, memory_id: str) -> None:
    mem = repo.find_memory(db, memory_id)
    if mem is None or mem.get("status") != "FORGOTTEN":
        return
    pending = any(j.get("status") != "SUCCEEDED" for j in repo.list_jobs_by_memory(db, memory_id))
    if not pending:
        updated = {**mem, "indexStatus": "DELETED", "updatedAt": _now_iso()}
        repo.save_memory(db, updated)


def list_memories(
    engine,
    actor: Mapping[str, Any],
    *,
    page: int | None = None,
    page_size: int | None = None,
    q: str = "",
    keyword: str = "",
    tag: str = "",
    status: str = "",
    repo: MemoryRepository | None = None,
) -> Any:
    """只列当前本人记忆，默认排除已遗忘项；管理员也不越权查看其他用户记忆。"""
    active_repo = repo or MemoryRepository()
    paging = _validate_paging(page, page_size)
    needle = ((q or "").strip() or (keyword or "").strip()).lower()
    want_tag = (tag or "").strip()
    want_status = (status or "").strip().upper() or "ACTIVE"

    with engine.connect() as db:
        rows = active_repo.list_memories(db, actor["userId"])

    items: list[dict[str, Any]] = []
    for row in rows:
        if row.get("status") != want_status:
            continue
        if want_tag and want_tag not in (row.get("tags") or []):
            continue
        if needle:
            haystack = (str(row.get("content") or "") + " " + " ".join(row.get("tags") or [])).lower()
            if needle not in haystack:
                continue
        items.append(_public_memory(row))

    if paging is None:
        return items
    p, s = paging
    total = len(items)
    offset = (p - 1) * s
    return {
        "items": items[offset : offset + s],
        "total": total,
        "page": p,
        "pageSize": s,
        "totalPages": (total + s - 1) // s if total else 0,
    }


def create_memory(
    engine,
    actor: Mapping[str, Any],
    body: Mapping[str, Any],
    *,
    vector_settings: MemoryVectorSettings | None = None,
    repo: MemoryRepository | None = None,
) -> dict[str, Any]:
    """显式保存个人记忆正文与标签；文本持久化与向量入队在同一短事务内提交。"""
    active_repo = repo or MemoryRepository()
    cfg = vector_settings or MemoryVectorSettings.from_env()
    content = _require_memory_content(body)
    tags = _clean_tags(body.get("tags"))
    mid = str(uuid4())
    now = _now_iso()
    content_hash = _memory_hash(content)
    rev_token = str(uuid4())

    with engine.begin() as db:
        lock(db, "memory:" + mid)
        memory = {
            "id": mid,
            "ownerId": actor["userId"],
            "content": content,
            "tags": tags,
            "contentHash": content_hash,
            "contentRevisionToken": rev_token,
            "status": "ACTIVE",
            "indexStatus": "QUEUED" if cfg.configured else "NOT_CONFIGURED",
            "createdAt": now,
            "updatedAt": now,
        }
        saved = active_repo.save_memory(db, memory)
        if cfg.configured:
            _enqueue_memory_job(
                db,
                active_repo,
                actor["userId"],
                mid,
                "MEMORY_INDEX",
                {"contentHash": content_hash, "contentUpdatedAt": rev_token},
            )
    return _public_memory(saved)


def update_memory(
    engine,
    actor: Mapping[str, Any],
    memory_id: str,
    body: Mapping[str, Any],
    *,
    vector_settings: MemoryVectorSettings | None = None,
    repo: MemoryRepository | None = None,
) -> dict[str, Any]:
    """更正个人记忆：写内容摘要审计、入队清理旧向量、生成新 revision token。"""
    active_repo = repo or MemoryRepository()
    cfg = vector_settings or MemoryVectorSettings.from_env()
    content = _require_memory_content(body)
    tags = _clean_tags(body.get("tags"))

    with engine.begin() as db:
        lock(db, "memory:" + memory_id)
        previous = _owned_memory(db, active_repo, actor, memory_id)
        if previous.get("status") != "ACTIVE":
            raise SessionError(404, "NO_DATA", "记忆已遗忘")
        active_repo.create_audit(db, actor["userId"], memory_id, "EDIT", str(previous.get("contentHash") or ""))
        _queue_memory_deletions(db, active_repo, previous)
        content_hash = _memory_hash(content)
        rev_token = str(uuid4())
        updated = {
            "id": memory_id,
            "ownerId": actor["userId"],
            "content": content,
            "tags": tags,
            "contentHash": content_hash,
            "contentRevisionToken": rev_token,
            "status": "ACTIVE",
            "indexStatus": "QUEUED" if cfg.configured else "NOT_CONFIGURED",
            "createdAt": previous.get("createdAt") or _now_iso(),
            "updatedAt": _now_iso(),
        }
        saved = active_repo.save_memory(db, updated)
        if cfg.configured:
            _enqueue_memory_job(
                db,
                active_repo,
                actor["userId"],
                memory_id,
                "MEMORY_INDEX",
                {"contentHash": content_hash, "contentUpdatedAt": rev_token},
            )
    return _public_memory(saved)


def forget_memory(
    engine,
    actor: Mapping[str, Any],
    memory_id: str,
    *,
    repo: MemoryRepository | None = None,
) -> dict[str, bool]:
    """遗忘记忆：立即清空正文和标签，保留内容摘要与不可删除审计墓碑并调度向量清理。"""
    active_repo = repo or MemoryRepository()
    with engine.begin() as db:
        lock(db, "memory:" + memory_id)
        previous = _owned_memory(db, active_repo, actor, memory_id)
        if previous.get("status") == "FORGOTTEN":
            return {"forgotten": True}
        active_repo.create_audit(db, actor["userId"], memory_id, "FORGET", str(previous.get("contentHash") or ""))
        _queue_memory_deletions(db, active_repo, previous)
        tombstone = {
            "id": memory_id,
            "ownerId": actor["userId"],
            "content": "",
            "tags": [],
            "contentHash": str(previous.get("contentHash") or ""),
            "contentRevisionToken": str(uuid4()),
            "status": "FORGOTTEN",
            "indexStatus": "DELETE_PENDING",
            "createdAt": previous.get("createdAt") or _now_iso(),
            "updatedAt": _now_iso(),
        }
        active_repo.save_memory(db, tombstone)
        _finish_forgetting(db, active_repo, memory_id)
    return {"forgotten": True}


def _same_memory_index(current: Mapping[str, Any], snapshot: Mapping[str, Any]) -> bool:
    return (
        current.get("status") == "ACTIVE"
        and current.get("indexStatus") == "INDEXED"
        and current.get("ownerId") == snapshot.get("ownerId")
        and current.get("contentHash") == snapshot.get("contentHash")
        and current.get("contentRevisionToken") == snapshot.get("contentRevisionToken")
        and current.get("collection") == snapshot.get("collection")
        and current.get("indexModelId") == snapshot.get("indexModelId")
        and int(current.get("indexModelVersion") or 0) == int(snapshot.get("indexModelVersion") or 0)
        and int(current.get("indexDimensions") or 0) == int(snapshot.get("indexDimensions") or 0)
    )


def recall_memories(
    engine,
    actor: Mapping[str, Any],
    body: Mapping[str, Any],
    *,
    vector_settings: MemoryVectorSettings | None = None,
    embed_fn: Callable[[str, list[str]], list[list[float]]] | None = None,
    vector_search_fn: Callable[[Mapping[str, Any], str, list[float], str, str, str], Sequence[Mapping[str, Any]]] | None = None,
    repo: MemoryRepository | None = None,
) -> dict[str, Any]:
    """按当前用户隔离召回显式保存记忆；未配置向量时明确标记 KEYWORD，向量召回前复核兼容与正文版本。"""
    active_repo = repo or MemoryRepository()
    cfg = vector_settings or MemoryVectorSettings.from_env()
    query = body.get("query")
    if not isinstance(query, str) or not query.strip():
        raise _invalid("检索内容不能为空")
    raw_top_k = body.get("topK")
    top_k = 5 if raw_top_k is None else raw_top_k
    if isinstance(top_k, bool) or not isinstance(top_k, int) or not 1 <= top_k <= 50:
        raise _invalid("topK 须为 1 至 50 的整数")

    if not cfg.configured:
        needle = query.lower()
        with engine.connect() as db:
            active_rows = [m for m in active_repo.list_memories(db, actor["userId"]) if m.get("status") == "ACTIVE"]
        matched = [_public_memory(m) for m in active_rows if needle in str(m.get("content") or "").lower()][:top_k]
        return {
            "items": matched,
            "mode": "KEYWORD",
            "message": "个人记忆向量未配置，使用按用户隔离的关键词匹配",
        }

    if embed_fn is None or vector_search_fn is None:
        raise SessionError(503, "DEPENDENCY_NOT_CONFIGURED", "个人记忆向量执行器未配置")

    with engine.connect() as db:
        indexed = [
            m
            for m in active_repo.list_memories(db, actor["userId"])
            if m.get("status") == "ACTIVE" and m.get("indexStatus") == "INDEXED"
        ]

    def check_compatible(mem: Mapping[str, Any], dims: int) -> None:
        idx_cfg = mem.get("indexConfig") or {}
        if (
            mem.get("indexModelId") != cfg.embedding_model_id
            or int(mem.get("indexModelVersion") or 0) != cfg.embedding_model_version
            or int(mem.get("indexDimensions") or 0) < 1
            or (dims > 0 and dims != int(mem.get("indexDimensions") or 0))
            or str(idx_cfg.get("qdrantUrl") or "").rstrip("/") != cfg.qdrant_url
        ):
            raise SessionError(409, "MEMORY_REINDEX_REQUIRED", "个人记忆索引配置已变化或缺少版本，请显式更新记忆以重建索引")

    for mem in indexed:
        check_compatible(mem, -1)

    vectors = embed_fn(cfg.embedding_model_id, [query])
    if not vectors or not vectors[0]:
        raise SessionError(502, "DOWNSTREAM_INVALID_RESPONSE", "Embedding 未返回有效查询向量")
    query_vec = [float(v) for v in vectors[0]]

    candidates: list[dict[str, Any]] = []
    for mem in indexed:
        check_compatible(mem, len(query_vec))
        mid = str(mem["id"])
        with engine.connect() as db:
            snap = active_repo.find_memory(db, mid)
        if snap is None or not _same_memory_index(snap, mem):
            continue
        try:
            hits = vector_search_fn(
                snap.get("indexConfig") or {},
                str(snap.get("collection") or ""),
                query_vec,
                actor["userId"],
                mid,
                str(mem.get("contentHash") or ""),
            )
        except SessionError:
            with engine.connect() as db:
                fresh = active_repo.find_memory(db, mid)
            if fresh is not None and _same_memory_index(fresh, mem):
                raise
            continue
        for hit in hits:
            payload = hit.get("payload") if isinstance(hit.get("payload"), Mapping) else {}
            if (
                payload.get("ownerId") != actor["userId"]
                or payload.get("memoryId") != mid
                or payload.get("contentHash") != mem.get("contentHash")
            ):
                continue
            raw_score = hit.get("score")
            if isinstance(raw_score, bool) or not isinstance(raw_score, (int, float)) or not math.isfinite(float(raw_score)):
                raise SessionError(502, "DOWNSTREAM_INVALID_RESPONSE", "记忆向量检索未返回有效分数")
            candidates.append({**mem, "score": float(raw_score)})

    candidates.sort(key=lambda item: float(item["score"]), reverse=True)
    items: list[dict[str, Any]] = []
    with engine.connect() as db:
        for cand in candidates:
            fresh = active_repo.find_memory(db, str(cand["id"]))
            if fresh is None or fresh.get("ownerId") != actor["userId"] or not _same_memory_index(fresh, cand):
                continue
            entry = _public_memory(fresh)
            entry["score"] = cand["score"]
            items.append(entry)
            if len(items) >= top_k:
                break

    return {
        "items": items,
        "mode": "VECTOR",
        "modelId": cfg.embedding_model_id,
        "modelVersion": cfg.embedding_model_version,
        "message": "个人记忆使用真实Embedding和Qdrant召回，返回前复核用户及当前正文版本",
    }


def list_memory_jobs(
    engine,
    actor: Mapping[str, Any],
    *,
    page: int | None = None,
    page_size: int | None = None,
    q: str = "",
    kind: str = "",
    status: str = "",
    repo: MemoryRepository | None = None,
) -> Any:
    """查看本人个人记忆向量任务，隐藏后台凭证引用与正文细节。"""
    active_repo = repo or MemoryRepository()
    paging = _validate_paging(page, page_size)
    needle = (q or "").strip().lower()
    want_kind = (kind or "").strip()
    want_status = (status or "").strip()

    with engine.connect() as db:
        rows = active_repo.list_jobs_by_owner(db, actor["userId"])

    items: list[dict[str, Any]] = []
    for job in rows:
        if want_kind and job.get("kind") != want_kind:
            continue
        if want_status and job.get("status") != want_status:
            continue
        if needle:
            haystack = f"{job.get('id', '')} {job.get('memoryId', '')} {job.get('kind', '')} {job.get('status', '')} {job.get('error', '')}".lower()
            if needle not in haystack:
                continue
        items.append(_public_job(job))

    if paging is None:
        return items
    p, s = paging
    total = len(items)
    offset = (p - 1) * s
    return {
        "items": items[offset : offset + s],
        "total": total,
        "page": p,
        "pageSize": s,
        "totalPages": (total + s - 1) // s if total else 0,
    }


def process_memory_vector_jobs(
    engine,
    owner_id: str,
    *,
    vector_settings: MemoryVectorSettings,
    embed_fn: Callable[[str, list[str]], list[list[float]]] | None = None,
    vector_gateway: Any = None,
    repo: MemoryRepository | None = None,
) -> list[str]:
    """处理个人记忆向量补偿任务（MEMORY_INDEX / MEMORY_DELETE），返回本次处理完成的任务 ID。"""
    active_repo = repo or MemoryRepository()
    processed: list[str] = []
    with engine.connect() as db:
        jobs = [j for j in active_repo.list_jobs_by_owner(db, owner_id) if j.get("status") in ("QUEUED", "FAILED")]

    for job in jobs:
        jid = str(job["id"])
        mid = str(job["memoryId"])
        state = {**job, "status": "RUNNING", "attempts": int(job.get("attempts") or 0) + 1, "updatedAt": _now_iso()}
        with engine.begin() as db:
            active_repo.save_vector_job(db, state)
        try:
            if state["kind"] == "MEMORY_DELETE":
                details = state.get("details") or {}
                if vector_gateway is not None:
                    vector_gateway.delete(details.get("config") or {}, str(details.get("collection") or ""))
            else:
                details = state.get("details") or {}
                expected_hash = str(details.get("contentHash") or "")
                expected_token = str(details.get("contentUpdatedAt") or "")
                with engine.connect() as db:
                    current = active_repo.find_memory(db, mid)
                if (
                    current is None
                    or current.get("ownerId") != owner_id
                    or current.get("status") != "ACTIVE"
                    or not expected_token
                    or current.get("contentHash") != expected_hash
                    or current.get("contentRevisionToken") != expected_token
                ):
                    with engine.begin() as db:
                        _enqueue_memory_cleanup(db, active_repo, owner_id, mid, state)
                else:
                    if embed_fn is None or vector_gateway is None:
                        raise SessionError(503, "DEPENDENCY_NOT_CONFIGURED", "记忆向量索引执行器未配置")
                    vec = embed_fn(vector_settings.embedding_model_id, [str(current["content"])])[0]
                    collection = f"newplatform_memory_{jid.replace('-', '_')}_{state['attempts']}"
                    vector_gateway.create(vector_settings.vector_config(), collection, len(vec))
                    vector_gateway.upsert(
                        vector_settings.vector_config(),
                        collection,
                        [
                            {
                                "id": mid,
                                "vector": vec,
                                "payload": {
                                    "ownerId": owner_id,
                                    "memoryId": mid,
                                    "contentHash": expected_hash,
                                    "documentId": mid,
                                    "sourceVersion": 1,
                                },
                            }
                        ],
                    )
                    with engine.begin() as db:
                        lock(db, "memory:" + mid)
                        fresh = active_repo.find_memory(db, mid)
                        if (
                            fresh is not None
                            and fresh.get("status") == "ACTIVE"
                            and fresh.get("contentHash") == expected_hash
                            and fresh.get("contentRevisionToken") == expected_token
                        ):
                            active_repo.save_memory(
                                db,
                                {
                                    **fresh,
                                    "indexStatus": "INDEXED",
                                    "collection": collection,
                                    "indexConfig": vector_settings.vector_config(),
                                    "indexModelId": vector_settings.embedding_model_id,
                                    "indexModelVersion": vector_settings.embedding_model_version,
                                    "indexDimensions": len(vec),
                                    "updatedAt": _now_iso(),
                                },
                            )
                        else:
                            _enqueue_memory_cleanup(
                                db,
                                active_repo,
                                owner_id,
                                mid,
                                {"collection": collection, "config": vector_settings.vector_config()},
                            )

            with engine.begin() as db:
                active_repo.save_vector_job(
                    db, {**state, "status": "SUCCEEDED", "errorCode": "", "error": "", "updatedAt": _now_iso()}
                )
                _finish_forgetting(db, active_repo, mid)
            processed.append(jid)
        except Exception as exc:
            err_msg = exc.message if isinstance(exc, SessionError) else type(exc).__name__
            with engine.begin() as db:
                active_repo.save_vector_job(
                    db,
                    {**state, "status": "FAILED", "errorCode": "MEMORY_VECTOR_FAILED", "error": err_msg, "updatedAt": _now_iso()},
                )
    return processed
