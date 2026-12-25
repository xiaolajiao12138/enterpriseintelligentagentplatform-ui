"""知识文档解析与 Docling 标准异步客户端（对齐 KnowledgeDocumentParser / DoclingContent / DoclingSettings）。

核心边界：
- 纯文本（TXT/MD/CSV/TSV/JSON/JSONL/XML/YAML/LOG/AsciiDoc）本地解码，支持 UTF-8、带 BOM 的 UTF-16LE/BE 与严格 GB18030，零外部调用。
- 复杂文档通过 Docling 标准异步接口（POST /v1/convert/file/async -> GET /v1/status/poll/{id} -> GET /v1/result/{id}）转换。
- 严防盲目重发：提交未确认（SUBMITTING / UNKNOWN）拒绝再次提交并报 DOCLING_SUBMISSION_UNKNOWN；已有 taskId 时复用原任务续查，基地址变化报 DOCLING_ENDPOINT_CHANGED。
- 每次外部请求前执行独立权限复核 authorize()。
"""

from __future__ import annotations

from dataclasses import dataclass, field
import asyncio
import json
import logging
import os
from pathlib import Path
import re
import socket
import ssl
import threading
import time
from typing import Any, Callable, Mapping
from urllib.parse import quote, urlsplit

import httpx

from service.knowledge_chunking import Segment
from service.local_session import SessionError

log = logging.getLogger(__name__)

POLL_LOG_INTERVAL_SECONDS = 30.0
DEFAULT_CHARACTER_LIMIT = 4_000_000
DEFAULT_MAX_RESPONSE_BYTES = 32 * 1024 * 1024

TEXT_EXTENSIONS = frozenset(
    {"txt", "md", "markdown", "csv", "tsv", "json", "jsonl", "xml", "yaml", "yml", "log", "adoc", "asciidoc"}
)
TEXT_MIME_TYPES = frozenset(
    {
        "text/plain",
        "text/markdown",
        "text/csv",
        "text/tab-separated-values",
        "application/json",
        "application/xml",
        "text/xml",
        "application/yaml",
        "text/yaml",
        "application/x-yaml",
    }
)
_REF_RE = re.compile(r"^#/\w+/\d+$")
_LINE_BREAK_RE = re.compile(r"\r\n|\r|\n|\u0085|\u2028|\u2029")
_TERMINAL_RESET_STATES = frozenset(
    {"RESULT_READ", "failure", "partial_success", "skipped", "DOCLING_TASK_MISSING", "DOCLING_RESULT_MISSING"}
)


def _parse_bool(raw: str | None, default: bool) -> bool:
    if raw is None or not raw.strip():
        return default
    return raw.strip().lower() in ("true", "1", "yes", "on")


def _parse_int(raw: str | None, default: int) -> int:
    if raw is None or not raw.strip():
        return default
    return int(raw.strip())


def _parse_str(raw: str | None, default: str) -> str:
    if raw is None or not raw.strip():
        return default
    return raw.strip()


@dataclass(frozen=True)
class DoclingSettings:
    """Docling 服务连接配置与标准参数；API Key 仅用于请求头，不进入任务快照。"""

    base_url: str = ""
    api_key: str = ""
    request_timeout_seconds: int = 60
    poll_interval_millis: int = 2000
    document_timeout: int = 900
    do_ocr: bool = True
    force_ocr: bool = False
    ocr_preset: str = "auto"
    ocr_lang: tuple[str, ...] = field(default_factory=tuple)
    do_table_structure: bool = True
    table_mode: str = "accurate"

    def __post_init__(self) -> None:
        normalized_url = (self.base_url or "").strip().rstrip("/")
        object.__setattr__(self, "base_url", normalized_url)
        object.__setattr__(self, "api_key", self.api_key or "")
        langs = tuple(item.strip() for item in (self.ocr_lang or ()) if str(item).strip())
        object.__setattr__(self, "ocr_lang", langs)

        if normalized_url:
            uri = urlsplit(normalized_url)
            if (
                uri.scheme not in ("http", "https")
                or not uri.hostname
                or uri.username is not None
                or uri.password is not None
                or uri.query
                or uri.fragment
            ):
                raise ValueError("Docling服务地址必须是无内嵌凭证、查询或片段的HTTP(S)地址")
        if self.request_timeout_seconds < 1 or self.poll_interval_millis < 1 or self.document_timeout < 1:
            raise ValueError("Docling超时和轮询间隔必须大于零")
        if not (self.ocr_preset or "").strip() or self.table_mode not in ("accurate", "fast"):
            raise ValueError("Docling须配置OCR preset及accurate或fast表格模式")

    @classmethod
    def from_env(cls, env: Mapping[str, str] | None = None) -> "DoclingSettings":
        source = os.environ if env is None else env
        raw_langs = source.get("NEWPLATFORM_DOCLING_OCR_LANG", "")
        langs = tuple(item.strip() for item in raw_langs.split(",") if item.strip())
        return cls(
            base_url=source.get("NEWPLATFORM_DOCLING_BASE_URL", ""),
            api_key=source.get("NEWPLATFORM_DOCLING_API_KEY", ""),
            request_timeout_seconds=_parse_int(source.get("NEWPLATFORM_DOCLING_REQUEST_TIMEOUT_SECONDS"), 60),
            poll_interval_millis=_parse_int(source.get("NEWPLATFORM_DOCLING_POLL_INTERVAL_MILLIS"), 2000),
            document_timeout=_parse_int(source.get("NEWPLATFORM_DOCLING_DOCUMENT_TIMEOUT"), 900),
            do_ocr=_parse_bool(source.get("NEWPLATFORM_DOCLING_DO_OCR"), True),
            force_ocr=_parse_bool(source.get("NEWPLATFORM_DOCLING_FORCE_OCR"), False),
            ocr_preset=_parse_str(source.get("NEWPLATFORM_DOCLING_OCR_PRESET"), "auto"),
            ocr_lang=langs,
            do_table_structure=_parse_bool(source.get("NEWPLATFORM_DOCLING_DO_TABLE_STRUCTURE"), True),
            table_mode=_parse_str(source.get("NEWPLATFORM_DOCLING_TABLE_MODE"), "accurate"),
        )

    def options(self, preserve_headings: bool) -> dict[str, Any]:
        """构造 Docling 原生 multipart 转换选项字典。"""
        opts: dict[str, Any] = {
            "to_formats": ["md", "json"],
            "pipeline": "standard",
            "image_export_mode": "placeholder",
            "do_ocr": self.do_ocr,
            "force_ocr": self.force_ocr,
            "ocr_preset": self.ocr_preset,
        }
        if self.ocr_lang:
            opts["ocr_lang"] = list(self.ocr_lang)
        opts.update(
            {
                "do_table_structure": self.do_table_structure,
                "table_mode": self.table_mode,
                "do_pdf_heading_hierarchy": bool(preserve_headings),
                "document_timeout": self.document_timeout,
            }
        )
        return opts


