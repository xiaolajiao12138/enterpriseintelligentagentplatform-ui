"""Docling 真实 PDF 解析、超时判定、重试语义与分段耗时专项单元测试。

覆盖范围：
1. 真实结构 PDF 样本构造与 pypdf 校验（真实文字层 PDF、纯图片扫描件 PDF、多页大 PDF）。
2. DoclingSettings.from_env 空环境变量回退与参数校验。
3. 提交超时（含慢流 trickle 突破单次超时限制）-> 502 DOCLING_SUBMISSION_UNKNOWN + UNKNOWN 禁盲目重发；
   未建连（ConnectError / socket.gaierror）-> 502 DOCLING_UNAVAILABLE + NOT_SUBMITTED 允许重试。
4. 轮询超时 -> 504 DOCLING_TIMEOUT（保留 taskId，预算收敛不拖长）-> 显式续查原任务恢复成功（仅 1 次 POST）。
5. 取回超时 -> 504 DOCLING_TIMEOUT（operation=result, lastStatus=success）-> 显式续查原任务直接取回成功。
6. 瞬时 503 故障注入（poll 503 + result 503）-> 不重发 POST，同任务自动重试恢复成功。
7. 大 PDF 响应超 max_response_bytes -> 422 DOCUMENT_LIMIT_EXCEEDED 直接终止不反复下载。
8. 全链路结构化分段耗时（submitMs / pollMs / fetchMs / totalMs）写入 progress.timings、last_timings、timings_out 与日志，且不泄露 API Key 或响应隐私正文。
"""

from __future__ import annotations

from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import io
import json
import logging
import socket
import threading
import time
import unittest
import zlib

import httpx
from pypdf import PdfReader

from service.docling_parser import (
    DoclingParser,
    DoclingSettings,
    check_docling_retry_state,
    extract_docling_content,
    parse_knowledge_document,
)
from service.local_session import SessionError


def _pdf_escape(text: str) -> str:
    return text.replace("\\", "\\\\").replace("(", "\\(").replace(")", "\\)")


def build_text_layer_pdf(pages_lines: list[list[str]]) -> bytes:
    """构造标准 PDF 1.4 真实文字层文档（含合法 xref/trailer，可被 pypdf 正常提取每页正文）。"""
    objects: list[bytes] = []
    # 1: Catalog, 2: Pages, 3: Helvetica Font
    objects.append(b"<< /Type /Catalog /Pages 2 0 R >>")
    page_ids: list[int] = []
    objects.append(b"")  # 占位，稍后回填 Pages
    objects.append(b"<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica >>")

    for lines in pages_lines:
        stream_cmds = ["BT", "/F1 12 Tf", "50 760 Td", "16 TL"]
        for idx, line in enumerate(lines):
            escaped = _pdf_escape(line)
            if idx == 0:
                stream_cmds.append(f"({escaped}) Tj")
            else:
                stream_cmds.append(f"T* ({escaped}) Tj")
        stream_cmds.append("ET")
        stream_bytes = "\n".join(stream_cmds).encode("latin-1")
        content_obj_id = len(objects) + 1
        objects.append(
            f"<< /Length {len(stream_bytes)} >>\nstream\n".encode("ascii")
            + stream_bytes
            + b"\nendstream"
        )
        page_obj_id = len(objects) + 1
        page_ids.append(page_obj_id)
        objects.append(
            f"<< /Type /Page /Parent 2 0 R /MediaBox [0 0 612 792] "
            f"/Resources << /Font << /F1 3 0 R >> >> /Contents {content_obj_id} 0 R >>".encode("ascii")
        )

    kids = " ".join(f"{pid} 0 R" for pid in page_ids)
    objects[1] = f"<< /Type /Pages /Kids [{kids}] /Count {len(page_ids)} >>".encode("ascii")
    return _assemble_pdf(objects)


