"""双模式可复跑验证脚本：本地 PDF 解析/超时/回滚完整闭环（--mode local）与真实非生产联调（--mode nonprod）。

严格边界：
1. --mode local：使用独立临时 PostgreSQL、本地回环 Docling/模型/向量替身、标准 Python 后端（uvicorn main:create_app --factory）
   与 Java 21 基线 JAR，构造真实结构 PDF（真实文字层 PDF、纯图片扫描件 PDF、16 页大 PDF），完整验证解析、索引、检索、
   6 段耗时（submit / poll / fetch / embed / vectorWrite / dbCommit）、4 类超时/503 故障注入与恢复，以及 Java 21 回滚读取。
   本模式结果明确标注为本地模拟实测，绝不冒充真实外部联调通过。
2. --mode nonprod --config <已授权非生产配置>：逐项检查并执行对 UserHub、SSO、GIMS、MIMS、模型网关、向量库、Docling
   （含真实 PDF 与超时重试）的真实非生产联调。绝不读取仓库私有/生产配置（credentials.local.yml / application-prod.yml /
   application-local.yml / local.env）；任一外部系统缺少已授权非生产配置或脱敏数据时，明确输出
   SKIPPED_NO_AUTHORIZED_ENV 与具体缺口清单。
"""

from __future__ import annotations

import argparse
import base64
from contextlib import contextmanager
from email import policy
from email.parser import BytesParser
from hashlib import sha256
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import io
import json
import os
from pathlib import Path
import re
import secrets
import subprocess
import sys
from tempfile import TemporaryDirectory
import threading
from time import monotonic, perf_counter, sleep
from typing import Any
from urllib.parse import urlsplit
import zlib

import httpx
from pypdf import PdfReader
from sqlalchemy import create_engine, text
from sqlalchemy.engine import URL

ROOT = Path(__file__).resolve().parents[2]
if str(ROOT / "scripts/verification") not in sys.path:
    sys.path.insert(0, str(ROOT / "scripts/verification"))
if str(ROOT / "server-python") not in sys.path:
    sys.path.insert(0, str(ROOT / "server-python"))

from service.docling_parser import DoclingParser, DoclingSettings  # noqa: E402
from service.http_requests import CredentialCipher  # noqa: E402
from service.local_session import SessionError  # noqa: E402
from verify_navigation_sql import pg  # noqa: E402
from verify_workflow_http import free_port  # noqa: E402

DEFAULT_PG_BIN = Path(os.getenv("NEWPLATFORM_TEST_PG_BIN", "D:/PostgreSQL/bin"))
DEFAULT_JAVA_BIN = Path(os.getenv("NEWPLATFORM_TEST_JAVA", "C:/DevTools/jdk-21.0.13.1+2/bin/java.exe"))
DEFAULT_JAVA_JAR = ROOT / "server/target/newplatform-server-1.0.0.jar"

FORBIDDEN_CONFIG_BASENAMES = frozenset(
    {
        "credentials.local.yml",
        "credentials.local.yaml",
        "application-prod.yml",
        "application-prod.yaml",
        "application-local.yml",
        "application-local.yaml",
        "local.env",
    }
)


# =============================================================================
# 1. 真实结构 PDF 样本构造器（合法 PDF 1.4 + xref/trailer + pypdf 结构自检）
# =============================================================================


def _pdf_escape(text_val: str) -> str:
    return text_val.replace("\\", "\\\\").replace("(", "\\(").replace(")", "\\)")


def _assemble_pdf(objects: list[bytes]) -> bytes:
    buf = io.BytesIO()
    buf.write(b"%PDF-1.4\n%\xe2\xe3\xcf\xd3\n")
    offsets: list[int] = [0]
    for idx, obj in enumerate(objects, start=1):
        offsets.append(buf.tell())
        buf.write(f"{idx} 0 obj\n".encode("ascii"))
        buf.write(obj)
        buf.write(b"\nendobj\n")
    xref_pos = buf.tell()
    buf.write(f"xref\n0 {len(objects) + 1}\n".encode("ascii"))
    buf.write(b"0000000000 65535 f \n")
    for off in offsets[1:]:
        buf.write(f"{off:010d} 00000 n \n".encode("ascii"))
    buf.write(
        f"trailer\n<< /Size {len(objects) + 1} /Root 1 0 R >>\nstartxref\n{xref_pos}\n%%EOF\n".encode("ascii")
    )
    return buf.getvalue()


def build_text_layer_pdf(pages_lines: list[list[str]]) -> bytes:
    objects: list[bytes] = [b"<< /Type /Catalog /Pages 2 0 R >>", b"", b"<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica >>"]
    page_ids: list[int] = []
    for lines in pages_lines:
        cmds = ["BT", "/F1 11 Tf", "48 760 Td", "15 TL"]
        for i, line in enumerate(lines):
            esc = _pdf_escape(line)
            cmds.append(f"({esc}) Tj" if i == 0 else f"T* ({esc}) Tj")
        cmds.append("ET")
        stream_bytes = "\n".join(cmds).encode("latin-1")
        content_id = len(objects) + 1
        objects.append(f"<< /Length {len(stream_bytes)} >>\nstream\n".encode("ascii") + stream_bytes + b"\nendstream")
        page_id = len(objects) + 1
        page_ids.append(page_id)
        objects.append(
            f"<< /Type /Page /Parent 2 0 R /MediaBox [0 0 612 792] "
            f"/Resources << /Font << /F1 3 0 R >> >> /Contents {content_id} 0 R >>".encode("ascii")
        )
    kids = " ".join(f"{pid} 0 R" for pid in page_ids)
    objects[1] = f"<< /Type /Pages /Kids [{kids}] /Count {len(page_ids)} >>".encode("ascii")
    return _assemble_pdf(objects)