def is_text_document(file_name: str, mime_type: str | None = None) -> bool:
    """按 MIME 或扩展名判定是否直读纯文本；特殊非标准 MIME 不覆盖文本扩展名。"""
    mime = (mime_type or "").split(";", 1)[0].strip().lower()
    if mime in TEXT_MIME_TYPES:
        return True
    name = (file_name or "").strip()
    if "." in name:
        ext = name.rsplit(".", 1)[-1].lower()
        return ext in TEXT_EXTENSIONS
    return False


def decode_text_bytes(raw: bytes, *, character_limit: int = DEFAULT_CHARACTER_LIMIT) -> str:
    """按 UTF-8 / 带 BOM 的 UTF-16LE/BE / 严格 GB18030 解码纯文本并去 BOM。"""
    encoding = "utf-8"
    offset = 0
    if len(raw) >= 2 and raw[0] == 0xFF and raw[1] == 0xFE:
        encoding = "utf-16-le"
        offset = 2
    elif len(raw) >= 2 and raw[0] == 0xFE and raw[1] == 0xFF:
        encoding = "utf-16-be"
        offset = 2
    elif len(raw) >= 3 and raw[0] == 0xEF and raw[1] == 0xBB and raw[2] == 0xBF:
        offset = 3

    payload = raw[offset:]
    try:
        decoded = payload.decode(encoding, errors="strict")
    except UnicodeDecodeError:
        if encoding != "utf-8":
            raise SessionError(422, "DOCUMENT_PARSE_FAILED", "文本编码不合法") from None
        try:
            decoded = payload.decode("gb18030", errors="strict")
        except UnicodeDecodeError:
            raise SessionError(
                422, "DOCUMENT_PARSE_FAILED", "文本须为UTF-8、带BOM的UTF-16或GB18030编码"
            ) from None

    if len(decoded) > character_limit:
        raise SessionError(422, "DOCUMENT_LIMIT_EXCEEDED", "文本正文超过解析字符限制")
    return decoded


def _resolve_json_pointer(document: Mapping[str, Any], ref: str) -> Any:
    if not _REF_RE.match(ref):
        raise SessionError(502, "DOCLING_INVALID_RESPONSE", "Docling文档节点引用不合法")
    _, group, raw_idx = ref.split("/", 2)
    container = document.get(group)
    idx = int(raw_idx)
    if not isinstance(container, list) or not 0 <= idx < len(container):
        raise SessionError(502, "DOCLING_INVALID_RESPONSE", "Docling文档节点引用不存在")
    target = container[idx]
    if not isinstance(target, Mapping):
        raise SessionError(502, "DOCLING_INVALID_RESPONSE", "Docling文档节点引用不存在")
    return target


def _extract_page(item: Mapping[str, Any]) -> int | None:
    prov = item.get("prov")
    if not isinstance(prov, list):
        return None
    pages: set[int] = set()
    for src in prov:
        if not isinstance(src, Mapping):
            continue
        page_no = src.get("page_no")
        if not isinstance(page_no, bool) and isinstance(page_no, int) and page_no > 0:
            pages.add(page_no)
    return next(iter(pages)) if len(pages) == 1 else None


def _render_table(document: Mapping[str, Any], data: Mapping[str, Any], limit: int) -> str:
    rows = data.get("num_rows", 0)
    cols = data.get("num_cols", 0)
    if isinstance(rows, bool) or isinstance(cols, bool) or not isinstance(rows, int) or not isinstance(cols, int):
        raise SessionError(502, "DOCLING_INVALID_RESPONSE", "Docling表格尺寸不合法或超过正文限制")
    if rows == 0 or cols == 0:
        return ""
    if rows < 0 or cols < 0 or rows * cols > limit:
        raise SessionError(502, "DOCLING_INVALID_RESPONSE", "Docling表格尺寸不合法或超过正文限制")

    grid: list[list[str]] = [[""] * cols for _ in range(rows)]
    cells = data.get("table_cells") or []
    if not isinstance(cells, list):
        raise SessionError(502, "DOCLING_INVALID_RESPONSE", "Docling表格单元格数据不合法")
    for cell in cells:
        if not isinstance(cell, Mapping):
            continue
        row = cell.get("start_row_offset_idx", -1)
        col = cell.get("start_col_offset_idx", -1)
        if (
            isinstance(row, bool)
            or isinstance(col, bool)
            or not isinstance(row, int)
            or not isinstance(col, int)
            or not (0 <= row < rows and 0 <= col < cols)
        ):
            raise SessionError(502, "DOCLING_INVALID_RESPONSE", "Docling表格单元格位置不合法")
        cell_text = str(cell.get("text") or "")
        ref_obj = cell.get("ref")
        if not cell_text and isinstance(ref_obj, Mapping) and "$ref" in ref_obj:
            ref = str(ref_obj.get("$ref") or "")
            if not _REF_RE.match(ref):
                raise SessionError(502, "DOCLING_INVALID_RESPONSE", "Docling表格文本引用不合法")
            target = _resolve_json_pointer(document, ref)
            cell_text = str(target.get("text") or "")
        grid[row][col] = _LINE_BREAK_RE.sub("<br>", cell_text.replace("|", "\\|"))

    lines: list[str] = []
    total_len = 0
    for r in range(rows):
        row_line = "|" + "".join(f" {grid[r][c]} |" for c in range(cols)) + "\n"
        lines.append(row_line)
        total_len += len(row_line)
        if r == 0:
            sep_line = "| --- " * cols + "|\n"
            lines.append(sep_line)
            total_len += len(sep_line)
        if total_len > limit:
            raise SessionError(422, "DOCUMENT_LIMIT_EXCEEDED", "表格正文超过解析字符限制")
    return "".join(lines).rstrip()