def build_scanned_image_pdf(page_count: int = 2, width: int = 64, height: int = 48) -> bytes:
    """构造标准 PDF 1.4 纯图片扫描件（无文字层，每页嵌入真实 FlateDecode RGB Image XObject）。"""
    objects: list[bytes] = [b"<< /Type /Catalog /Pages 2 0 R >>", b""]
    page_ids: list[int] = []

    for page_idx in range(page_count):
        # 构造带条纹特征的 RGB 栅格像素数据，模拟扫描图片页
        raw_rgb = bytearray()
        for y in range(height):
            for x in range(width):
                v = 240 if ((x // 8 + y // 8 + page_idx) % 2 == 0) else 32
                raw_rgb.extend((v, v, v))
        compressed = zlib.compress(bytes(raw_rgb))
        img_obj_id = len(objects) + 1
        objects.append(
            (
                f"<< /Type /XObject /Subtype /Image /Width {width} /Height {height} "
                f"/ColorSpace /DeviceRGB /BitsPerComponent 8 /Filter /FlateDecode /Length {len(compressed)} >>\n"
                f"stream\n"
            ).encode("ascii")
            + compressed
            + b"\nendstream"
        )
        draw_cmd = b"q\n400 0 0 300 100 400 cm\n/Im0 Do\nQ\n"
        content_obj_id = len(objects) + 1
        objects.append(
            f"<< /Length {len(draw_cmd)} >>\nstream\n".encode("ascii") + draw_cmd + b"\nendstream"
        )
        page_obj_id = len(objects) + 1
        page_ids.append(page_obj_id)
        objects.append(
            f"<< /Type /Page /Parent 2 0 R /MediaBox [0 0 612 792] "
            f"/Resources << /XObject << /Im0 {img_obj_id} 0 R >> >> /Contents {content_obj_id} 0 R >>".encode("ascii")
        )

    kids = " ".join(f"{pid} 0 R" for pid in page_ids)
    objects[1] = f"<< /Type /Pages /Kids [{kids}] /Count {len(page_ids)} >>".encode("ascii")
    return _assemble_pdf(objects)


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


class _ListLogHandler(logging.Handler):
    def __init__(self) -> None:
        super().__init__()
        self.messages: list[str] = []

    def emit(self, record: logging.LogRecord) -> None:
        self.messages.append(self.format(record))


class DoclingPdfTimeoutsTest(unittest.TestCase):
    def test_synthetic_pdf_samples_have_real_structure(self):
        # 1. 真实文字层 PDF
        text_pdf = build_text_layer_pdf(
            [
                ["Section 1: Grid Dispatch Rule", "Capacity 400MW approved."],
                ["Section 2: Risk Control", "Hedging ratio >= 70 percent."],
            ]
        )
        reader_text = PdfReader(io.BytesIO(text_pdf))
        self.assertEqual(len(reader_text.pages), 2)
        self.assertIn("Capacity 400MW", reader_text.pages[0].extract_text())
        self.assertIn("Hedging ratio", reader_text.pages[1].extract_text())

        # 2. 纯图片扫描件 PDF（无文字层但有真实 Image XObject）
        scan_pdf = build_scanned_image_pdf(page_count=2)
        reader_scan = PdfReader(io.BytesIO(scan_pdf))
        self.assertEqual(len(reader_scan.pages), 2)
        self.assertEqual((reader_scan.pages[0].extract_text() or "").strip(), "")
        xobjs = reader_scan.pages[0]["/Resources"]["/XObject"].get_object()
        self.assertIn("/Im0", xobjs)
        self.assertEqual(xobjs["/Im0"].get_object()["/Subtype"], "/Image")

        # 3. 多页大 PDF（16 页）
        large_pages = [
            [f"Chapter {p}: Offshore Wind Specification Page {p}"]
            + [f"Line {i:02d}: Turbine inspection parameter payload {p}-{i} " + ("DATA" * 10) for i in range(12)]
            for p in range(1, 17)
        ]
        large_pdf = build_text_layer_pdf(large_pages)
        reader_large = PdfReader(io.BytesIO(large_pdf))
        self.assertEqual(len(reader_large.pages), 16)
        self.assertGreater(len(large_pdf), 15_000)
        self.assertIn("Page 16", reader_large.pages[15].extract_text())

    def test_from_env_empty_values_fallback_to_defaults(self):
        cfg = DoclingSettings.from_env(
            {
                "NEWPLATFORM_DOCLING_BASE_URL": "http://127.0.0.1:19000/docling/",
                "NEWPLATFORM_DOCLING_REQUEST_TIMEOUT_SECONDS": "",
                "NEWPLATFORM_DOCLING_POLL_INTERVAL_MILLIS": "   ",
                "NEWPLATFORM_DOCLING_DOCUMENT_TIMEOUT": "",
                "NEWPLATFORM_DOCLING_OCR_PRESET": "",
                "NEWPLATFORM_DOCLING_TABLE_MODE": " ",
                "NEWPLATFORM_DOCLING_OCR_LANG": " , ",
            }
        )
        self.assertEqual(cfg.base_url, "http://127.0.0.1:19000/docling")
        self.assertEqual(cfg.request_timeout_seconds, 60)
        self.assertEqual(cfg.poll_interval_millis, 2000)
        self.assertEqual(cfg.document_timeout, 900)
        self.assertEqual(cfg.ocr_preset, "auto")
        self.assertEqual(cfg.table_mode, "accurate")
        self.assertEqual(cfg.ocr_lang, ())
        self.assertNotIn("ocr_lang", cfg.options(False))

    def test_submit_trickle_total_timeout_marks_unknown_and_blocks_blind_retry(self):
        """复现并验证修复：慢流分块响应超过 request_timeout_seconds 必须在总超时时中止并标记 UNKNOWN。"""
        post_count = {"n": 0}

        class TrickleSubmitHandler(BaseHTTPRequestHandler):
            def log_message(self, *_args):
                return

            def do_POST(self):
                post_count["n"] += 1
                length = int(self.headers.get("Content-Length", "0") or "0")
                if length:
                    self.rfile.read(length)
                payload = json.dumps({"task_id": "slow-task", "task_status": "pending"}).encode("utf-8")
                self.send_response(200)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(payload)))
                self.end_headers()
                try:
                    for i in range(0, len(payload), 4):
                        self.wfile.write(payload[i : i + 4])
                        self.wfile.flush()
                        time.sleep(0.25)
                except (BrokenPipeError, ConnectionResetError, OSError):
                    pass

        srv = ThreadingHTTPServer(("127.0.0.1", 0), TrickleSubmitHandler)
        threading.Thread(target=srv.serve_forever, daemon=True).start()
        try:
            settings = DoclingSettings(
                base_url=f"http://127.0.0.1:{srv.server_address[1]}",
                request_timeout_seconds=1,
                poll_interval_millis=50,
                document_timeout=1,
            )
            progress_events: list[dict] = []
            timings: dict = {}
            parser = DoclingParser(settings)
            t0 = time.monotonic()
            with self.assertRaises(SessionError) as ctx:
                parser.parse(
                    build_text_layer_pdf([["Slow submit sample"]]),
                    "slow.pdf",
                    "application/pdf",
                    progress=progress_events.append,
                    timings_out=timings,
                )
            elapsed = time.monotonic() - t0
            self.assertEqual(ctx.exception.status, 502)
            self.assertEqual(ctx.exception.code, "DOCLING_SUBMISSION_UNKNOWN")
            # 必须在 1s 整次超时附近中止（远小于 3.5s 完整慢流耗时）
            self.assertLess(elapsed, 2.2)
            self.assertEqual(progress_events[-1]["state"], "UNKNOWN")
            self.assertGreaterEqual(timings["submitMs"], 900)
            self.assertEqual(timings["pollMs"], 0)
            self.assertEqual(timings["fetchMs"], 0)
            self.assertEqual(post_count["n"], 1)

            # 后续重试必须被 409 DOCLING_SUBMISSION_UNKNOWN 拦截，绝不重发 POST
            with self.assertRaises(SessionError) as retry_ctx:
                check_docling_retry_state(progress_events[-1])
            self.assertEqual(retry_ctx.exception.status, 409)
            self.assertEqual(retry_ctx.exception.code, "DOCLING_SUBMISSION_UNKNOWN")

            with self.assertRaises(SessionError) as retry_parse_ctx:
                parser.parse(
                    build_text_layer_pdf([["Slow submit sample"]]),
                    "slow.pdf",
                    "application/pdf",
                    previous=progress_events[-1],
                )
            self.assertEqual(retry_parse_ctx.exception.status, 409)
            self.assertEqual(retry_parse_ctx.exception.code, "DOCLING_SUBMISSION_UNKNOWN")
            self.assertEqual(post_count["n"], 1)
        finally:
            srv.shutdown()
            srv.server_close()

    def test_submit_dns_failure_is_not_submitted_and_retryable(self):
        def raise_gai(_req: httpx.Request) -> httpx.Response:
            raise socket.gaierror(11001, "getaddrinfo failed")

        events: list[dict] = []
        parser = DoclingParser(
            DoclingSettings(base_url="http://docling.invalid", request_timeout_seconds=2, document_timeout=2),
            http_client=httpx.Client(transport=httpx.MockTransport(raise_gai)),
            sleep_fn=lambda _s: None,
        )
        with self.assertRaises(SessionError) as ctx:
            parser.parse(b"%PDF-1.4\n%%EOF", "dns.pdf", "application/pdf", progress=events.append)
        self.assertEqual(ctx.exception.code, "DOCLING_UNAVAILABLE")
        self.assertEqual(events[-1]["state"], "NOT_SUBMITTED")
        # NOT_SUBMITTED 允许重新开启新一轮转换
        self.assertEqual(check_docling_retry_state(events[-1]), {})

    def test_poll_timeout_then_resume_same_task_without_repost(self):
        """轮询超时返回 504 DOCLING_TIMEOUT；故障恢复后携带 previous 续查原任务成功且不重发 POST。"""
        state = {"mode": "pending", "posts": 0, "polls": 0, "results": 0}
        now_box = {"t": 100.0}

        def fake_clock() -> float:
            return now_box["t"]

        def fake_sleep(sec: float) -> None:
            now_box["t"] += sec

        def handler(req: httpx.Request) -> httpx.Response:
            if req.url.path == "/docling/v1/convert/file/async":
                state["posts"] += 1
                now_box["t"] += 0.12  # 120ms 提交
                return httpx.Response(200, json={"task_id": "task-poll-to", "task_status": "pending"})
            if req.url.path == "/docling/v1/status/poll/task-poll-to":
                state["polls"] += 1
                now_box["t"] += 0.25  # 250ms 每次轮询
                if state["mode"] == "pending":
                    return httpx.Response(200, json={"task_id": "task-poll-to", "task_status": "pending", "task_position": 4})
                return httpx.Response(200, json={"task_id": "task-poll-to", "task_status": "success"})
            if req.url.path == "/docling/v1/result/task-poll-to":
                state["results"] += 1
                now_box["t"] += 0.18  # 180ms 取回
                return httpx.Response(
                    200,
                    json={
                        "status": "success",
                        "document": {
                            "json_content": {
                                "body": {"children": [{"$ref": "#/texts/0"}]},
                                "texts": [{"label": "text", "text": "续查恢复正文", "prov": [{"page_no": 1}]}],
                            }
                        },
                    },
                )
            return httpx.Response(404, json={"detail": "Not Found"})

        settings = DoclingSettings(
            base_url="http://127.0.0.1:18999/docling",
            api_key="secret-should-not-leak",
            request_timeout_seconds=1,
            poll_interval_millis=300,
            document_timeout=1,  # 总预算 2s
        )
        log_handler = _ListLogHandler()
        docling_logger = logging.getLogger("service.docling_parser")
        docling_logger.addHandler(log_handler)
        prev_level = docling_logger.level
        docling_logger.setLevel(logging.INFO)
        try:
            parser = DoclingParser(
                settings,
                http_client=httpx.Client(transport=httpx.MockTransport(handler)),
                sleep_fn=fake_sleep,
                clock_fn=fake_clock,
            )
            progress1: list[dict] = []
            timings1: dict = {}
            with self.assertRaises(SessionError) as ctx:
                parser.parse(
                    build_text_layer_pdf([["Poll timeout test"]]),
                    "poll_timeout.pdf",
                    "application/pdf",
                    progress=progress1.append,
                    timings_out=timings1,
                )
            self.assertEqual(ctx.exception.status, 504)
            self.assertEqual(ctx.exception.code, "DOCLING_TIMEOUT")
            self.assertEqual(state["posts"], 1)
            self.assertGreaterEqual(state["polls"], 2)
            self.assertEqual(timings1["submitMs"], 120)
            self.assertGreaterEqual(timings1["pollMs"], 1800)
            self.assertEqual(timings1["fetchMs"], 0)

            # 校验重试入口保留原 taskId
            carried = check_docling_retry_state(progress1[-1])
            self.assertEqual(carried["parser"]["taskId"], "task-poll-to")

            # 恢复后续查同一任务，绝不再次 POST
            state["mode"] = "ok"
            progress2: list[dict] = []
            timings2: dict = {}
            segments = parser.parse(
                build_text_layer_pdf([["Poll timeout test"]]),
                "poll_timeout.pdf",
                "application/pdf",
                previous=carried["parser"],
                progress=progress2.append,
                timings_out=timings2,
            )
            self.assertEqual(state["posts"], 1)
            self.assertEqual(state["results"], 1)
            self.assertEqual(len(segments), 1)
            self.assertEqual(segments[0].page, 1)
            self.assertEqual(segments[0].text, "续查恢复正文")
            # 续查无需提交 -> submitMs == 0，pollMs / fetchMs 准确记录
            self.assertEqual(timings2["submitMs"], 0)
            self.assertEqual(timings2["pollMs"], 250)
            self.assertEqual(timings2["fetchMs"], 180)
            self.assertEqual(progress2[-1]["state"], "RESULT_READ")
            self.assertEqual(progress2[-1]["timings"]["fetchMs"], 180)

            # 核查结构化日志与脱敏（绝不出现 API Key）
            joined_logs = "\n".join(log_handler.messages)
            self.assertIn("code=DOCLING_TIMEOUT", joined_logs)
            self.assertIn("submitMs=", joined_logs)
            self.assertIn("pollMs=", joined_logs)
            self.assertIn("fetchMs=", joined_logs)
            self.assertIn("Docling解析完成", joined_logs)
            self.assertNotIn("secret-should-not-leak", joined_logs)
            self.assertNotIn("secret-should-not-leak", json.dumps(progress1 + progress2, ensure_ascii=False))
        finally:
            docling_logger.removeHandler(log_handler)
            docling_logger.setLevel(prev_level)

    def test_fetch_timeout_and_transient_503_recovery(self):
        """验证取回超时返回 504 DOCLING_TIMEOUT (operation=result) 且瞬时 503 自动重试不重发 POST。"""
        state = {"posts": 0, "polls": 0, "results": 0, "result_mode": "timeout"}
        now_box = {"t": 200.0}

        def fake_clock() -> float:
            return now_box["t"]

        def fake_sleep(sec: float) -> None:
            now_box["t"] += sec

        def handler(req: httpx.Request) -> httpx.Response:
            if req.url.path == "/docling/v1/convert/file/async":
                state["posts"] += 1
                now_box["t"] += 0.05
                return httpx.Response(200, json={"task_id": "task-fetch-1", "task_status": "pending"})
            if req.url.path == "/docling/v1/status/poll/task-fetch-1":
                state["polls"] += 1
                now_box["t"] += 0.06
                if state["result_mode"] == "transient503" and state["polls"] == 1:
                    return httpx.Response(503, text="poll temporary 503")
                return httpx.Response(200, json={"task_id": "task-fetch-1", "task_status": "success"})
            if req.url.path == "/docling/v1/result/task-fetch-1":
                state["results"] += 1
                now_box["t"] += 0.40
                if state["result_mode"] == "timeout":
                    raise httpx.ReadTimeout("result fetch timed out")
                if state["result_mode"] == "transient503" and state["results"] == 1:
                    return httpx.Response(503, text="result temporary 503")
                return httpx.Response(
                    200,
                    json={
                        "status": "success",
                        "document": {
                            "json_content": {
                                "body": {"children": [{"$ref": "#/texts/0"}, {"$ref": "#/tables/0"}]},
                                "texts": [{"label": "section_header", "level": 2, "text": "扫描OCR结论", "prov": [{"page_no": 1}]}],
                                "tables": [
                                    {
                                        "label": "table",
                                        "prov": [{"page_no": 1}],
                                        "data": {
                                            "num_rows": 2,
                                            "num_cols": 2,
                                            "table_cells": [
                                                {"start_row_offset_idx": 0, "start_col_offset_idx": 0, "text": "项目"},
                                                {"start_row_offset_idx": 0, "start_col_offset_idx": 1, "text": "状态"},
                                                {"start_row_offset_idx": 1, "start_col_offset_idx": 0, "text": "扫描件"},
                                                {"start_row_offset_idx": 1, "start_col_offset_idx": 1, "text": "通过"},
                                            ],
                                        },
                                    }
                                ],
                            }
                        },
                    },
                )
            return httpx.Response(404, json={"detail": "Not Found"})

        settings = DoclingSettings(
            base_url="http://127.0.0.1:18998/docling",
            request_timeout_seconds=1,
            poll_interval_millis=200,
            document_timeout=1,  # 总预算 2s
        )
        parser = DoclingParser(
            settings,
            http_client=httpx.Client(transport=httpx.MockTransport(handler)),
            sleep_fn=fake_sleep,
            clock_fn=fake_clock,
        )

        # 场景 A：取回持续超时 -> 504 DOCLING_TIMEOUT，且记录 fetchMs > 0 与 state == success
        progress_to: list[dict] = []
        timings_to: dict = {}
        with self.assertRaises(SessionError) as ctx:
            parser.parse(
                build_scanned_image_pdf(page_count=1),
                "scan.pdf",
                "application/pdf",
                headings=True,
                progress=progress_to.append,
                timings_out=timings_to,
            )
        self.assertEqual(ctx.exception.status, 504)
        self.assertEqual(ctx.exception.code, "DOCLING_TIMEOUT")
        self.assertEqual(state["posts"], 1)
        self.assertEqual(progress_to[-1]["state"], "success")
        self.assertGreater(timings_to["fetchMs"], 0)
        self.assertGreaterEqual(timings_to["queryFailures"], 2)

        # 场景 B：恢复后进入瞬时 503（poll 一次 503 + result 一次 503），验证自动重试恢复且无重复 POST
        state.update({"posts": 0, "polls": 0, "results": 0, "result_mode": "transient503"})
        now_box["t"] = 300.0
        timings_503: dict = {}
        segments = parser.parse(
            build_scanned_image_pdf(page_count=1),
            "scan.pdf",
            "application/pdf",
            headings=True,
            timings_out=timings_503,
        )
        self.assertEqual(state["posts"], 1)
        self.assertEqual(state["polls"], 2)
        self.assertEqual(state["results"], 2)
        self.assertEqual(timings_503["queryFailures"], 2)
        self.assertEqual(timings_503["submitMs"], 50)
        self.assertGreater(timings_503["pollMs"], 0)
        self.assertGreater(timings_503["fetchMs"], 0)
        self.assertEqual(len(segments), 1)
        self.assertIn("## 扫描OCR结论", segments[0].text)
        self.assertIn("| 扫描件 | 通过 |", segments[0].text)

    def test_large_pdf_oversized_response_fails_fast_without_retry(self):
        result_calls = {"n": 0}

        def handler(req: httpx.Request) -> httpx.Response:
            if "/poll/" in req.url.path:
                return httpx.Response(200, json={"task_status": "success"})
            result_calls["n"] += 1
            return httpx.Response(200, content=b"{" + b"x" * 1024 + b"}")

        settings = DoclingSettings(
            base_url="http://127.0.0.1:18997/docling",
            request_timeout_seconds=2,
            poll_interval_millis=10,
            document_timeout=2,
        )
        parser = DoclingParser(
            settings,
            max_response_bytes=128,
            http_client=httpx.Client(transport=httpx.MockTransport(handler)),
            sleep_fn=lambda _s: None,
        )
        with self.assertRaises(SessionError) as ctx:
            parser.parse(
                b"%PDF-1.4\n%%EOF",
                "huge.pdf",
                "application/pdf",
                previous={"engine": "DOCLING", "taskId": "huge-1", "endpoint": settings.base_url, "state": "started", "options": {}},
            )
        self.assertEqual(ctx.exception.status, 422)
        self.assertEqual(ctx.exception.code, "DOCUMENT_LIMIT_EXCEEDED")
        self.assertEqual(result_calls["n"], 1)

    def test_convenience_parse_knowledge_document_reports_timings(self):
        timings: dict = {}
        segs = parse_knowledge_document(
            "纯文本测试正文".encode("utf-8"),
            "plain.txt",
            "text/plain",
            timings_out=timings,
        )
        self.assertEqual(len(segs), 1)
        self.assertEqual(timings["submitMs"], 0)
        self.assertEqual(timings["pollMs"], 0)
        self.assertEqual(timings["fetchMs"], 0)

        # 验证空白扫描件返回空 segments（不伪造内容）
        empty_segs = extract_docling_content({"json_content": {"body": {"children": []}}, "md_content": "   "})
        self.assertEqual(empty_segs, [])


if __name__ == "__main__":
    unittest.main()