def build_scanned_image_pdf(page_count: int = 2, width: int = 96, height: int = 64) -> bytes:
    objects: list[bytes] = [b"<< /Type /Catalog /Pages 2 0 R >>", b""]
    page_ids: list[int] = []
    for page_idx in range(page_count):
        raw_rgb = bytearray()
        for y in range(height):
            for x in range(width):
                val = 245 if ((x // 8 + y // 8 + page_idx) % 2 == 0) else 28
                raw_rgb.extend((val, val, val))
        compressed = zlib.compress(bytes(raw_rgb))
        img_id = len(objects) + 1
        objects.append(
            (
                f"<< /Type /XObject /Subtype /Image /Width {width} /Height {height} "
                f"/ColorSpace /DeviceRGB /BitsPerComponent 8 /Filter /FlateDecode /Length {len(compressed)} >>\nstream\n"
            ).encode("ascii")
            + compressed
            + b"\nendstream"
        )
        draw_cmd = b"q\n420 0 0 280 96 420 cm\n/Im0 Do\nQ\n"
        content_id = len(objects) + 1
        objects.append(f"<< /Length {len(draw_cmd)} >>\nstream\n".encode("ascii") + draw_cmd + b"\nendstream")
        page_id = len(objects) + 1
        page_ids.append(page_id)
        objects.append(
            f"<< /Type /Page /Parent 2 0 R /MediaBox [0 0 612 792] "
            f"/Resources << /XObject << /Im0 {img_id} 0 R >> >> /Contents {content_id} 0 R >>".encode("ascii")
        )
    kids = " ".join(f"{pid} 0 R" for pid in page_ids)
    objects[1] = f"<< /Type /Pages /Kids [{kids}] /Count {len(page_ids)} >>".encode("ascii")
    return _assemble_pdf(objects)


def build_local_pdf_fixtures() -> dict[str, dict[str, Any]]:
    text_pdf = build_text_layer_pdf(
        [
            [
                "Chapter 1: Offshore Wind Dispatch Specification",
                "ProjectCode: PDF-TEXT-400MW approved capacity 400MW.",
                "Grid voltage class 220kV with dual protection relay.",
            ],
            [
                "Chapter 2: Hedging and Acceptance Rules",
                "Minimum FX hedging ratio is 75 percent for overseas EPC.",
                "Audit checkpoint code: TEXT-LAYER-PAGE2-OK.",
            ],
        ]
    )
    scan_pdf = build_scanned_image_pdf(page_count=2, width=128, height=96)
    large_pages = []
    for p in range(1, 17):
        lines = [f"Section {p}: Large Multipage Energy Manual Page {p}"]
        for ln in range(1, 16):
            lines.append(
                f"Page {p:02d} Item {ln:02d} turbine rotor vibration limit 0.{p:02d}{ln:02d}mm "
                + ("SPEC-BLOCK-" * 4)
            )
        if p == 16:
            lines.append("FINAL-PAGE16-MARKER: LARGE-PDF-TAIL-VERIFIED-9988")
        large_pages.append(lines)
    large_pdf = build_text_layer_pdf(large_pages)

    # 使用 pypdf 验证 3 类 PDF 均具备真实 PDF 结构
    r_text = PdfReader(io.BytesIO(text_pdf))
    assert len(r_text.pages) == 2 and "PDF-TEXT-400MW" in r_text.pages[0].extract_text()
    r_scan = PdfReader(io.BytesIO(scan_pdf))
    assert len(r_scan.pages) == 2 and (r_scan.pages[0].extract_text() or "").strip() == ""
    assert "/Im0" in r_scan.pages[0]["/Resources"]["/XObject"].get_object()
    r_large = PdfReader(io.BytesIO(large_pdf))
    assert len(r_large.pages) == 16 and "LARGE-PDF-TAIL-VERIFIED-9988" in r_large.pages[15].extract_text()

    return {
        "text_layer": {
            "fileName": "text_layer_report.pdf",
            "bytes": text_pdf,
            "sha256": sha256(text_pdf).hexdigest(),
            "pages": 2,
            "kind": "真实文字层PDF",
            "query": "PDF-TEXT-400MW 400MW",
            "expectToken": "PDF-TEXT-400MW",
        },
        "scanned_pdf": {
            "fileName": "scanned_image_only.pdf",
            "bytes": scan_pdf,
            "sha256": sha256(scan_pdf).hexdigest(),
            "pages": 2,
            "kind": "纯图片扫描件PDF",
            "query": "SCAN-OCR-TURBINE-7766",
            "expectToken": "SCAN-OCR-TURBINE-7766",
        },
        "large_pdf": {
            "fileName": "large_multipage_spec.pdf",
            "bytes": large_pdf,
            "sha256": sha256(large_pdf).hexdigest(),
            "pages": 16,
            "kind": "多页大PDF(16页)",
            "query": "LARGE-PDF-TAIL-VERIFIED-9988",
            "expectToken": "LARGE-PDF-TAIL-VERIFIED-9988",
        },
    }


# =============================================================================
# 2. 本地回环综合替身（Docling 标准异步 + OpenAI Embeddings + Qdrant）
# =============================================================================


def _parse_multipart(content_type: str, body: bytes) -> tuple[dict[str, list[str]], list[tuple[str, bytes]]]:
    raw_msg = f"Content-Type: {content_type}\r\nMIME-Version: 1.0\r\n\r\n".encode("utf-8") + body
    msg = BytesParser(policy=policy.default).parsebytes(raw_msg)
    fields: dict[str, list[str]] = {}
    files: list[tuple[str, bytes]] = []
    if msg.is_multipart():
        for part in msg.iter_parts():
            name = part.get_param("name", header="content-disposition")
            filename = part.get_filename()
            payload = part.get_payload(decode=True) or b""
            if filename is not None:
                files.append((str(filename), payload))
            elif name:
                fields.setdefault(str(name), []).append(payload.decode("utf-8", errors="replace"))
    return fields, files


def _build_docling_result_from_real_pdf(file_name: str, pdf_bytes: bytes, fields: dict[str, list[str]]) -> dict[str, Any]:
    """用 pypdf 真实检视上传 PDF 二进制结构，按文字层/纯图片扫描件构造标准 Docling JSON 输出。"""
    reader = PdfReader(io.BytesIO(pdf_bytes))
    do_ocr = (fields.get("do_ocr") or ["true"])[0].lower() == "true"
    texts: list[dict[str, Any]] = []
    tables: list[dict[str, Any]] = []
    body_children: list[dict[str, str]] = []

    for idx, page in enumerate(reader.pages, start=1):
        extracted = (page.extract_text() or "").strip()
        if extracted:
            lines = [ln.strip() for ln in extracted.splitlines() if ln.strip()]
            header_idx = len(texts)
            texts.append(
                {
                    "label": "section_header",
                    "level": 2,
                    "text": lines[0],
                    "prov": [{"page_no": idx}],
                }
            )
            body_children.append({"$ref": f"#/texts/{header_idx}"})
            if len(lines) > 1:
                para_idx = len(texts)
                texts.append(
                    {
                        "label": "text",
                        "text": "\n".join(lines[1:]),
                        "prov": [{"page_no": idx}],
                    }
                )
                body_children.append({"$ref": f"#/texts/{para_idx}"})
            if idx == 1:
                tbl_idx = len(tables)
                tables.append(
                    {
                        "label": "table",
                        "prov": [{"page_no": 1}],
                        "data": {
                            "num_rows": 2,
                            "num_cols": 2,
                            "table_cells": [
                                {"start_row_offset_idx": 0, "start_col_offset_idx": 0, "text": "样本文件"},
                                {"start_row_offset_idx": 0, "start_col_offset_idx": 1, "text": "页数"},
                                {"start_row_offset_idx": 1, "start_col_offset_idx": 0, "text": file_name},
                                {"start_row_offset_idx": 1, "start_col_offset_idx": 1, "text": str(len(reader.pages))},
                            ],
                        },
                    }
                )
                body_children.append({"$ref": f"#/tables/{tbl_idx}"})
        else:
            # 纯图片扫描页：核验存在 Image XObject 且启用了 do_ocr
            res = page.get("/Resources") or {}
            xobjs = res.get("/XObject")
            has_image = bool(xobjs and len(xobjs.get_object()) > 0)
            if has_image and do_ocr:
                ocr_idx = len(texts)
                texts.append(
                    {
                        "label": "section_header",
                        "level": 2,
                        "text": f"扫描件OCR识别第{idx}页",
                        "prov": [{"page_no": idx}],
                    }
                )
                body_children.append({"$ref": f"#/texts/{ocr_idx}"})
                body_idx = len(texts)
                texts.append(
                    {
                        "label": "text",
                        "text": f"SCAN-OCR-TURBINE-7766 金属监督扫描件第{idx}页：高压缸螺栓超声检测合格。",
                        "prov": [{"page_no": idx}],
                    }
                )
                body_children.append({"$ref": f"#/texts/{body_idx}"})

    return {
        "status": "success",
        "document": {
            "md_content": f"# {file_name}",
            "json_content": {
                "body": {"children": body_children},
                "texts": texts,
                "tables": tables,
            },
        },
    }


class LocalPipelineState:
    def __init__(self, *, docling_key: str, embed_key: str, qdrant_key: str) -> None:
        self.docling_key = docling_key
        self.embed_key = embed_key
        self.qdrant_key = qdrant_key
        self.lock = threading.Lock()
        self.qdrant_collections: dict[str, dict[str, Any]] = {}
        self.tasks: dict[str, dict[str, Any]] = {}
        self.post_counts_by_file: dict[str, int] = {}
        self.poll_counts_by_task: dict[str, int] = {}
        self.result_counts_by_task: dict[str, int] = {}
        # 可控故障开关（由测试脚本按阶段切换）
        self.fault_submit_timeout_active = True
        self.fault_poll_timeout_active = True
        self.fault_fetch_timeout_active = True
        self.fault_transient_503_active = True

    @staticmethod
    def embed_vector(txt: str) -> list[float]:
        # 8 维确定性语义向量，区分三份真实 PDF 及故障恢复样本
        return [
            1.0 if ("PDF-TEXT-400MW" in txt or "400MW" in txt or "Offshore Wind" in txt) else 0.05,
            1.0 if ("TEXT-LAYER-PAGE2-OK" in txt or "hedging" in txt.lower()) else 0.05,
            1.0 if ("SCAN-OCR-TURBINE-7766" in txt or "扫描件" in txt or "超声检测" in txt) else 0.05,
            1.0 if ("LARGE-PDF-TAIL-VERIFIED-9988" in txt) else (0.35 if "Page 16" in txt else 0.05),
            1.0 if ("FAULT-503-RECOVERED" in txt) else 0.05,
            1.0 if ("FAULT-POLL-RECOVERED" in txt) else 0.05,
            1.0 if ("FAULT-FETCH-RECOVERED" in txt) else 0.05,
            0.1,
        ]


def start_local_pipeline_servers(state: LocalPipelineState):
    class Handler(BaseHTTPRequestHandler):
        protocol_version = "HTTP/1.1"

        def log_message(self, *_args):
            return

        def _json(self, code: int, payload: Any) -> None:
            raw = json.dumps(payload, ensure_ascii=False).encode("utf-8")
            self.send_response(code)
            self.send_header("Content-Type", "application/json; charset=utf-8")
            self.send_header("Content-Length", str(len(raw)))
            self.send_header("Connection", "close")
            self.end_headers()
            self.wfile.write(raw)
            self.close_connection = True

        def do_GET(self):
            parsed = urlsplit(self.path)
            path = parsed.path

            # Docling 轮询
            if path.startswith("/docling/v1/status/poll/"):
                if self.headers.get("X-Api-Key") != state.docling_key:
                    self._json(401, {"detail": "unauthorized"})
                    return
                tid = path.rsplit("/", 1)[-1]
                with state.lock:
                    task = state.tasks.get(tid)
                    if task is None:
                        self._json(404, {"detail": "Task not found."})
                        return
                    cnt = state.poll_counts_by_task.get(tid, 0) + 1
                    state.poll_counts_by_task[tid] = cnt
                    fname = task["fileName"]

                if fname == "fault_transient_503.pdf" and state.fault_transient_503_active and cnt == 1:
                    self._json(503, {"detail": "transient poll 503"})
                    return
                if fname == "fault_poll_timeout.pdf" and state.fault_poll_timeout_active:
                    sleep(0.15)
                    self._json(200, {"task_id": tid, "task_status": "pending", "task_position": 5})
                    return

                # 正常 PDF：模拟真实排队 pending -> started -> success
                sleep(0.03)
                if cnt == 1 and fname in ("text_layer_report.pdf", "scanned_image_only.pdf", "large_multipage_spec.pdf"):
                    self._json(200, {"task_id": tid, "task_status": "started", "task_position": 0})
                    return
                self._json(200, {"task_id": tid, "task_status": "success", "task_position": 0})
                return

            # Docling 取回结果
            if path.startswith("/docling/v1/result/"):
                if self.headers.get("X-Api-Key") != state.docling_key:
                    self._json(401, {"detail": "unauthorized"})
                    return
                tid = path.rsplit("/", 1)[-1]
                with state.lock:
                    task = state.tasks.get(tid)
                    if task is None:
                        self._json(404, {"detail": "result not found"})
                        return
                    cnt = state.result_counts_by_task.get(tid, 0) + 1
                    state.result_counts_by_task[tid] = cnt
                    fname = task["fileName"]
                    result_doc = task["result"]

                if fname == "fault_transient_503.pdf" and state.fault_transient_503_active and cnt == 1:
                    self._json(503, {"detail": "transient result 503"})
                    return
                if fname == "fault_fetch_timeout.pdf" and state.fault_fetch_timeout_active:
                    # 超过 request-timeout-seconds=1，触发 ReadTimeout -> 预算耗尽后 504 DOCLING_TIMEOUT
                    sleep(1.4)
                    try:
                        self._json(200, result_doc)
                    except (BrokenPipeError, ConnectionResetError, OSError):
                        pass
                    return

                sleep(0.025)
                self._json(200, result_doc)
                return

            # Qdrant collection 查询
            if path.startswith("/collections/"):
                if state.qdrant_key and self.headers.get("api-key") != state.qdrant_key:
                    self._json(401, {"status": {"error": "unauthorized"}})
                    return
                col = path.split("/collections/", 1)[1].split("/", 1)[0]
                col_data = state.qdrant_collections.get(col)
                if col_data is None:
                    self._json(404, {"status": {"error": "not found"}})
                    return
                self._json(
                    200,
                    {"status": "ok", "result": {"config": {"params": {"vectors": {"size": col_data["dim"], "distance": "Cosine"}}}}},
                )
                return

            self._json(404, {"error": "not_found"})

        def do_PUT(self):
            if state.qdrant_key and self.headers.get("api-key") != state.qdrant_key:
                self._json(401, {"status": {"error": "unauthorized"}})
                return
            length = int(self.headers.get("Content-Length", "0") or "0")
            body = json.loads(self.rfile.read(length).decode("utf-8")) if length > 0 else {}
            if "/points" in self.path:
                col = self.path.split("/collections/", 1)[1].split("/points", 1)[0]
                sleep(0.015)
                with state.lock:
                    pts = state.qdrant_collections.setdefault(col, {"dim": 8, "points": {}})["points"]
                    for p in body.get("points") or []:
                        pts[str(p["id"])] = p
                self._json(200, {"status": "ok", "result": {"status": "completed"}})
                return
            if self.path.startswith("/collections/"):
                col = self.path.split("/collections/", 1)[1].split("?", 1)[0]
                size = int(((body.get("vectors") or {}).get("size")) or 8)
                with state.lock:
                    state.qdrant_collections[col] = {"dim": size, "points": {}}
                self._json(200, {"status": "ok", "result": True})
                return
            self._json(404, {"error": "not_found"})

        def do_DELETE(self):
            if state.qdrant_key and self.headers.get("api-key") != state.qdrant_key:
                self._json(401, {"status": {"error": "unauthorized"}})
                return
            if self.path.startswith("/collections/"):
                col = self.path.split("/collections/", 1)[1].split("?", 1)[0]
                with state.lock:
                    state.qdrant_collections.pop(col, None)
                self._json(200, {"status": "ok", "result": True})
                return
            self._json(404, {"error": "not_found"})

        def do_POST(self):
            length = int(self.headers.get("Content-Length", "0") or "0")
            raw_body = self.rfile.read(length) if length > 0 else b""

            # Docling 异步提交
            if self.path == "/docling/v1/convert/file/async":
                if self.headers.get("X-Api-Key") != state.docling_key:
                    self._json(401, {"detail": "unauthorized"})
                    return
                fields, files = _parse_multipart(self.headers.get("Content-Type", ""), raw_body)
                assert files, "multipart missing files"
                file_name, file_bytes = files[0]
                assert fields.get("target_type") == ["inbody"], fields
                assert set(fields.get("to_formats") or []) == {"md", "json"}, fields

                with state.lock:
                    state.post_counts_by_file[file_name] = state.post_counts_by_file.get(file_name, 0) + 1

                if file_name == "fault_submit_timeout.pdf" and state.fault_submit_timeout_active:
                    # 慢流响应超过单次请求超时 1s，触发 DOCLING_SUBMISSION_UNKNOWN + UNKNOWN
                    payload = json.dumps({"task_id": "late-submit-task", "task_status": "pending"}).encode("utf-8")
                    self.send_response(200)
                    self.send_header("Content-Type", "application/json")
                    self.send_header("Content-Length", str(len(payload)))
                    self.send_header("Connection", "close")
                    self.end_headers()
                    try:
                        for i in range(0, len(payload), 4):
                            self.wfile.write(payload[i : i + 4])
                            self.wfile.flush()
                            sleep(0.25)
                    except (BrokenPipeError, ConnectionResetError, OSError):
                        pass
                    self.close_connection = True
                    return

                sleep(0.025)
                result_doc = _build_docling_result_from_real_pdf(file_name, file_bytes, fields)
                tid = "dl-" + secrets.token_hex(5)
                with state.lock:
                    state.tasks[tid] = {"fileName": file_name, "result": result_doc}
                self._json(200, {"task_id": tid, "task_status": "pending"})
                return

            # OpenAI Embeddings
            if self.path == "/v1/embeddings":
                if self.headers.get("Authorization") != f"Bearer {state.embed_key}":
                    self._json(401, {"error": {"message": "bad key"}})
                    return
                body = json.loads(raw_body.decode("utf-8")) if raw_body else {}
                inputs = body.get("input") or []
                if isinstance(inputs, str):
                    inputs = [inputs]
                sleep(0.02)
                data = [
                    {"object": "embedding", "index": i, "embedding": state.embed_vector(str(item))}
                    for i, item in enumerate(inputs)
                ]
                self._json(
                    200,
                    {
                        "object": "list",
                        "model": str(body.get("model") or "local-embed"),
                        "data": data,
                        "usage": {"prompt_tokens": max(1, len(data) * 4), "total_tokens": max(1, len(data) * 4)},
                    },
                )
                return

            # Qdrant 检索与计数
            if "/points/search" in self.path:
                if state.qdrant_key and self.headers.get("api-key") != state.qdrant_key:
                    self._json(401, {"status": {"error": "unauthorized"}})
                    return
                body = json.loads(raw_body.decode("utf-8")) if raw_body else {}
                col = self.path.split("/collections/", 1)[1].split("/points/search", 1)[0]
                with state.lock:
                    col_data = state.qdrant_collections.get(col) or {"points": {}}
                    pts = list(col_data["points"].items())
                qvec = body.get("vector") or [0.0] * 8
                limit = int(body.get("limit") or 8)
                must = ((body.get("filter") or {}).get("must")) or []
                expected_doc = next((m["match"]["value"] for m in must if m.get("key") == "documentId"), None)
                expected_ver = next((m["match"]["value"] for m in must if m.get("key") == "sourceVersion"), None)
                scored = []
                for pid, pt in pts:
                    pl = pt.get("payload") or {}
                    if expected_doc is not None and pl.get("documentId") != expected_doc:
                        continue
                    if expected_ver is not None and int(pl.get("sourceVersion", -1)) != int(expected_ver):
                        continue
                    pvec = pt.get("vector") or []
                    dot = sum(float(a) * float(b) for a, b in zip(qvec, pvec))
                    na = sum(float(a) ** 2 for a in qvec) ** 0.5
                    nb = sum(float(b) ** 2 for b in pvec) ** 0.5
                    scored.append({"id": pid, "score": (dot / (na * nb)) if na and nb else 0.0})
                scored.sort(key=lambda x: -x["score"])
                self._json(200, {"status": "ok", "result": scored[:limit]})
                return

            if "/points/count" in self.path:
                if state.qdrant_key and self.headers.get("api-key") != state.qdrant_key:
                    self._json(401, {"status": {"error": "unauthorized"}})
                    return
                col = self.path.split("/collections/", 1)[1].split("/points/count", 1)[0]
                with state.lock:
                    cnt = len((state.qdrant_collections.get(col) or {"points": {}})["points"])
                self._json(200, {"status": "ok", "result": {"count": cnt}})
                return

            self._json(404, {"error": "not_found"})

    srv = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
    threading.Thread(target=srv.serve_forever, daemon=True).start()
    return srv


@contextmanager
def _managed_proc(cmd: list[str], cwd: Path, log_path: Path, env: dict[str, str]):
    with log_path.open("wb") as log_file:
        proc = subprocess.Popen(cmd, cwd=str(cwd), env=env, stdout=log_file, stderr=log_file)
        try:
            yield proc
        finally:
            if proc.poll() is None:
                proc.terminate()
                try:
                    proc.wait(timeout=10)
                except subprocess.TimeoutExpired:
                    proc.kill()


def _wait_ready(client: httpx.Client, proc: subprocess.Popen, log_path: Path, label: str) -> None:
    deadline = monotonic() + 50.0
    while monotonic() < deadline:
        if proc.poll() is not None:
            break
        try:
            if client.get("/api/health").status_code == 200:
                return
        except httpx.TransportError:
            pass
        sleep(0.2)
    tail = "\n".join(log_path.read_text(encoding="utf-8", errors="replace").splitlines()[-30:])
    raise RuntimeError(f"{label} 启动失败:\n{tail}")


def _wait_job_terminal(
    client: httpx.Client,
    kb_id: str,
    job_id: str,
    headers: dict[str, str],
    *,
    timeout_s: float = 25.0,
) -> dict[str, Any]:
    deadline = monotonic() + timeout_s
    last = None
    while monotonic() < deadline:
        r = client.get("/api/jobs", params={"resourceId": kb_id, "page": 1, "q": job_id}, headers=headers)
        assert r.status_code == 200, r.text
        items = r.json().get("items") or []
        matched = next((it for it in items if it["id"] == job_id), None)
        if matched:
            last = matched
            if matched["status"] in ("SUCCEEDED", "FAILED", "INTERRUPTED"):
                return matched
        sleep(0.12)
    raise AssertionError(f"等待任务 {job_id} 终态超时，最后状态: {last}")


def _extract_job_stage_timings(eng, log_path: Path, job_id: str) -> dict[str, Any]:
    """合并数据库 kb_job.operation_options_json.parser.timings 与后端 knowledge_index 日志，提取 6 段耗时。"""
    with eng.connect() as db:
        raw_opts = db.execute(
            text("SELECT operation_options_json FROM newplatform.kb_job WHERE id = :id"),
            {"id": job_id},
        ).scalar()
    opts = json.loads(raw_opts or "{}")
    parser_obj = opts.get("parser") or {}
    pt = parser_obj.get("timings") or {}

    log_text = log_path.read_text(encoding="utf-8", errors="replace")
    m = re.search(
        rf"knowledge_index jobId={re.escape(job_id)} outcome=SUCCEEDED "
        r"parseMs=(\d+) embedMs=(\d+) vectorMs=(\d+) commitMs=(\d+) elapsedMs=(\d+)",
        log_text,
    )
    assert m is not None, f"后端日志未找到任务 {job_id} 的 knowledge_index 分段耗时记录"
    return {
        "submitMs": int(pt.get("submitMs", 0)),
        "pollMs": int(pt.get("pollMs", 0)),
        "fetchMs": int(pt.get("fetchMs", 0)),
        "embedMs": int(m.group(2)),
        "vectorWriteMs": int(m.group(3)),
        "dbCommitMs": int(m.group(4)),
        "parseTotalMs": int(m.group(1)),
        "jobTotalMs": int(m.group(5)),
        "pollAttempts": int(pt.get("pollAttempts", 0)),
        "resultAttempts": int(pt.get("resultAttempts", 0)),
        "queryFailures": int(pt.get("queryFailures", 0)),
    }


def _read_job_parser_state(eng, job_id: str) -> dict[str, Any]:
    with eng.connect() as db:
        raw_opts = db.execute(
            text("SELECT operation_options_json FROM newplatform.kb_job WHERE id = :id"),
            {"id": job_id},
        ).scalar()
    opts = json.loads(raw_opts or "{}")
    return dict(opts.get("parser") or {})


def run_local_mode(pg_bin: Path, java_bin: Path, java_jar: Path) -> dict[str, Any]:
    assert (pg_bin / "initdb.exe").exists() or (pg_bin / "initdb").exists(), f"未找到 PostgreSQL: {pg_bin}"
    assert java_bin.exists(), f"未找到 Java 21: {java_bin}"
    assert java_jar.exists(), f"未找到 Java 基线 JAR: {java_jar}"

    fixtures = build_local_pdf_fixtures()
    docling_key = "dl-local-" + secrets.token_hex(6)
    embed_key = "sk-embed-" + secrets.token_hex(6)
    qdrant_key = "qd-local-" + secrets.token_hex(6)
    enc_key = base64.b64encode(secrets.token_bytes(32)).decode("ascii")

    state = LocalPipelineState(docling_key=docling_key, embed_key=embed_key, qdrant_key=qdrant_key)
    upstream = start_local_pipeline_servers(state)
    up_port = upstream.server_address[1]

    try:
        with TemporaryDirectory(prefix="np-pdf-local-") as tmp:
            root = Path(tmp).resolve()
            if sys.platform == "win32":
                subprocess.run(["icacls", str(root), "/grant", "Everyone:(OI)(CI)F", "/Q"], check=True, capture_output=True)

            pgdata = root / "pgdata"
            pw = secrets.token_urlsafe(18)
            pwfile = root / "pw"
            pwfile.write_text(pw + "\n", encoding="ascii")
            try:
                pg(
                    pg_bin,
                    "initdb",
                    "-D",
                    pgdata,
                    "--username=fixture",
                    "--auth=scram-sha-256",
                    "--encoding=UTF8",
                    "--no-locale",
                    "--pwfile=" + str(pwfile),
                )
            finally:
                pwfile.unlink(missing_ok=True)

            pg_port = free_port()
            subprocess.run(
                [
                    str(pg_bin / "pg_ctl"),
                    "-D",
                    str(pgdata),
                    "-l",
                    str(root / "pg.log"),
                    "-o",
                    f"-h 127.0.0.1 -p {pg_port} -c unix_socket_directories=",
                    "start",
                ],
                stdout=subprocess.DEVNULL,
                stderr=subprocess.DEVNULL,
                check=True,
            )

            eng = create_engine(
                URL.create("postgresql+psycopg", username="fixture", password=pw, host="127.0.0.1", port=pg_port, database="postgres")
            )
            try:
                with eng.connect().execution_options(isolation_level="AUTOCOMMIT") as conn:
                    conn.exec_driver_sql("CREATE SCHEMA newplatform")
                    conn.exec_driver_sql("CREATE ROLE misdb_gims NOLOGIN")
                    for sql_name in (
                        "newplatform_ddl.sql",
                        "017_http_request_capability.sql",
                        "018_conversational_http_request.sql",
                        "newplatform_runtime_dml.sql",
                    ):
                        conn.exec_driver_sql((ROOT / "db" / sql_name).read_text(encoding="utf-8"))

                cipher = CredentialCipher(enc_key)
                with eng.begin() as db:
                    for cname, secret_val in (
                        ("embed.apiKey", embed_key),
                        ("qdrant.apiKey", qdrant_key),
                    ):
                        db.execute(
                            text(
                                "INSERT INTO newplatform.platform_credential (name, encrypted_value, created_at, updated_at) "
                                "VALUES (:n, :v, now(), now())"
                            ),
                            {"n": cname, "v": cipher.encrypt(cname, secret_val)},
                        )

                cfg_path = root / "deployment-local.yml"
                cfg_path.write_text(
                    json.dumps(
                        {
                            "spring": {
                                "datasource": {
                                    "url": f"jdbc:postgresql://127.0.0.1:{pg_port}/postgres?currentSchema=newplatform",
                                    "username": "fixture",
                                    "password": pw,
                                }
                            },
                            "platform": {
                                "runtime-directory": str(root / "rt"),
                                "identity-mode": "simulated",
                                "credentials": {"encryption-key": enc_key},
                                "files": {"backend": "database"},
                                "knowledge": {
                                    "docling": {
                                        "base-url": f"http://127.0.0.1:{up_port}/docling",
                                        "api-key": docling_key,
                                        "request-timeout-seconds": 1,
                                        "poll-interval-millis": 120,
                                        "document-timeout": 1,
                                        "do-ocr": True,
                                        "force-ocr": False,
                                        "ocr-preset": "auto",
                                        "do-table-structure": True,
                                        "table-mode": "accurate",
                                    },
                                    "vector": {
                                        "type": "QDRANT",
                                        "url": f"http://127.0.0.1:{up_port}",
                                        "credential-ref": "DB:qdrant.apiKey",
                                    },
                                },
                            },
                        },
                        ensure_ascii=False,
                    ),
                    encoding="utf-8",
                )

                log_cfg_path = root / "uvicorn-log-config.json"
                log_cfg_path.write_text(
                    json.dumps(
                        {
                            "version": 1,
                            "disable_existing_loggers": False,
                            "formatters": {
                                "std": {"format": "%(asctime)s %(levelname)s %(name)s %(message)s"},
                            },
                            "handlers": {
                                "stderr": {
                                    "class": "logging.StreamHandler",
                                    "formatter": "std",
                                    "stream": "ext://sys.stderr",
                                }
                            },
                            "root": {"level": "INFO", "handlers": ["stderr"]},
                            "loggers": {
                                "uvicorn": {"level": "INFO", "handlers": ["stderr"], "propagate": False},
                                "uvicorn.access": {"level": "WARNING", "handlers": ["stderr"], "propagate": False},
                            },
                        },
                        ensure_ascii=False,
                    ),
                    encoding="utf-8",
                )

                base_env = {k: os.environ[k] for k in ("PATH", "SystemRoot", "WINDIR", "TEMP", "TMP") if k in os.environ}
                py_port = free_port()
                py_log = root / "python-backend.log"
                py_env = {
                    **base_env,
                    "NEWPLATFORM_PROFILE": "local",
                    "NEWPLATFORM_CONFIG_FILE": str(cfg_path),
                    "NEWPLATFORM_MODEL_ALLOWED_ORIGINS": f"http://127.0.0.1:{up_port}",
                }
                py_cmd = [
                    sys.executable,
                    "-m",
                    "uvicorn",
                    "main:create_app",
                    "--factory",
                    "--host",
                    "127.0.0.1",
                    "--port",
                    str(py_port),
                    "--log-config",
                    str(log_cfg_path),
                ]

                pdf_timings_report: list[dict[str, Any]] = []
                fault_report: dict[str, Any] = {}
                uploaded_file_meta: dict[str, dict[str, Any]] = {}

                with _managed_proc(py_cmd, ROOT / "server-python", py_log, py_env) as py_proc, httpx.Client(
                    base_url=f"http://127.0.0.1:{py_port}", timeout=30.0, trust_env=False
                ) as pc:
                    _wait_ready(pc, py_proc, py_log, "Python标准后端")
                    login_resp = pc.post("/api/auth/login", json={"userName": "star", "password": "star" + "agent"})
                    assert login_resp.status_code == 200, login_resp.text
                    session_cookie = login_resp.cookies.get("NP_SESSION")
                    assert session_cookie
                    hdr = {"Cookie": f"NP_SESSION={session_cookie}"}

                    # 创建并发布 Embedding 模型与 HEADING 分块知识库
                    emb_res = pc.post(
                        "/api/resources",
                        headers=hdr,
                        json={
                            "type": "MODEL",
                            "name": "PDF管道嵌入模型",
                            "ownerOrgId": "",
                            "config": {
                                "baseUrl": f"http://127.0.0.1:{up_port}/v1",
                                "model": "local-embed-8d",
                                "credentialRef": "DB:embed.apiKey",
                                "capabilities": ["EMBEDDING"],
                                "dimension": 8,
                            },
                        },
                    )
                    assert emb_res.status_code == 200, emb_res.text
                    emb_id = emb_res.json()["id"]
                    assert pc.post(f"/api/resources/{emb_id}/publish", headers=hdr).status_code == 200

                    kb_res = pc.post(
                        "/api/resources",
                        headers=hdr,
                        json={
                            "type": "KNOWLEDGE",
                            "name": "PDF专项验证知识库",
                            "ownerOrgId": "",
                            "config": {
                                "embeddingModelId": emb_id,
                                "chunkStrategy": "HEADING",
                                "chunkSize": 350,
                                "chunkOverlap": 40,
                            },
                        },
                    )
                    assert kb_res.status_code == 200, kb_res.text
                    kb_id = kb_res.json()["id"]
                    assert pc.post(f"/api/resources/{kb_id}/publish", headers=hdr).status_code == 200

                    # ---------------------------------------------------------
                    # 阶段 A：3 份真实结构 PDF（文字层 / 扫描件 / 16 页大 PDF）解析、索引与检索 + 6 段耗时采集
                    # ---------------------------------------------------------
                    for key in ("text_layer", "scanned_pdf", "large_pdf"):
                        fx = fixtures[key]
                        t_e2e = perf_counter()
                        up = pc.post(
                            "/api/files",
                            headers=hdr,
                            files={"file": (fx["fileName"], fx["bytes"], "application/pdf")},
                        )
                        assert up.status_code == 200, up.text
                        file_id = up.json()["id"]
                        doc_resp = pc.post(
                            f"/api/knowledge-spaces/{kb_id}/documents",
                            headers=hdr,
                            json={"fileId": file_id},
                        )
                        assert doc_resp.status_code == 200, doc_resp.text
                        doc_id = doc_resp.json()["id"]
                        job_id = doc_resp.json()["jobId"]

                        done_job = _wait_job_terminal(pc, kb_id, job_id, hdr)
                        assert done_job["status"] == "SUCCEEDED", done_job
                        e2e_ms = round((perf_counter() - t_e2e) * 1000)

                        stage_timings = _extract_job_stage_timings(eng, py_log, job_id)
                        # Python 端向量检索校验
                        s_resp = pc.post(
                            f"/api/knowledge-spaces/{kb_id}/search",
                            headers=hdr,
                            json={"query": fx["query"], "topK": 5},
                        )
                        assert s_resp.status_code == 200, s_resp.text
                        s_json = s_resp.json()
                        assert s_json["mode"] == "VECTOR", s_json
                        assert any(fx["expectToken"] in it["text"] for it in s_json["items"]), s_json

                        chunks_resp = pc.get(
                            f"/api/knowledge-spaces/{kb_id}/documents/{doc_id}/chunks",
                            headers=hdr,
                        )
                        assert chunks_resp.status_code == 200, chunks_resp.text
                        chunks_items = chunks_resp.json()
                        chunk_count = len(chunks_items) if isinstance(chunks_items, list) else len(chunks_items.get("items") or [])
                        assert chunk_count >= 2, (key, chunk_count)

                        uploaded_file_meta[key] = {
                            "fileId": file_id,
                            "documentId": doc_id,
                            "jobId": job_id,
                            "sha256": fx["sha256"],
                            "fileName": fx["fileName"],
                            "query": fx["query"],
                            "expectToken": fx["expectToken"],
                        }
                        pdf_timings_report.append(
                            {
                                "sample": key,
                                "kind": fx["kind"],
                                "fileName": fx["fileName"],
                                "bytes": len(fx["bytes"]),
                                "pages": fx["pages"],
                                "chunkCount": chunk_count,
                                "submitMs": stage_timings["submitMs"],
                                "pollMs": stage_timings["pollMs"],
                                "fetchMs": stage_timings["fetchMs"],
                                "embedMs": stage_timings["embedMs"],
                                "vectorWriteMs": stage_timings["vectorWriteMs"],
                                "dbCommitMs": stage_timings["dbCommitMs"],
                                "parseTotalMs": stage_timings["parseTotalMs"],
                                "jobTotalMs": stage_timings["jobTotalMs"],
                                "endToEndMs": e2e_ms,
                                "pythonVectorHit": True,
                            }
                        )

                    # ---------------------------------------------------------
                    # 阶段 B：4 类超时与瞬时 503 故障注入 + 重试恢复验证
                    # ---------------------------------------------------------
                    # B1. 瞬时 503（poll 第 1 次 503 + result 第 1 次 503 -> 自动重试恢复成功，POST 仅 1 次）
                    pdf_503 = build_text_layer_pdf([["Transient 503 Recovery Sample", "Marker: FAULT-503-RECOVERED"]])
                    f_503 = pc.post("/api/files", headers=hdr, files={"file": ("fault_transient_503.pdf", pdf_503, "application/pdf")}).json()["id"]
                    d_503 = pc.post(f"/api/knowledge-spaces/{kb_id}/documents", headers=hdr, json={"fileId": f_503}).json()
                    j_503 = _wait_job_terminal(pc, kb_id, d_503["jobId"], hdr)
                    assert j_503["status"] == "SUCCEEDED", j_503
                    assert state.post_counts_by_file.get("fault_transient_503.pdf") == 1
                    t_503 = _extract_job_stage_timings(eng, py_log, d_503["jobId"])
                    assert t_503["queryFailures"] >= 2, t_503
                    fault_report["transient503Recovery"] = {
                        "status": "PASSED",
                        "postCount": state.post_counts_by_file["fault_transient_503.pdf"],
                        "queryFailures": t_503["queryFailures"],
                        "submitMs": t_503["submitMs"],
                        "pollMs": t_503["pollMs"],
                        "fetchMs": t_503["fetchMs"],
                    }

                    # B2. 提交超时（慢流超 1s -> FAILED DOCLING_SUBMISSION_UNKNOWN + state=UNKNOWN -> /retry 409 防重发）
                    pdf_sub_to = build_text_layer_pdf([["Submit Timeout Guardrail Sample"]])
                    f_sub_to = pc.post("/api/files", headers=hdr, files={"file": ("fault_submit_timeout.pdf", pdf_sub_to, "application/pdf")}).json()["id"]
                    d_sub_to = pc.post(f"/api/knowledge-spaces/{kb_id}/documents", headers=hdr, json={"fileId": f_sub_to}).json()
                    j_sub_to = _wait_job_terminal(pc, kb_id, d_sub_to["jobId"], hdr)
                    assert j_sub_to["status"] == "FAILED" and j_sub_to["errorCode"] == "DOCLING_SUBMISSION_UNKNOWN", j_sub_to
                    ps_sub_to = _read_job_parser_state(eng, d_sub_to["jobId"])
                    assert ps_sub_to.get("state") == "UNKNOWN", ps_sub_to
                    retry_sub_to = pc.post(f"/api/knowledge-spaces/{kb_id}/documents/{d_sub_to['id']}/retry", headers=hdr)
                    assert retry_sub_to.status_code == 409 and retry_sub_to.json()["code"] == "DOCLING_SUBMISSION_UNKNOWN", retry_sub_to.text
                    assert state.post_counts_by_file.get("fault_submit_timeout.pdf") == 1
                    fault_report["submitTimeoutGuardrail"] = {
                        "status": "PASSED",
                        "jobErrorCode": j_sub_to["errorCode"],
                        "persistedParserState": ps_sub_to.get("state"),
                        "retryStatus": retry_sub_to.status_code,
                        "retryCode": retry_sub_to.json()["code"],
                        "postCount": state.post_counts_by_file["fault_submit_timeout.pdf"],
                    }

                    # B3. 轮询超时（持续 pending 超预算 -> FAILED DOCLING_TIMEOUT 保留 taskId -> 恢复后 /retry 续查原 taskId 且不重发 POST）
                    pdf_poll_to = build_text_layer_pdf([["Poll Timeout Resume Sample", "Marker: FAULT-POLL-RECOVERED"]])
                    f_poll_to = pc.post("/api/files", headers=hdr, files={"file": ("fault_poll_timeout.pdf", pdf_poll_to, "application/pdf")}).json()["id"]
                    d_poll_to = pc.post(f"/api/knowledge-spaces/{kb_id}/documents", headers=hdr, json={"fileId": f_poll_to}).json()
                    j_poll_to = _wait_job_terminal(pc, kb_id, d_poll_to["jobId"], hdr)
                    assert j_poll_to["status"] == "FAILED" and j_poll_to["errorCode"] == "DOCLING_TIMEOUT", j_poll_to
                    ps_poll_to = _read_job_parser_state(eng, d_poll_to["jobId"])
                    orig_poll_tid = ps_poll_to.get("taskId")
                    assert orig_poll_tid, ps_poll_to
                    state.fault_poll_timeout_active = False
                    retry_poll = pc.post(f"/api/knowledge-spaces/{kb_id}/documents/{d_poll_to['id']}/retry", headers=hdr)
                    assert retry_poll.status_code == 200, retry_poll.text
                    j_poll_ok = _wait_job_terminal(pc, kb_id, retry_poll.json()["id"], hdr)
                    assert j_poll_ok["status"] == "SUCCEEDED", j_poll_ok
                    assert state.post_counts_by_file.get("fault_poll_timeout.pdf") == 1
                    ps_poll_ok = _read_job_parser_state(eng, retry_poll.json()["id"])
                    assert ps_poll_ok.get("taskId") == orig_poll_tid
                    s_poll = pc.post(f"/api/knowledge-spaces/{kb_id}/search", headers=hdr, json={"query": "FAULT-POLL-RECOVERED", "topK": 5}).json()
                    assert any("FAULT-POLL-RECOVERED" in it["text"] for it in s_poll["items"]), s_poll
                    fault_report["pollTimeoutAndResume"] = {
                        "status": "PASSED",
                        "initialErrorCode": j_poll_to["errorCode"],
                        "resumedTaskId": orig_poll_tid,
                        "retryFinalStatus": j_poll_ok["status"],
                        "postCount": state.post_counts_by_file["fault_poll_timeout.pdf"],
                        "vectorRecallAfterResume": True,
                    }

                    # B4. 取回超时（poll=success 但 result 超时 -> FAILED DOCLING_TIMEOUT -> 恢复后 /retry 续查原 taskId 直接取回成功）
                    pdf_fetch_to = build_text_layer_pdf([["Fetch Timeout Resume Sample", "Marker: FAULT-FETCH-RECOVERED"]])
                    f_fetch_to = pc.post("/api/files", headers=hdr, files={"file": ("fault_fetch_timeout.pdf", pdf_fetch_to, "application/pdf")}).json()["id"]
                    d_fetch_to = pc.post(f"/api/knowledge-spaces/{kb_id}/documents", headers=hdr, json={"fileId": f_fetch_to}).json()
                    j_fetch_to = _wait_job_terminal(pc, kb_id, d_fetch_to["jobId"], hdr)
                    assert j_fetch_to["status"] == "FAILED" and j_fetch_to["errorCode"] == "DOCLING_TIMEOUT", j_fetch_to
                    ps_fetch_to = _read_job_parser_state(eng, d_fetch_to["jobId"])
                    orig_fetch_tid = ps_fetch_to.get("taskId")
                    assert orig_fetch_tid and ps_fetch_to.get("state") == "success", ps_fetch_to
                    state.fault_fetch_timeout_active = False
                    retry_fetch = pc.post(f"/api/knowledge-spaces/{kb_id}/documents/{d_fetch_to['id']}/retry", headers=hdr)
                    assert retry_fetch.status_code == 200, retry_fetch.text
                    j_fetch_ok = _wait_job_terminal(pc, kb_id, retry_fetch.json()["id"], hdr)
                    assert j_fetch_ok["status"] == "SUCCEEDED", j_fetch_ok
                    assert state.post_counts_by_file.get("fault_fetch_timeout.pdf") == 1
                    s_fetch = pc.post(f"/api/knowledge-spaces/{kb_id}/search", headers=hdr, json={"query": "FAULT-FETCH-RECOVERED", "topK": 5}).json()
                    assert any("FAULT-FETCH-RECOVERED" in it["text"] for it in s_fetch["items"]), s_fetch
                    fault_report["fetchTimeoutAndResume"] = {
                        "status": "PASSED",
                        "initialErrorCode": j_fetch_to["errorCode"],
                        "initialParserState": ps_fetch_to.get("state"),
                        "resumedTaskId": orig_fetch_tid,
                        "retryFinalStatus": j_fetch_ok["status"],
                        "postCount": state.post_counts_by_file["fault_fetch_timeout.pdf"],
                        "vectorRecallAfterResume": True,
                    }

                    # 核验 Python 日志中绝不泄露 Docling API Key
                    py_log_text = py_log.read_text(encoding="utf-8", errors="replace")
                    assert docling_key not in py_log_text, "Python 后端日志泄露了 Docling API Key"

                # ---------------------------------------------------------
                # 阶段 C：启动 Java 21 基线 JAR 回滚读取（复用同一临时 PG 与回环 Qdrant/Embedding）
                # ---------------------------------------------------------
                java_port = free_port()
                java_log = root / "java-rollback.log"
                java_cmd = [
                    str(java_bin),
                    "-jar",
                    str(java_jar),
                    "--spring.profiles.active=local",
                    "--spring.config.location=" + cfg_path.as_uri(),
                    "--server.address=127.0.0.1",
                    "--server.port=" + str(java_port),
                ]
                java_rollback: dict[str, Any] = {"jarPath": str(java_jar), "samples": {}}
                with _managed_proc(java_cmd, root, java_log, base_env) as jp, httpx.Client(
                    base_url=f"http://127.0.0.1:{java_port}", timeout=30.0, trust_env=False
                ) as jc:
                    _wait_ready(jc, jp, java_log, "Java 21 回滚读取实例")
                    me_java = jc.get("/api/auth/me", headers=hdr)
                    assert me_java.status_code == 200 and me_java.json()["userId"] == "star", me_java.text
                    java_rollback["sessionCookieCompatible"] = True

                    docs_java = jc.get(f"/api/knowledge-spaces/{kb_id}/documents", headers=hdr)
                    assert docs_java.status_code == 200, docs_java.text
                    doc_list = docs_java.json()
                    if isinstance(doc_list, dict):
                        doc_list = doc_list.get("items") or []
                    indexed_ids = {d["id"] for d in doc_list if d.get("status") == "INDEXED"}

                    for key, meta in uploaded_file_meta.items():
                        assert meta["documentId"] in indexed_ids, (key, indexed_ids)
                        dl = jc.get(f"/api/files/{meta['fileId']}/download", headers=hdr)
                        assert dl.status_code == 200, dl.text
                        assert sha256(dl.content).hexdigest() == meta["sha256"], f"{key} 原件 SHA-256 不一致"
                        sr = jc.post(
                            f"/api/knowledge-spaces/{kb_id}/search",
                            headers=hdr,
                            json={"query": meta["query"], "topK": 5},
                        )
                        assert sr.status_code == 200, sr.text
                        sr_json = sr.json()
                        hit = any(meta["expectToken"] in it["text"] for it in sr_json.get("items") or [])
                        assert hit, (key, sr_json)
                        java_rollback["samples"][key] = {
                            "indexedInJava": True,
                            "downloadSha256Match": True,
                            "vectorSearchMode": sr_json.get("mode"),
                            "vectorRecallHit": hit,
                        }

                    # 验证故障重试恢复的 PDF 同样在 Java 21 端可读可检索
                    for marker in ("FAULT-503-RECOVERED", "FAULT-POLL-RECOVERED", "FAULT-FETCH-RECOVERED"):
                        sr_f = jc.post(f"/api/knowledge-spaces/{kb_id}/search", headers=hdr, json={"query": marker, "topK": 5})
                        assert sr_f.status_code == 200 and any(marker in it["text"] for it in sr_f.json().get("items") or []), (marker, sr_f.text)
                    java_rollback["recoveredFaultPdfsReadableInJava"] = True

                    audit_java = jc.get("/api/operations/audit-integrity", headers=hdr)
                    assert audit_java.status_code == 200, audit_java.text
                    java_rollback["auditIntegrityStatus"] = audit_java.status_code

                return {
                    "mode": "local_simulated",
                    "realNonprodVerified": False,
                    "disclaimer": "本模式仅使用独立临时 PostgreSQL 与本地回环模拟 Docling/Embedding/Qdrant 替身，验证代码逻辑与 Java 21 回滚兼容，不代表真实非生产外部系统联调通过。",
                    "pdfPipelineTimings": pdf_timings_report,
                    "faultInjectionAndRecovery": fault_report,
                    "java21RollbackRead": java_rollback,
                }
            finally:
                eng.dispose()
                subprocess.run(
                    [str(pg_bin / "pg_ctl"), "-D", str(pgdata), "-m", "fast", "stop"],
                    stdout=subprocess.DEVNULL,
                    stderr=subprocess.DEVNULL,
                    check=False,
                )
    finally:
        upstream.shutdown()
        upstream.server_close()


# =============================================================================
# 3. 真实非生产联调模式（--mode nonprod --config <已授权非生产配置>）
# =============================================================================


def _load_authorized_nonprod_config(config_path: str | None) -> tuple[dict[str, Any], str]:
    if not config_path:
        return {}, "未指定 --config 已授权非生产配置文件"
    p = Path(config_path).resolve()
    if p.name.lower() in FORBIDDEN_CONFIG_BASENAMES:
        raise SystemExit(f"安全拒绝：禁止读取私有或生产配置文件 {p.name}，请提供明确授权的脱敏非生产配置文件。")
    if not p.exists():
        raise SystemExit(f"错误：指定的非生产配置文件不存在：{p}")
    raw = p.read_text(encoding="utf-8")
    try:
        data = json.loads(raw)
    except ValueError:
        try:
            import yaml  # type: ignore
        except ImportError as exc:
            raise SystemExit("解析 YAML 配置需要 PyYAML，或请提供 JSON 格式非生产配置。") from exc
        data = yaml.safe_load(raw) or {}
    if not isinstance(data, dict):
        raise SystemExit("非生产配置文件顶层必须为对象（mapping）。")
    return data, str(p)


def _cfg_get(cfg: dict[str, Any], *keys: str, env_key: str = "") -> str:
    cur: Any = cfg
    for k in keys:
        if isinstance(cur, dict) and k in cur:
            cur = cur[k]
        else:
            cur = None
            break
    if cur is not None and str(cur).strip():
        return str(cur).strip()
    if env_key:
        val = os.environ.get(env_key, "").strip()
        if val:
            return val
    return ""


def _skipped(system: str, missing: list[str], note: str) -> dict[str, Any]:
    return {
        "system": system,
        "status": "SKIPPED_NO_AUTHORIZED_ENV",
        "missingRequirements": missing,
        "detail": note,
    }


def run_nonprod_mode(config_path: str | None) -> dict[str, Any]:
    cfg, cfg_source = _load_authorized_nonprod_config(config_path)
    results: list[dict[str, Any]] = []

    # 1. UserHub
    uh_url = _cfg_get(cfg, "userhub", "baseUrl", env_key="NONPROD_USERHUB_BASE_URL").rstrip("/")
    uh_auth = _cfg_get(cfg, "userhub", "authentication", env_key="NONPROD_USERHUB_AUTHENTICATION") or "bearer"
    uh_token = _cfg_get(cfg, "userhub", "token", env_key="NONPROD_USERHUB_TOKEN")
    uh_sample_user = _cfg_get(cfg, "userhub", "sampleUserName", env_key="NONPROD_USERHUB_SAMPLE_USER")
    uh_missing = []
    if not uh_url:
        uh_missing.append("userhub.baseUrl / NONPROD_USERHUB_BASE_URL")
    if uh_auth.lower() == "bearer" and not uh_token:
        uh_missing.append("userhub.token / NONPROD_USERHUB_TOKEN")
    if not uh_sample_user:
        uh_missing.append("userhub.sampleUserName（脱敏测试账号）")
    if uh_missing:
        results.append(_skipped("UserHub", uh_missing, "缺少已授权非生产 UserHub 地址、鉴权凭证或脱敏测试账号"))
    else:
        try:
            headers = {"Authorization": f"Bearer {uh_token}"} if uh_auth.lower() == "bearer" else {}
            with httpx.Client(timeout=15.0, follow_redirects=False, trust_env=False) as c:
                r = c.post(
                    f"{uh_url}/userhub/rest/selectPageQuery",
                    headers=headers,
                    json={"userName": uh_sample_user, "page": 1, "size": 5},
                )
            ok = r.status_code == 200 and isinstance(r.json(), dict)
            results.append(
                {
                    "system": "UserHub",
                    "status": "PASSED" if ok else "FAILED",
                    "httpStatus": r.status_code,
                    "detail": "非生产 UserHub 人员查询探活完成" if ok else f"HTTP {r.status_code}",
                }
            )
        except Exception as exc:
            results.append({"system": "UserHub", "status": "FAILED", "detail": f"连接异常: {type(exc).__name__}"})

    # 2. SSO（外部票据校验）
    sso_url = _cfg_get(cfg, "sso", "verifyUrl", env_key="NONPROD_SSO_VERIFY_URL")
    sso_entry = _cfg_get(cfg, "sso", "entry", env_key="NONPROD_SSO_ENTRY")
    sso_ticket = _cfg_get(cfg, "sso", "sampleTicket", env_key="NONPROD_SSO_SAMPLE_TICKET")
    sso_missing = [
        lbl
        for val, lbl in (
            (sso_url, "sso.verifyUrl / NONPROD_SSO_VERIFY_URL"),
            (sso_entry, "sso.entry / NONPROD_SSO_ENTRY"),
            (sso_ticket, "sso.sampleTicket（脱敏非生产一次性测试票据）"),
        )
        if not val
    ]
    if sso_missing:
        results.append(_skipped("SSO", sso_missing, "缺少已授权非生产 SSO 票据校验地址、入口标识或脱敏测试票据"))
    else:
        try:
            with httpx.Client(timeout=15.0, follow_redirects=False, trust_env=False) as c:
                r = c.post(sso_url, json={"entry": sso_entry, "ticket": sso_ticket})
            results.append(
                {
                    "system": "SSO",
                    "status": "PASSED" if r.status_code == 200 else "FAILED",
                    "httpStatus": r.status_code,
                    "detail": "非生产 SSO 票据校验接口响应完成",
                }
            )
        except Exception as exc:
            results.append({"system": "SSO", "status": "FAILED", "detail": f"连接异常: {type(exc).__name__}"})

    # 3. GIMS（投资项目权限与附件）
    gims_url = _cfg_get(cfg, "gims", "baseUrl", env_key="NONPROD_GIMS_BASE_URL").rstrip("/")
    gims_ak = _cfg_get(cfg, "gims", "ak", env_key="NONPROD_GIMS_AK")
    gims_sk = _cfg_get(cfg, "gims", "sk", env_key="NONPROD_GIMS_SK")
    gims_user = _cfg_get(cfg, "gims", "sampleUserName", env_key="NONPROD_GIMS_SAMPLE_USER")
    gims_missing = [
        lbl
        for val, lbl in (
            (gims_url, "gims.baseUrl / NONPROD_GIMS_BASE_URL"),
            (gims_ak, "gims.ak / NONPROD_GIMS_AK"),
            (gims_sk, "gims.sk / NONPROD_GIMS_SK"),
            (gims_user, "gims.sampleUserName（脱敏非生产测试账号）"),
        )
        if not val
    ]
    if gims_missing:
        results.append(_skipped("GIMS", gims_missing, "缺少已授权非生产 GIMS 地址、签名 AK/SK 或脱敏测试账号"))
    else:
        try:
            from service.knowledge_extras import InvestmentProjectClient

            gims_client = InvestmentProjectClient(base_url=gims_url, ak=gims_ak, sk=gims_sk)
            projs = gims_client.allowed_projects(gims_user)
            results.append(
                {
                    "system": "GIMS",
                    "status": "PASSED",
                    "detail": f"非生产 GIMS 权限查询成功，授权项目数={len(projs)}",
                }
            )
        except Exception as exc:
            results.append({"system": "GIMS", "status": "FAILED", "detail": f"调用失败: {type(exc).__name__}"})

    # 4. MIMS（金属监督附件）
    mims_url = _cfg_get(cfg, "mims", "baseUrl", env_key="NONPROD_MIMS_BASE_URL").rstrip("/")
    mims_since = _cfg_get(cfg, "mims", "sampleSinceDate", env_key="NONPROD_MIMS_SAMPLE_SINCE")
    mims_missing = [
        lbl
        for val, lbl in (
            (mims_url, "mims.baseUrl / NONPROD_MIMS_BASE_URL"),
            (mims_since, "mims.sampleSinceDate（脱敏查询起始时间，如 2026-01-01 00:00:00）"),
        )
        if not val
    ]
    if mims_missing:
        results.append(_skipped("MIMS", mims_missing, "缺少已授权非生产 MIMS 地址或脱敏测试时间窗"))
    else:
        try:
            with httpx.Client(timeout=15.0, follow_redirects=False, trust_env=False) as c:
                r = c.post(f"{mims_url}/mims/rest/open/attachments/list", json={"page": 1, "date": mims_since})
            ok = r.status_code == 200
            results.append(
                {
                    "system": "MIMS",
                    "status": "PASSED" if ok else "FAILED",
                    "httpStatus": r.status_code,
                    "detail": "非生产 MIMS 附件清单查询完成",
                }
            )
        except Exception as exc:
            results.append({"system": "MIMS", "status": "FAILED", "detail": f"连接异常: {type(exc).__name__}"})

    # 5. 模型网关（LLM / Embedding）
    mg_url = _cfg_get(cfg, "modelGateway", "baseUrl", env_key="NONPROD_MODEL_BASE_URL").rstrip("/")
    mg_key = _cfg_get(cfg, "modelGateway", "apiKey", env_key="NONPROD_MODEL_API_KEY")
    mg_embed = _cfg_get(cfg, "modelGateway", "embeddingModel", env_key="NONPROD_MODEL_EMBEDDING")
    mg_missing = [
        lbl
        for val, lbl in (
            (mg_url, "modelGateway.baseUrl / NONPROD_MODEL_BASE_URL"),
            (mg_key, "modelGateway.apiKey / NONPROD_MODEL_API_KEY"),
            (mg_embed, "modelGateway.embeddingModel / NONPROD_MODEL_EMBEDDING"),
        )
        if not val
    ]
    if mg_missing:
        results.append(_skipped("ModelGateway", mg_missing, "缺少已授权非生产模型网关地址、密钥或脱敏测试模型名"))
    else:
        try:
            embed_url = mg_url if mg_url.endswith("/embeddings") else f"{mg_url}/embeddings"
            t0 = perf_counter()
            with httpx.Client(timeout=20.0, follow_redirects=False, trust_env=False) as c:
                r = c.post(
                    embed_url,
                    headers={"Authorization": f"Bearer {mg_key}"},
                    json={"model": mg_embed, "input": ["非生产连通性脱敏探针"]},
                )
            embed_ms = round((perf_counter() - t0) * 1000)
            body = r.json() if r.status_code == 200 else {}
            dim = len(((body.get("data") or [{}])[0]).get("embedding") or []) if r.status_code == 200 else 0
            results.append(
                {
                    "system": "ModelGateway",
                    "status": "PASSED" if (r.status_code == 200 and dim > 0) else "FAILED",
                    "httpStatus": r.status_code,
                    "embedMs": embed_ms,
                    "dimension": dim,
                    "detail": f"Embedding 维度={dim}" if dim > 0 else f"HTTP {r.status_code}",
                }
            )
        except Exception as exc:
            results.append({"system": "ModelGateway", "status": "FAILED", "detail": f"连接异常: {type(exc).__name__}"})

    # 6. 向量库
    vec_type = _cfg_get(cfg, "vectorStore", "type", env_key="NONPROD_VECTOR_TYPE").upper()
    vec_url = _cfg_get(cfg, "vectorStore", "url", env_key="NONPROD_VECTOR_URL").rstrip("/")
    vec_key = _cfg_get(cfg, "vectorStore", "apiKey", env_key="NONPROD_VECTOR_API_KEY")
    vec_missing = [
        lbl
        for val, lbl in (
            (vec_type, "vectorStore.type / NONPROD_VECTOR_TYPE (QDRANT/MILVUS/WEAVIATE/PGVECTOR/ELASTICSEARCH)"),
            (vec_url, "vectorStore.url / NONPROD_VECTOR_URL"),
        )
        if not val
    ]
    if vec_missing:
        results.append(_skipped("VectorStore", vec_missing, "缺少已授权非生产向量库类型或连接地址"))
    else:
        try:
            if vec_type == "QDRANT":
                headers = {"api-key": vec_key} if vec_key else {}
                with httpx.Client(timeout=15.0, follow_redirects=False, trust_env=False) as c:
                    r = c.get(f"{vec_url}/collections", headers=headers)
                results.append(
                    {
                        "system": "VectorStore",
                        "status": "PASSED" if r.status_code == 200 else "FAILED",
                        "vectorType": vec_type,
                        "httpStatus": r.status_code,
                        "detail": "非生产 Qdrant /collections 只读探活完成",
                    }
                )
            else:
                results.append(
                    {
                        "system": "VectorStore",
                        "status": "SKIPPED_NO_AUTHORIZED_ENV",
                        "missingRequirements": [f"针对 {vec_type} 的非生产受控测试集合授权"],
                        "detail": f"已提供类型 {vec_type}，但需在授权非生产库上指定隔离测试集合再执行写入验证",
                    }
                )
        except Exception as exc:
            results.append({"system": "VectorStore", "status": "FAILED", "detail": f"连接异常: {type(exc).__name__}"})

    # 7. Docling（含真实 PDF 与超时重试探针）
    dl_url = _cfg_get(cfg, "docling", "baseUrl", env_key="NONPROD_DOCLING_BASE_URL").rstrip("/")
    dl_key = _cfg_get(cfg, "docling", "apiKey", env_key="NONPROD_DOCLING_API_KEY")
    if not dl_url:
        results.append(
            _skipped(
                "Docling",
                ["docling.baseUrl / NONPROD_DOCLING_BASE_URL", "docling.apiKey（如服务要求鉴权）"],
                "缺少已授权非生产 Docling 服务基地址，未发起外部真实 PDF 提交",
            )
        )
    else:
        try:
            fixtures = build_local_pdf_fixtures()
            dl_settings = DoclingSettings(
                base_url=dl_url,
                api_key=dl_key,
                request_timeout_seconds=30,
                poll_interval_millis=1500,
                document_timeout=180,
                do_ocr=True,
                force_ocr=False,
                table_mode="accurate",
            )
            dl_parser = DoclingParser(dl_settings)
            dl_timings: dict[str, Any] = {}
            segs = dl_parser.parse(
                fixtures["text_layer"]["bytes"],
                "nonprod_synthetic_text.pdf",
                "application/pdf",
                headings=True,
                timings_out=dl_timings,
            )
            ok = bool(segs) and any("PDF-TEXT-400MW" in s.text for s in segs)
            results.append(
                {
                    "system": "Docling",
                    "status": "PASSED" if ok else "FAILED",
                    "segments": len(segs),
                    "timings": dl_timings,
                    "detail": "非生产 Docling 真实文字层 PDF 解析完成" if ok else "解析正文未命中预期标记",
                }
            )
        except SessionError as exc:
            results.append({"system": "Docling", "status": "FAILED", "errorCode": exc.code, "detail": exc.message})
        except Exception as exc:
            results.append({"system": "Docling", "status": "FAILED", "detail": f"调用异常: {type(exc).__name__}"})

    passed = sum(1 for r in results if r["status"] == "PASSED")
    failed = sum(1 for r in results if r["status"] == "FAILED")
    skipped = sum(1 for r in results if r["status"] == "SKIPPED_NO_AUTHORIZED_ENV")

    return {
        "mode": "nonprod",
        "configSource": cfg_source,
        "realNonprodVerified": (passed == len(results) and failed == 0 and skipped == 0),
        "summary": {
            "total": len(results),
            "passed": passed,
            "failed": failed,
            "skippedNoAuthorizedEnv": skipped,
        },
        "systems": results,
    }


def _print_local_timings_table(rows: list[dict[str, Any]]) -> None:
    print("\n=== 本地模拟 PDF 全链路 6 段耗时实测表（单位：ms） ===")
    header = f"{'样本类型':<18} {'页数':>4} {'切片':>4} {'submit':>7} {'poll':>7} {'fetch':>7} {'embed':>7} {'vecWr':>7} {'dbCmt':>7} {'E2E':>7}"
    print(header)
    print("-" * len(header))
    for r in rows:
        print(
            f"{r['kind']:<16} {r['pages']:>4} {r['chunkCount']:>4} "
            f"{r['submitMs']:>7} {r['pollMs']:>7} {r['fetchMs']:>7} "
            f"{r['embedMs']:>7} {r['vectorWriteMs']:>7} {r['dbCommitMs']:>7} {r['endToEndMs']:>7}"
        )


def main() -> int:
    ap = argparse.ArgumentParser(description="双模式非生产联调与真实 PDF 解析/超时/回滚验证脚本")
    ap.add_argument("--mode", choices=("local", "nonprod"), default="local", help="运行模式：local 或 nonprod")
    ap.add_argument("--config", default=None, help="nonprod 模式下的已授权脱敏非生产配置文件路径（YAML/JSON）")
    ap.add_argument("--pg-bin", default=str(DEFAULT_PG_BIN), help="PostgreSQL bin 目录（仅 local 模式）")
    ap.add_argument("--java-bin", default=str(DEFAULT_JAVA_BIN), help="Java 21 可执行文件路径（仅 local 模式）")
    ap.add_argument("--java-jar", default=str(DEFAULT_JAVA_JAR), help="Java 21 基线 JAR 路径（仅 local 模式）")
    ap.add_argument("--output-json", default=None, help="可选：将结构化验证报告写入指定 JSON 文件")
    args = ap.parse_args()

    if args.mode == "local":
        report = run_local_mode(Path(args.pg_bin), Path(args.java_bin), Path(args.java_jar))
        _print_local_timings_table(report["pdfPipelineTimings"])
        print("\nLOCAL_PIPELINE_REPORT_JSON=" + json.dumps(report, ensure_ascii=False, indent=2))
        exit_code = 0
    else:
        report = run_nonprod_mode(args.config)
        print("\nNONPROD_INTEGRATION_REPORT_JSON=" + json.dumps(report, ensure_ascii=False, indent=2))
        exit_code = 1 if report["summary"]["failed"] > 0 else 0

    if args.output_json:
        out_path = Path(args.output_json)
        out_path.parent.mkdir(parents=True, exist_ok=True)
        out_path.write_text(json.dumps(report, ensure_ascii=False, indent=2), encoding="utf-8")
    return exit_code


if __name__ == "__main__":
    raise SystemExit(main())