def extract_docling_content(
    exported: Mapping[str, Any],
    *,
    limit: int = DEFAULT_CHARACTER_LIMIT,
    headings: bool = False,
) -> list[Segment]:
    """按 Docling JSON 文档树阅读顺序提取段落、标题、列表与表格；结构化正文为空时回退 md_content。"""
    doc = exported.get("json_content")
    if not isinstance(doc, Mapping):
        doc = {}

    segments: list[Segment] = []
    current_parts: list[str] = []
    current_page: int | None = None
    total_chars = 0

    def flush() -> None:
        nonlocal current_parts
        if not current_parts:
            return
        location = f"docling:section:{len(segments) + 1}" if current_page is None else f"page:{current_page}"
        segments.append(Segment(page=current_page, location=location, text="\n\n".join(current_parts)))
        current_parts = []

    def append(page: int | None, text: str) -> None:
        nonlocal current_page, total_chars
        if not text or not text.strip():
            return
        if current_parts and current_page != page:
            flush()
        added = len(text) + (2 if current_parts else 0)
        if total_chars + added > limit:
            raise SessionError(422, "DOCUMENT_LIMIT_EXCEEDED", "文档正文超过解析字符限制")
        total_chars += added
        current_page = page
        current_parts.append(text)

    body = doc.get("body")
    pending: list[Any] = [body] if isinstance(body, Mapping) else []
    visited: set[str] = set()

    while pending:
        item = pending.pop()
        if not isinstance(item, Mapping):
            continue
        if "$ref" in item:
            ref = str(item.get("$ref") or "")
            if not _REF_RE.match(ref):
                raise SessionError(502, "DOCLING_INVALID_RESPONSE", "Docling文档节点引用不合法")
            if ref in visited:
                continue
            visited.add(ref)
            item = _resolve_json_pointer(doc, ref)

        label = str(item.get("label") or "")
        if label == "table":
            table_data = item.get("data")
            if isinstance(table_data, Mapping):
                append(_extract_page(item), _render_table(doc, table_data, limit))
        elif item.get("text") is not None:
            text_val = str(item.get("text"))
            if headings and label in ("section_header", "title"):
                raw_level = item.get("level", 1)
                level = raw_level if isinstance(raw_level, int) and not isinstance(raw_level, bool) else 1
                level = max(1, min(6, level))
                text_val = "#" * level + " " + text_val
            elif label == "list_item":
                marker = str(item.get("marker") or "")
                if marker.strip():
                    text_val = f"{marker} {text_val}"
            append(_extract_page(item), text_val)

        children = item.get("children")
        if isinstance(children, list):
            for child in reversed(children):
                pending.append(child)
        captions = item.get("captions")
        if isinstance(captions, list):
            for caption in reversed(captions):
                pending.append(caption)

    flush()

    md_content = exported.get("md_content")
    if not segments and isinstance(md_content, str) and md_content.strip():
        append(None, md_content)
        flush()

    return segments


class _QueryFailure(SessionError):
    """查询状态或取结果的瞬时故障，仅重试原任务不重发文件。"""

    def __init__(self, message: str, reason: str):
        super().__init__(502, "DOCLING_QUERY_FAILED", message)
        self.reason = reason


def _is_missing_task(body: str) -> bool:
    try:
        parsed = json.loads(body)
    except ValueError:
        return False
    if not isinstance(parsed, Mapping):
        return False
    detail = parsed.get("detail")
    return isinstance(detail, str) and detail.strip().lower() in ("task not found", "task not found.")


def check_docling_retry_state(previous_parser: Mapping[str, Any] | None) -> dict[str, Any]:
    """核对旧任务的 Docling 解析状态，供重试入口防盲目重发并决定是否携带原 taskId 续查。

    返回要写入新任务 details 的字典（可能为空，表示允许开启新一轮转换）。
    """
    if not previous_parser or previous_parser.get("engine") != "DOCLING":
        return {}
    task_id = str(previous_parser.get("taskId") or "").strip()
    state = str(previous_parser.get("state") or "").strip()
    if not task_id and state in ("SUBMITTING", "UNKNOWN"):
        raise SessionError(409, "DOCLING_SUBMISSION_UNKNOWN", "Docling提交结果未确认，请先核查服务端任务")
    if task_id and state not in _TERMINAL_RESET_STATES:
        return {"parser": dict(previous_parser)}
    return {}


def parser_stage_for(state: Mapping[str, Any]) -> str:
    """将解析器进度字典映射为平台任务阶段名称。"""
    if state.get("engine") == "TEXT":
        return "PARSE_TEXT"
    phase = str(state.get("state") or "")
    if phase == "SUBMITTING":
        return "DOCLING_SUBMIT"
    if phase == "success":
        return "DOCLING_RESULT"
    if phase == "RESULT_READ":
        return "PARSE_DONE"
    return "DOCLING_POLL"


_DEFAULT_SSL_CONTEXT: ssl.SSLContext | None = None


def _build_async_client(base_url: str) -> httpx.AsyncClient:
    """构造 AsyncClient；明文 HTTP（且禁止重定向）跳过无关 SSL 证书库加载，HTTPS 复用标准校验上下文。"""
    global _DEFAULT_SSL_CONTEXT
    if base_url.startswith("http://"):
        verify: bool | ssl.SSLContext = False
    else:
        if _DEFAULT_SSL_CONTEXT is None:
            _DEFAULT_SSL_CONTEXT = httpx.create_ssl_context(trust_env=False)
        verify = _DEFAULT_SSL_CONTEXT
    return httpx.AsyncClient(follow_redirects=False, trust_env=False, verify=verify)


def _has_running_event_loop() -> bool:
    try:
        asyncio.get_running_loop()
        return True
    except RuntimeError:
        return False


def _decode_json_response(status: int, raw_bytes: bytes, *, phase: str) -> Mapping[str, Any]:
    raw_body = raw_bytes.decode("utf-8", errors="replace")
    if not (200 <= status < 300):
        if phase == "submit":
            code = "DOCLING_SUBMISSION_UNKNOWN" if status >= 500 else "DOCLING_REQUEST_REJECTED"
        else:
            code = "DOCLING_QUERY_FAILED" if status >= 500 else "DOCLING_REQUEST_REJECTED"
        if phase == "poll" and status == 404 and _is_missing_task(raw_body):
            code = "DOCLING_TASK_MISSING"
        if phase == "result" and status in (404, 410):
            code = "DOCLING_RESULT_MISSING"
        message = f"Docling接口请求未成功，HTTP状态：{status}"
        if code == "DOCLING_QUERY_FAILED":
            raise _QueryFailure(message, f"HTTP_{status}")
        raise SessionError(502, code, message)

    if not raw_body.strip():
        raise ValueError("empty response body")
    parsed = json.loads(raw_body)
    if not isinstance(parsed, Mapping):
        raise ValueError("response is not JSON object")
    return parsed


def _check_response_size(total: int, max_bytes: int, *, phase: str) -> None:
    if total > max_bytes:
        if phase == "submit":
            raise SessionError(
                502, "DOCLING_SUBMISSION_UNKNOWN", "Docling提交响应超过容量上限，请先核查服务端任务"
            )
        raise SessionError(
            422, "DOCUMENT_LIMIT_EXCEEDED", "Docling结果超过客户端响应容量，请拆分文档后处理"
        )


def _run_in_isolated_loop(coro_factory: Callable[[], Any]) -> Any:
    """在当前线程已有运行中事件循环时，使用短生命周期独立事件循环线程运行异步请求并在取消/完成后立即回收。"""
    outcome: dict[str, Any] = {}

    def _worker() -> None:
        try:
            with asyncio.Runner() as runner:
                outcome["value"] = runner.run(coro_factory())
        except BaseException as exc:  # noqa: BLE001
            outcome["exc"] = exc

    thread = threading.Thread(target=_worker, name="docling-async-req", daemon=True)
    thread.start()
    thread.join()
    if "exc" in outcome:
        raise outcome["exc"]
    return outcome.get("value")


class DoclingParser:
    """知识入库文档解析器：纯文本直读，复杂文档走 Docling 标准异步提交/轮询/取结果。"""

    def __init__(
        self,
        settings: DoclingSettings,
        *,
        character_limit: int = DEFAULT_CHARACTER_LIMIT,
        max_response_bytes: int = DEFAULT_MAX_RESPONSE_BYTES,
        http_client: httpx.Client | httpx.AsyncClient | None = None,
        sleep_fn: Callable[[float], None] = time.sleep,
        clock_fn: Callable[[], float] = time.monotonic,
    ) -> None:
        self.settings = settings
        self.character_limit = character_limit
        self.max_response_bytes = max_response_bytes
        self._external_client = http_client
        self._sleep = sleep_fn
        self._clock = clock_fn
        self.last_timings: dict[str, int] = {}

    def _headers(self) -> dict[str, str]:
        if self.settings.api_key.strip():
            return {"X-Api-Key": self.settings.api_key}
        return {}

    def _compute_effective_timeout(
        self,
        timeout_seconds: float | None,
        global_deadline: float | None,
    ) -> tuple[float, float]:
        """计算本次请求的单一截止时间：受单次请求超时与全局解析预算剩余时间两者中较小值约束。"""
        now = self._clock()
        limit = float(self.settings.request_timeout_seconds if timeout_seconds is None else timeout_seconds)
        if global_deadline is not None:
            limit = min(limit, global_deadline - now)
        if limit <= 0:
            raise httpx.ReadTimeout("Docling请求预算已耗尽")
        return limit, now + limit

    def _translate_request_error(self, exc: Exception, *, phase: str) -> SessionError:
        if isinstance(exc, SessionError):
            return exc
        message = "Docling接口暂不可用或响应未完整返回"
        if isinstance(exc, (httpx.ConnectError, httpx.ConnectTimeout, ConnectionRefusedError, socket.gaierror)):
            if phase == "submit":
                return SessionError(502, "DOCLING_UNAVAILABLE", message)
            return _QueryFailure(message, type(exc).__name__)
        if phase == "submit":
            return SessionError(502, "DOCLING_SUBMISSION_UNKNOWN", message)
        reason = "INVALID_JSON" if isinstance(exc, ValueError) else type(exc).__name__
        return _QueryFailure(message, reason)

    async def _request_json_async(
        self,
        client: httpx.AsyncClient,
        method: str,
        path: str,
        *,
        phase: str,
        files: Any = None,
        data: Any = None,
        effective_timeout: float,
        req_deadline: float,
    ) -> Mapping[str, Any]:
        """基于 asyncio.wait_for 强制覆盖建连、上传、等头、读流全阶段的整次请求硬超时，到期主动取消并关闭连接。"""
        url = self.settings.base_url + path
        connecting = False

        async def _trace(event_name: str, _info: Mapping[str, Any]) -> None:
            nonlocal connecting
            if event_name in ("connection.connect_tcp.started", "connection.start_tls.started"):
                connecting = True
            elif event_name in (
                "connection.connect_tcp.complete",
                "connection.start_tls.complete",
            ) or event_name.startswith(("http11.send_", "http2.send_")):
                connecting = False

        async def _execute() -> Mapping[str, Any]:
            async with client.stream(
                method,
                url,
                headers=self._headers(),
                files=files,
                data=data,
                timeout=httpx.Timeout(effective_timeout),
                extensions={"trace": _trace},
            ) as response:
                status = response.status_code
                chunks: list[bytes] = []
                total = 0
                if self._clock() > req_deadline:
                    raise httpx.ReadTimeout("Docling请求总耗时超过单次超时限制")
                async for chunk in response.aiter_bytes():
                    if self._clock() > req_deadline:
                        raise httpx.ReadTimeout("Docling请求总耗时超过单次超时限制")
                    total += len(chunk)
                    _check_response_size(total, self.max_response_bytes, phase=phase)
                    chunks.append(chunk)
                if self._clock() > req_deadline:
                    raise httpx.ReadTimeout("Docling请求总耗时超过单次超时限制")
                return _decode_json_response(status, b"".join(chunks), phase=phase)

        try:
            return await asyncio.wait_for(_execute(), timeout=effective_timeout)
        except TimeoutError as exc:
            if connecting:
                timeout_err: Exception = httpx.ConnectTimeout("Docling建连耗时超过单次超时限制")
            else:
                timeout_err = httpx.ReadTimeout("Docling请求总耗时超过单次超时限制")
            raise self._translate_request_error(timeout_err, phase=phase) from exc
        except (SessionError, httpx.HTTPError, ValueError, OSError) as exc:
            raise self._translate_request_error(exc, phase=phase) from exc

    def _request_json_sync(
        self,
        client: httpx.Client,
        method: str,
        path: str,
        *,
        phase: str,
        files: Any = None,
        data: Any = None,
        effective_timeout: float,
        req_deadline: float,
    ) -> Mapping[str, Any]:
        """执行同步 httpx.Client 请求并强制整次硬超时（覆盖建连、上传、等头、读流全阶段，不破坏连接池）。"""
        url = self.settings.base_url + path
        transport = client._transport_for_url(httpx.URL(url))
        pool = getattr(transport, "_pool", None)
        use_watchdog = not isinstance(transport, httpx.MockTransport)

        lock = threading.Lock()
        finished = False
        timed_out = False
        connecting = False
        active_stream: Any = None

        def _close_stream(stream: Any) -> None:
            if stream is None:
                return
            try:
                sock = stream.get_extra_info("socket") if hasattr(stream, "get_extra_info") else None
                if sock is not None:
                    sock.shutdown(socket.SHUT_RDWR)
            except OSError:
                pass
            try:
                stream.close()
            except OSError:
                pass

        def _register_stream(stream: Any) -> bool:
            nonlocal active_stream
            if stream is None:
                return False
            with lock:
                if timed_out:
                    to_close = stream
                else:
                    active_stream = stream
                    return False
            _close_stream(to_close)
            return True

        def _lookup_pool_stream(req: Any) -> Any:
            if req is None or pool is None:
                return None
            for pr in list(getattr(pool, "_requests", ())):
                if getattr(pr, "request", None) is req:
                    conn = getattr(pr, "connection", None)
                    inner = getattr(conn, "_connection", None)
                    stream = getattr(inner, "_network_stream", None)
                    if stream is not None:
                        return stream
            return None

        def _on_deadline() -> None:
            nonlocal timed_out
            with lock:
                if finished:
                    return
                timed_out = True
                stream = active_stream
            _close_stream(stream)

        def _trace(event_name: str, info: Mapping[str, Any]) -> None:
            nonlocal connecting
            if event_name in ("connection.connect_tcp.started", "connection.start_tls.started"):
                connecting = True
            elif event_name in ("connection.connect_tcp.complete", "connection.start_tls.complete"):
                already_expired = _register_stream(info.get("return_value"))
                if already_expired:
                    raise httpx.ConnectTimeout("Docling建连耗时超过单次超时限制")
                connecting = False
                return
            elif event_name.startswith(("http11.send_", "http2.send_")):
                connecting = False

            # 仅在进入各网络 I/O 阶段时同步登记复用连接并收紧剩余超时，绝不干扰 response_closed 清理
            if not event_name.endswith(".started") or event_name.endswith("response_closed.started"):
                return
            req = info.get("request")
            if req is not None:
                _register_stream(_lookup_pool_stream(req))

            remaining = req_deadline - self._clock()
            if remaining <= 0:
                if connecting:
                    raise httpx.ConnectTimeout("Docling建连耗时超过单次超时限制")
                raise httpx.ReadTimeout("Docling请求总耗时超过单次超时限制")
            if req is not None:
                timeouts = req.extensions.get("timeout")
                if isinstance(timeouts, dict):
                    for key in ("connect", "read", "write", "pool"):
                        if key in timeouts and timeouts[key] is not None:
                            timeouts[key] = min(float(timeouts[key]), remaining)

        timer: threading.Timer | None = None
        if use_watchdog:
            timer = threading.Timer(effective_timeout, _on_deadline)
            timer.name = "docling-sync-deadline"
            timer.daemon = True
            timer.start()

        try:
            with client.stream(
                method,
                url,
                headers=self._headers(),
                files=files,
                data=data,
                timeout=httpx.Timeout(effective_timeout),
                extensions={"trace": _trace},
            ) as response:
                if _register_stream(response.extensions.get("network_stream")):
                    raise httpx.ReadTimeout("Docling请求总耗时超过单次超时限制")
                status = response.status_code
                if self._clock() > req_deadline:
                    raise httpx.ReadTimeout("Docling请求总耗时超过单次超时限制")
                chunks: list[bytes] = []
                total = 0
                for chunk in response.iter_bytes():
                    if self._clock() > req_deadline:
                        raise httpx.ReadTimeout("Docling请求总耗时超过单次超时限制")
                    total += len(chunk)
                    _check_response_size(total, self.max_response_bytes, phase=phase)
                    chunks.append(chunk)
                if self._clock() > req_deadline:
                    raise httpx.ReadTimeout("Docling请求总耗时超过单次超时限制")
                # 退出 with 归还 keep-alive 连接前先封锁定时器，杜绝误关已归还连接池的 socket
                with lock:
                    if timed_out:
                        raise httpx.ReadTimeout("Docling请求总耗时超过单次超时限制")
                    finished = True
                return _decode_json_response(status, b"".join(chunks), phase=phase)
        except (SessionError, httpx.HTTPError, ValueError, OSError) as exc:
            with lock:
                was_timed_out = timed_out
            if was_timed_out and not isinstance(exc, SessionError):
                timeout_err: Exception = (
                    httpx.ConnectTimeout("Docling建连耗时超过单次超时限制")
                    if connecting
                    else httpx.ReadTimeout("Docling请求总耗时超过单次超时限制")
                )
                raise self._translate_request_error(timeout_err, phase=phase) from exc
            raise self._translate_request_error(exc, phase=phase) from exc
        finally:
            with lock:
                finished = True
            if timer is not None:
                timer.cancel()
                timer.join(timeout=1.0)

    def _request_json(
        self,
        client: httpx.Client | httpx.AsyncClient | None,
        method: str,
        path: str,
        *,
        phase: str,
        authorize: Callable[[], None],
        files: Any = None,
        data: Any = None,
        timeout_seconds: float | None = None,
        global_deadline: float | None = None,
        runner: asyncio.Runner | None = None,
    ) -> Mapping[str, Any]:
        # 每次外部请求前均独立校验知识使用权
        authorize()
        try:
            effective_timeout, req_deadline = self._compute_effective_timeout(timeout_seconds, global_deadline)
        except httpx.ReadTimeout as exc:
            raise self._translate_request_error(exc, phase=phase) from exc

        if isinstance(client, httpx.Client):
            return self._request_json_sync(
                client,
                method,
                path,
                phase=phase,
                files=files,
                data=data,
                effective_timeout=effective_timeout,
                req_deadline=req_deadline,
            )

        if runner is not None and isinstance(client, httpx.AsyncClient):
            return runner.run(
                self._request_json_async(
                    client,
                    method,
                    path,
                    phase=phase,
                    files=files,
                    data=data,
                    effective_timeout=effective_timeout,
                    req_deadline=req_deadline,
                )
            )

        # 已有运行中事件循环时的同步调用兜底：独立事件循环线程内创建并关闭 AsyncClient，超时即取消并立即回收线程
        async def _oneshot() -> Mapping[str, Any]:
            async with _build_async_client(self.settings.base_url) as temp_client:
                return await self._request_json_async(
                    temp_client,
                    method,
                    path,
                    phase=phase,
                    files=files,
                    data=data,
                    effective_timeout=effective_timeout,
                    req_deadline=req_deadline,
                )

        return _run_in_isolated_loop(_oneshot)

    def parse(
        self,
        source: Path | bytes,
        file_name: str,
        mime_type: str | None = None,
        *,
        headings: bool = False,
        previous: Mapping[str, Any] | None = None,
        authorize: Callable[[], None] = lambda: None,
        progress: Callable[[dict[str, Any]], None] = lambda _state: None,
        timings_out: dict[str, Any] | None = None,
    ) -> list[Segment]:
        """解析知识文档；文本文件直接读取，复杂文档通过 Docling 异步协议转换并记录分段耗时。"""
        raw_bytes = source.read_bytes() if isinstance(source, Path) else bytes(source)
        started_at = self._clock()
        if is_text_document(file_name, mime_type):
            text_body = decode_text_bytes(raw_bytes, character_limit=self.character_limit)
            total_ms = max(0, round((self._clock() - started_at) * 1000))
            timings = {
                "submitMs": 0,
                "pollMs": 0,
                "fetchMs": 0,
                "totalMs": total_ms,
                "pollAttempts": 0,
                "resultAttempts": 0,
                "queryFailures": 0,
            }
            self.last_timings = dict(timings)
            if timings_out is not None:
                timings_out.update(timings)
            progress({"engine": "TEXT", "state": "RESULT_READ"})
            return [Segment(page=None, location="text:1", text=text_body)]

        if not self.settings.base_url:
            raise SessionError(503, "DEPENDENCY_NOT_CONFIGURED", "复杂文档需要配置Docling服务地址")

        prev = previous or {}
        state: dict[str, Any] = {
            "engine": "DOCLING",
            "endpoint": self.settings.base_url,
        }
        options = self.settings.options(headings)
        task_id = str(prev.get("taskId") or "").strip()
        resumed = bool(task_id)

        if resumed:
            if self.settings.base_url != str(prev.get("endpoint") or "").strip():
                raise SessionError(409, "DOCLING_ENDPOINT_CHANGED", "原Docling任务的服务地址已变化，请先核查原任务")
            prev_opts = prev.get("options")
            options = dict(prev_opts) if isinstance(prev_opts, Mapping) else {}
        elif str(prev.get("state") or "") in ("SUBMITTING", "UNKNOWN"):
            raise SessionError(409, "DOCLING_SUBMISSION_UNKNOWN", "原Docling提交结果未确认，请先核查服务端任务")

        state["options"] = options
        submit_ms = 0
        poll_ms = 0
        fetch_ms = 0
        poll_attempts = 0
        result_attempts = 0
        query_failures = 0

        def _snapshot_timings() -> dict[str, int]:
            snap = {
                "submitMs": submit_ms,
                "pollMs": poll_ms,
                "fetchMs": fetch_ms,
                "totalMs": max(0, round((self._clock() - started_at) * 1000)),
                "pollAttempts": poll_attempts,
                "resultAttempts": result_attempts,
                "queryFailures": query_failures,
            }
            self.last_timings = dict(snap)
            if timings_out is not None:
                timings_out.update(snap)
            return snap

        def publish(phase: str, *, include_timings: bool = False) -> None:
            state["state"] = phase
            if include_timings:
                state["timings"] = _snapshot_timings()
            progress(dict(state))

        budget_seconds = self.settings.document_timeout + self.settings.request_timeout_seconds
        deadline = started_at + budget_seconds

        runner: asyncio.Runner | None = None
        owns_async_client = False
        client: httpx.Client | httpx.AsyncClient | None = self._external_client
        if isinstance(client, httpx.AsyncClient):
            if _has_running_event_loop():
                raise RuntimeError("当前线程存在运行中事件循环，无法同步复用外部 AsyncClient")
            runner = asyncio.Runner()
        elif client is None and not _has_running_event_loop():
            runner = asyncio.Runner()
            client = _build_async_client(self.settings.base_url)
            owns_async_client = True

        try:
            status_payload: Mapping[str, Any] | None = None
            if not task_id:
                publish("SUBMITTING")
                multipart_data: dict[str, Any] = {"target_type": "inbody"}
                for opt_name, opt_val in options.items():
                    if isinstance(opt_val, (list, tuple)):
                        multipart_data[opt_name] = [str(item) for item in opt_val]
                    elif isinstance(opt_val, bool):
                        multipart_data[opt_name] = "true" if opt_val else "false"
                    else:
                        multipart_data[opt_name] = str(opt_val)
                multipart_files = [("files", (file_name, raw_bytes, "application/octet-stream"))]
                submit_started = self._clock()
                try:
                    status_payload = self._request_json(
                        client,
                        "POST",
                        "/v1/convert/file/async",
                        phase="submit",
                        authorize=authorize,
                        files=multipart_files,
                        data=multipart_data,
                        timeout_seconds=float(self.settings.request_timeout_seconds),
                        global_deadline=deadline,
                        runner=runner,
                    )
                    task_id = str(status_payload.get("task_id") or "").strip()
                    if not task_id:
                        raise SessionError(
                            502, "DOCLING_SUBMISSION_UNKNOWN", "Docling提交未返回任务标识，请先核查服务端任务"
                        )
                except SessionError as err:
                    submit_ms = max(0, round((self._clock() - submit_started) * 1000))
                    publish("UNKNOWN" if err.code == "DOCLING_SUBMISSION_UNKNOWN" else "NOT_SUBMITTED", include_timings=True)
                    log.warning(
                        "Docling提交失败 fileName=%s code=%s submitMs=%d",
                        file_name,
                        err.code,
                        submit_ms,
                    )
                    raise
                submit_ms = max(0, round((self._clock() - submit_started) * 1000))
                state["taskId"] = task_id
                publish("SUBMITTED", include_timings=True)
                log.info("Docling提交完成 doclingTaskId=%s submitMs=%d", task_id, submit_ms)
            else:
                state["taskId"] = task_id

            encoded_id = quote(task_id, safe="")
            log.info(
                "Docling开始轮询 doclingTaskId=%s resumed=%s budgetSeconds=%s requestTimeoutSeconds=%s pollIntervalMs=%s submitMs=%d",
                task_id,
                resumed,
                budget_seconds,
                self.settings.request_timeout_seconds,
                self.settings.poll_interval_millis,
                submit_ms,
            )

            operation = "poll"
            last_failure = ""
            next_status_log_at = started_at
            next_failure_log_at = started_at
            poll_started = self._clock()
            fetch_started: float | None = None

            while self._clock() < deadline:
                try:
                    polled = status_payload is None
                    if polled:
                        operation = "poll"
                        poll_attempts += 1
                        remaining_for_poll = deadline - self._clock()
                        if remaining_for_poll <= 0:
                            break
                        status_payload = self._request_json(
                            client,
                            "GET",
                            f"/v1/status/poll/{encoded_id}",
                            phase="poll",
                            authorize=authorize,
                            timeout_seconds=float(self.settings.request_timeout_seconds),
                            global_deadline=deadline,
                            runner=runner,
                        )
                    phase = str(status_payload.get("task_status") or "")
                    if phase not in ("pending", "started", "success", "failure", "partial_success", "skipped"):
                        raise SessionError(502, "DOCLING_INVALID_RESPONSE", "Docling返回了未知任务状态")

                    status_changed = phase != state.get("state")
                    if status_changed:
                        publish(phase)

                    now = self._clock()
                    if polled and (status_changed or now >= next_status_log_at):
                        pos = status_payload.get("task_position")
                        queue_pos = pos if isinstance(pos, int) and not isinstance(pos, bool) else None
                        log.info(
                            "Docling轮询状态 doclingTaskId=%s stage=DOCLING_POLL taskStatus=%s queuePosition=%s elapsedMs=%d pollAttempts=%d queryFailures=%d",
                            task_id,
                            phase,
                            queue_pos,
                            int((now - started_at) * 1000),
                            poll_attempts,
                            query_failures,
                        )
                        next_status_log_at = now + POLL_LOG_INTERVAL_SECONDS

                    if phase in ("failure", "partial_success", "skipped"):
                        poll_ms = max(0, round((now - poll_started) * 1000))
                        _snapshot_timings()
                        raise SessionError(422, "DOCUMENT_PARSE_FAILED", f"Docling未完整解析文档，任务状态：{phase}")

                    if phase == "success":
                        if fetch_started is None:
                            poll_ms = max(0, round((now - poll_started) * 1000))
                            fetch_started = now
                        operation = "result"
                        result_attempts += 1
                        if result_attempts == 1:
                            log.info(
                                "Docling开始取结果 doclingTaskId=%s elapsedMs=%d pollMs=%d pollAttempts=%d",
                                task_id,
                                int((now - started_at) * 1000),
                                poll_ms,
                                poll_attempts,
                            )
                        remaining_for_result = deadline - self._clock()
                        if remaining_for_result <= 0:
                            break
                        result_payload = self._request_json(
                            client,
                            "GET",
                            f"/v1/result/{encoded_id}",
                            phase="result",
                            authorize=authorize,
                            timeout_seconds=float(self.settings.request_timeout_seconds),
                            global_deadline=deadline,
                            runner=runner,
                        )
                        if result_payload.get("status") != "success" or not isinstance(
                            result_payload.get("document"), Mapping
                        ):
                            fetch_ms = max(0, round((self._clock() - fetch_started) * 1000))
                            _snapshot_timings()
                            raise SessionError(422, "DOCUMENT_PARSE_FAILED", "Docling未返回完整成功的文档结果")
                        segments = extract_docling_content(
                            result_payload["document"],
                            limit=self.character_limit,
                            headings=headings,
                        )
                        fetch_ms = max(0, round((self._clock() - fetch_started) * 1000))
                        publish("RESULT_READ", include_timings=True)
                        log.info(
                            "Docling解析完成 doclingTaskId=%s resumed=%s submitMs=%d pollMs=%d fetchMs=%d totalMs=%d pollAttempts=%d resultAttempts=%d queryFailures=%d segments=%d",
                            task_id,
                            resumed,
                            submit_ms,
                            poll_ms,
                            fetch_ms,
                            self.last_timings["totalMs"],
                            poll_attempts,
                            result_attempts,
                            query_failures,
                            len(segments),
                        )
                        return segments

                    status_payload = None
                except SessionError as err:
                    if err.code != "DOCLING_QUERY_FAILED":
                        now_err = self._clock()
                        if fetch_started is None:
                            poll_ms = max(0, round((now_err - poll_started) * 1000))
                        else:
                            fetch_ms = max(0, round((now_err - fetch_started) * 1000))
                        _snapshot_timings()
                        log.warning(
                            "Docling查询终止 doclingTaskId=%s operation=%s code=%s submitMs=%d pollMs=%d fetchMs=%d elapsedMs=%d",
                            task_id,
                            operation,
                            err.code,
                            submit_ms,
                            poll_ms,
                            fetch_ms,
                            int((now_err - started_at) * 1000),
                        )
                        if err.code in ("DOCLING_TASK_MISSING", "DOCLING_RESULT_MISSING"):
                            publish(err.code, include_timings=True)
                        raise
                    query_failures += 1
                    last_failure = err.reason if isinstance(err, _QueryFailure) else err.code
                    now = self._clock()
                    if now >= next_failure_log_at:
                        log.warning(
                            "Docling查询失败将重试 doclingTaskId=%s operation=%s reason=%s elapsedMs=%d queryFailures=%d",
                            task_id,
                            operation,
                            last_failure,
                            int((now - started_at) * 1000),
                            query_failures,
                        )
                        next_failure_log_at = now + POLL_LOG_INTERVAL_SECONDS

                remaining = deadline - self._clock()
                if remaining > 0:
                    self._sleep(min(self.settings.poll_interval_millis / 1000.0, max(0.001, remaining)))

            now_timeout = self._clock()
            if fetch_started is None:
                poll_ms = max(0, round((now_timeout - poll_started) * 1000))
            else:
                fetch_ms = max(0, round((now_timeout - fetch_started) * 1000))
            _snapshot_timings()
            log.warning(
                "Docling等待超时 doclingTaskId=%s code=DOCLING_TIMEOUT lastStatus=%s operation=%s pollAttempts=%d resultAttempts=%d queryFailures=%d lastFailure=%s submitMs=%d pollMs=%d fetchMs=%d elapsedMs=%d budgetSeconds=%d",
                task_id,
                state.get("state", "UNKNOWN"),
                operation,
                poll_attempts,
                result_attempts,
                query_failures,
                last_failure,
                submit_ms,
                poll_ms,
                fetch_ms,
                int((now_timeout - started_at) * 1000),
                budget_seconds,
            )
            raise SessionError(504, "DOCLING_TIMEOUT", "Docling任务等待超时，可显式重试以继续查询原任务")
        finally:
            if runner is not None:
                try:
                    if owns_async_client and isinstance(client, httpx.AsyncClient):
                        runner.run(client.aclose())
                finally:
                    runner.close()


def parse_knowledge_document(
    source: Path | bytes,
    file_name: str,
    mime_type: str | None = None,
    *,
    headings: bool = False,
    previous: Mapping[str, Any] | None = None,
    authorize: Callable[[], None] = lambda: None,
    progress: Callable[[dict[str, Any]], None] = lambda _state: None,
    settings: DoclingSettings | None = None,
    character_limit: int = DEFAULT_CHARACTER_LIMIT,
    http_client: httpx.Client | httpx.AsyncClient | None = None,
    timings_out: dict[str, Any] | None = None,
) -> list[Segment]:
    """便捷入口：供 knowledge_worker 解析纯文本或 Docling 复杂文档。"""
    parser = DoclingParser(
        settings or DoclingSettings.from_env(),
        character_limit=character_limit,
        http_client=http_client,
    )
    return parser.parse(
        source,
        file_name,
        mime_type,
        headings=headings,
        previous=previous,
        authorize=authorize,
        progress=progress,
        timings_out=timings_out,
    )
