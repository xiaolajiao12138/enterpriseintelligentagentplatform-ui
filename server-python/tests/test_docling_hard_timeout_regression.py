"""Docling 整次 HTTP 请求硬超时独立回环回归测试套件。

严格边界：
- 仅使用本地回环地址（127.0.0.1）与合成 PDF，严禁访问生产或任何外部网络。
- 精确测量每一次超时的真实单调时钟耗时，验证跨响应头/正文延迟、分段慢流、
  较短剩余全局解析预算、建连/响应头/读空闲超时以及取消后的线程与连接清理。
"""

from __future__ import annotations

import asyncio
import gc
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import io
import json
import select
import socket
import sys
import threading
import time
import unittest
import warnings
from typing import Any

import httpx
from pypdf import PdfReader

from service.docling_parser import (
    DoclingParser,
    DoclingSettings,
    check_docling_retry_state,
)
from service.local_session import SessionError


def _pdf_escape(text: str) -> str:
    return text.replace("\\", "\\\\").replace("(", "\\(").replace(")", "\\)")


def _build_synthetic_pdf(pages_lines: list[list[str]]) -> bytes:
    """独立构造合法 PDF 1.4 合成样本，确保可被 pypdf 正常校验。"""
    objects: list[bytes] = [
        b"<< /Type /Catalog /Pages 2 0 R >>",
        b"",
        b"<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica >>",
    ]
    page_ids: list[int] = []
    for lines in pages_lines:
        cmds = ["BT", "/F1 12 Tf", "50 760 Td", "16 TL"]
        for idx, line in enumerate(lines):
            escaped = _pdf_escape(line)
            cmds.append(f"({escaped}) Tj" if idx == 0 else f"T* ({escaped}) Tj")
        cmds.append("ET")
        stream = "\n".join(cmds).encode("latin-1")
        content_id = len(objects) + 1
        objects.append(
            f"<< /Length {len(stream)} >>\nstream\n".encode("ascii") + stream + b"\nendstream"
        )
        page_id = len(objects) + 1
        page_ids.append(page_id)
        objects.append(
            f"<< /Type /Page /Parent 2 0 R /MediaBox [0 0 612 792] "
            f"/Resources << /Font << /F1 3 0 R >> >> /Contents {content_id} 0 R >>".encode("ascii")
        )
    kids = " ".join(f"{pid} 0 R" for pid in page_ids)
    objects[1] = f"<< /Type /Pages /Kids [{kids}] /Count {len(page_ids)} >>".encode("ascii")

    buf = io.BytesIO()
    buf.write(b"%PDF-1.4\n%\xe2\xe3\xcf\xd3\n")
    offsets: list[int] = [0]
    for idx, obj in enumerate(objects, start=1):
        offsets.append(buf.tell())
        buf.write(f"{idx} 0 obj\n".encode("ascii"))
        buf.write(obj)
        buf.write(b"\nendobj\n")
    xref_pos = buf.tell()
    buf.write(f"xref\n0 {len(objects) + 1}\n0000000000 65535 f \n".encode("ascii"))
    for off in offsets[1:]:
        buf.write(f"{off:010d} 00000 n \n".encode("ascii"))
    buf.write(
        f"trailer\n<< /Size {len(objects) + 1} /Root 1 0 R >>\nstartxref\n{xref_pos}\n%%EOF\n".encode("ascii")
    )
    return buf.getvalue()


def _wait_socket_disconnect(conn: socket.socket, duration: float) -> tuple[bool, float]:
    """在等待期间通过 select/MSG_PEEK 精确观测对端是否主动关闭或重置连接。"""
    started = time.monotonic()
    deadline = started + duration
    while time.monotonic() < deadline:
        step = max(0.01, min(0.05, deadline - time.monotonic()))
        readable, _, exceptional = select.select([conn], [], [conn], step)
        if exceptional:
            return True, time.monotonic() - started
        if readable:
            try:
                if conn.recv(1, socket.MSG_PEEK) == b"":
                    return True, time.monotonic() - started
            except OSError:
                return True, time.monotonic() - started
    return False, time.monotonic() - started


def _send_json_response(
    handler: BaseHTTPRequestHandler,
    payload: dict[str, Any],
    *,
    status: int = 200,
    header_delay: float = 0.0,
    body_delay: float = 0.0,
    trickle_chunk_size: int = 0,
    trickle_interval: float = 0.0,
    keep_alive: bool = False,
) -> tuple[bool, float]:
    """按指定延迟发送响应头与正文，返回 (客户端是否提前断开, 观测到发送结束或断连的相对耗时)。"""
    raw = json.dumps(payload, ensure_ascii=False).encode("utf-8")
    t0 = time.monotonic()
    if header_delay > 0:
        disconnected, _ = _wait_socket_disconnect(handler.connection, header_delay)
        if disconnected:
            handler.close_connection = True
            return True, time.monotonic() - t0
    try:
        handler.send_response(status)
        handler.send_header("Content-Type", "application/json")
        handler.send_header("Content-Length", str(len(raw)))
        if not keep_alive:
            handler.send_header("Connection", "close")
        handler.end_headers()
        handler.wfile.flush()
    except OSError:
        handler.close_connection = True
        return True, time.monotonic() - t0

    if body_delay > 0:
        disconnected, _ = _wait_socket_disconnect(handler.connection, body_delay)
        if disconnected:
            handler.close_connection = True
            return True, time.monotonic() - t0
    try:
        if trickle_chunk_size > 0 and trickle_interval > 0:
            for idx in range(0, len(raw), trickle_chunk_size):
                handler.wfile.write(raw[idx : idx + trickle_chunk_size])
                handler.wfile.flush()
                if idx + trickle_chunk_size < len(raw):
                    disconnected, _ = _wait_socket_disconnect(handler.connection, trickle_interval)
                    if disconnected:
                        handler.close_connection = True
                        return True, time.monotonic() - t0
        else:
            handler.wfile.write(raw)
            handler.wfile.flush()
    except OSError:
        handler.close_connection = True
        return True, time.monotonic() - t0
    return False, time.monotonic() - t0


class _TrackedThreadingHTTPServer(ThreadingHTTPServer):
    """记录所有由本服务端派生的 handler 线程，便于退出时精确回收与零残留断言。"""

    daemon_threads = True

    def __init__(self, server_address: tuple[str, int], handler_cls: type[BaseHTTPRequestHandler]) -> None:
        self._handler_threads: list[threading.Thread] = []
        self._handler_lock = threading.Lock()
        super().__init__(server_address, handler_cls)

    def process_request(self, request: Any, client_address: Any) -> None:
        thread = threading.Thread(
            target=self.process_request_thread,
            args=(request, client_address),
            name=f"test-loopback-worker-{len(self._handler_threads) + 1}",
            daemon=True,
        )
        with self._handler_lock:
            self._handler_threads.append(thread)
        thread.start()

    def join_handlers(self, timeout: float = 2.0) -> None:
        with self._handler_lock:
            threads = list(self._handler_threads)
        for thread in threads:
            thread.join(timeout=timeout)


class _LoopbackServer:
    """线程安全的本地回环 HTTP 服务端封装，确保测试结束彻底释放端口与线程。"""

    def __init__(self, handler_cls: type[BaseHTTPRequestHandler]) -> None:
        self.httpd = _TrackedThreadingHTTPServer(("127.0.0.1", 0), handler_cls)
        self.port = self.httpd.server_address[1]
        self.base_url = f"http://127.0.0.1:{self.port}"
        self._thread = threading.Thread(
            target=self.httpd.serve_forever,
            kwargs={"poll_interval": 0.05},
            name="test-loopback-httpd",
            daemon=True,
        )

    def join_handlers(self, timeout: float = 2.0) -> None:
        self.httpd.join_handlers(timeout=timeout)

    def __enter__(self) -> "_LoopbackServer":
        self._thread.start()
        return self

    def __exit__(self, *_exc: Any) -> None:
        self.httpd.shutdown()
        self.httpd.server_close()
        self._thread.join(timeout=2.0)
        self.httpd.join_handlers(timeout=2.0)


class _RawTcpCloseObserverServer:
    """原始 TCP 回环服务端：用于精确观测客户端超时取消后是否及时触发连接关闭/EOF。"""

    def __init__(self, *, mode: str, header_delay: float = 0.0, hold_seconds: float = 3.0) -> None:
        self.mode = mode
        self.header_delay = header_delay
        self.hold_seconds = hold_seconds
        self.sock = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        self.sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        self.sock.bind(("127.0.0.1", 0))
        self.sock.listen(16)
        self.port = self.sock.getsockname()[1]
        self.base_url = f"http://127.0.0.1:{self.port}"
        self._stop = threading.Event()
        self.close_events: list[dict[str, Any]] = []
        self._lock = threading.Lock()
        self._workers: list[threading.Thread] = []
        self._accept_thread = threading.Thread(target=self._accept_loop, daemon=True)

    def __enter__(self) -> "_RawTcpCloseObserverServer":
        self._accept_thread.start()
        return self

    def __exit__(self, *_exc: Any) -> None:
        self._stop.set()
        try:
            self.sock.close()
        except OSError:
            pass
        self._accept_thread.join(timeout=2.0)
        for worker in list(self._workers):
            worker.join(timeout=2.0)

    def _accept_loop(self) -> None:
        self.sock.settimeout(0.05)
        while not self._stop.is_set():
            try:
                conn, _addr = self.sock.accept()
            except socket.timeout:
                continue
            except OSError:
                break
            worker = threading.Thread(target=self._handle_conn, args=(conn,), daemon=True)
            self._workers.append(worker)
            worker.start()

    def _read_http_request(self, conn: socket.socket) -> None:
        conn.settimeout(1.5)
        buf = bytearray()
        header_end = -1
        while header_end < 0:
            chunk = conn.recv(4096)
            if not chunk:
                return
            buf.extend(chunk)
            header_end = buf.find(b"\r\n\r\n")
        header_text = buf[:header_end].decode("latin-1", errors="replace")
        content_len = 0
        for line in header_text.split("\r\n")[1:]:
            if ":" in line:
                k, v = line.split(":", 1)
                if k.strip().lower() == "content-length":
                    content_len = int(v.strip() or "0")
        body_read = len(buf) - (header_end + 4)
        while body_read < content_len:
            chunk = conn.recv(min(65536, content_len - body_read))
            if not chunk:
                return
            body_read += len(chunk)

    def _wait_for_peer_close(self, conn: socket.socket, started_at: float) -> tuple[bool, float]:
        deadline = time.monotonic() + self.hold_seconds
        while not self._stop.is_set() and time.monotonic() < deadline:
            remaining = max(0.01, min(0.05, deadline - time.monotonic()))
            readable, _, exceptional = select.select([conn], [], [conn], remaining)
            if exceptional:
                return True, time.monotonic() - started_at
            if readable:
                try:
                    data = conn.recv(1024)
                    if data == b"":
                        return True, time.monotonic() - started_at
                except OSError:
                    return True, time.monotonic() - started_at
        return False, time.monotonic() - started_at

    def join_workers(self, timeout: float = 2.0) -> None:
        for worker in list(self._workers):
            worker.join(timeout=timeout)

    def _handle_conn(self, conn: socket.socket) -> None:
        started_at = time.monotonic()
        closed_early = False
        closed_at = 0.0
        try:
            if self.mode == "tls_handshake_stall":
                conn.settimeout(1.5)
                try:
                    # 读掉客户端发来的 TLS ClientHello 后挂起，不回 ServerHello
                    conn.recv(4096)
                except OSError:
                    closed_early = True
                    closed_at = time.monotonic() - started_at
                else:
                    closed_early, closed_at = self._wait_for_peer_close(conn, started_at)
            else:
                self._read_http_request(conn)
                if self.mode == "header_timeout":
                    closed_early, closed_at = self._wait_for_peer_close(conn, started_at)
                elif self.mode in ("read_idle", "split_delay"):
                    if self.header_delay > 0:
                        time.sleep(self.header_delay)
                    payload = json.dumps({"task_id": "raw-late", "task_status": "pending"}).encode("utf-8")
                    headers = (
                        f"HTTP/1.1 200 OK\r\n"
                        f"Content-Type: application/json\r\n"
                        f"Content-Length: {len(payload)}\r\n"
                        f"Connection: close\r\n\r\n"
                    ).encode("ascii")
                    conn.sendall(headers)
                    closed_early, closed_at = self._wait_for_peer_close(conn, started_at)
        except OSError:
            closed_early = True
            closed_at = time.monotonic() - started_at
        finally:
            try:
                conn.close()
            except OSError:
                pass
            with self._lock:
                self.close_events.append({"closedEarly": closed_early, "closedAt": closed_at})


class _SlowConnectAsyncTransport(httpx.AsyncBaseTransport):
    """本地确定性模拟 TCP 建连阶段阻塞，验证 trace=connect_tcp.started 与剩余截止时间截断。"""

    def __init__(self, delay_seconds: float) -> None:
        self.delay_seconds = delay_seconds
        self.attempts = 0
        self.cancelled = False

    async def handle_async_request(self, request: httpx.Request) -> httpx.Response:
        self.attempts += 1
        trace = request.extensions.get("trace")
        if trace is not None:
            await trace("connection.connect_tcp.started", {})
        try:
            await asyncio.sleep(self.delay_seconds)
        except asyncio.CancelledError:
            self.cancelled = True
            raise
        if trace is not None:
            await trace("connection.connect_tcp.complete", {})
        return httpx.Response(200, json={"task_id": "never-reached", "task_status": "pending"})


class DoclingHardTimeoutRegressionTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls) -> None:
        cls.sample_pdf = _build_synthetic_pdf(
            [
                ["Docling Hard Timeout Verification Page 1", "Section A: Power Grid Regulation 2026"],
                ["Docling Hard Timeout Verification Page 2", "Section B: Audit Threshold 99.5%"],
            ]
        )
        reader = PdfReader(io.BytesIO(cls.sample_pdf))
        assert len(reader.pages) == 2
        assert "Power Grid Regulation" in (reader.pages[0].extract_text() or "")

    def test_01_codex_1s_split_delay_submit_hard_timeout(self) -> None:
        """Codex 1 秒复现（submit）：0.62s 发响应头 + 0.62s 发正文 -> 必须在 ~1.0s 硬超时中断并禁盲目重发。"""
        stats: dict[str, Any] = {"posts": 0, "disconnected": False}

        class Handler(BaseHTTPRequestHandler):
            protocol_version = "HTTP/1.1"

            def log_message(self, *_args: Any) -> None:
                return

            def do_POST(self) -> None:
                stats["posts"] += 1
                length = int(self.headers.get("Content-Length", "0") or "0")
                if length:
                    self.rfile.read(length)
                disconnected, _dur = _send_json_response(
                    self,
                    {"task_id": "codex-submit-late", "task_status": "pending"},
                    header_delay=0.62,
                    body_delay=0.62,
                )
                stats["disconnected"] = disconnected

        with _LoopbackServer(Handler) as srv:
            settings = DoclingSettings(
                base_url=srv.base_url,
                request_timeout_seconds=1.0,  # type: ignore[arg-type]
                poll_interval_millis=50,
                document_timeout=2,
            )
            progress_events: list[dict[str, Any]] = []
            timings: dict[str, Any] = {}
            parser = DoclingParser(settings)

            t0 = time.monotonic()
            with self.assertRaises(SessionError) as ctx:
                parser.parse(
                    self.sample_pdf,
                    "codex_submit.pdf",
                    "application/pdf",
                    progress=progress_events.append,
                    timings_out=timings,
                )
            elapsed = time.monotonic() - t0

            self.assertEqual(ctx.exception.status, 502)
            self.assertEqual(ctx.exception.code, "DOCLING_SUBMISSION_UNKNOWN")
            self.assertGreaterEqual(elapsed, 0.95, f"不应过早失败: elapsed={elapsed:.3f}s")
            self.assertLessEqual(elapsed, 1.15, f"跨头体延迟超标(旧缺陷 ~1.24s): elapsed={elapsed:.3f}s")
            self.assertLessEqual(timings["submitMs"], 1150)
            self.assertEqual(progress_events[-1]["state"], "UNKNOWN")
            self.assertNotIn("taskId", progress_events[-1])
            self.assertEqual(stats["posts"], 1)

            # 校验防盲目重发契约
            with self.assertRaises(SessionError) as retry_check:
                check_docling_retry_state(progress_events[-1])
            self.assertEqual(retry_check.exception.status, 409)
            self.assertEqual(retry_check.exception.code, "DOCLING_SUBMISSION_UNKNOWN")

            with self.assertRaises(SessionError) as retry_parse:
                parser.parse(self.sample_pdf, "codex_submit.pdf", "application/pdf", previous=progress_events[-1])
            self.assertEqual(retry_parse.exception.status, 409)
            self.assertEqual(retry_parse.exception.code, "DOCLING_SUBMISSION_UNKNOWN")
            self.assertEqual(stats["posts"], 1)

    def test_02_codex_1s_split_delay_poll_hard_timeout_and_resume(self) -> None:
        """Codex 1 秒复现（poll）：0.62s 发响应头 + 0.62s 发正文 -> 单次 poll 必须在 ~1.0s 中断，保持 DOCLING_TIMEOUT 与 taskId 可续查。"""
        state: dict[str, Any] = {"mode": "slow_poll", "posts": 0, "polls": 0, "results": 0}

        class Handler(BaseHTTPRequestHandler):
            protocol_version = "HTTP/1.1"

            def log_message(self, *_args: Any) -> None:
                return

            def do_POST(self) -> None:
                state["posts"] += 1
                length = int(self.headers.get("Content-Length", "0") or "0")
                if length:
                    self.rfile.read(length)
                _send_json_response(self, {"task_id": "codex-poll-1", "task_status": "pending"})

            def do_GET(self) -> None:
                if "/status/poll/" in self.path:
                    state["polls"] += 1
                    if state["mode"] == "slow_poll":
                        _send_json_response(
                            self,
                            {"task_id": "codex-poll-1", "task_status": "success"},
                            header_delay=0.62,
                            body_delay=0.62,
                        )
                        return
                    _send_json_response(self, {"task_id": "codex-poll-1", "task_status": "success"})
                    return
                if "/result/" in self.path:
                    state["results"] += 1
                    _send_json_response(
                        self,
                        {
                            "status": "success",
                            "document": {
                                "json_content": {
                                    "body": {"children": [{"$ref": "#/texts/0"}]},
                                    "texts": [{"label": "text", "text": "poll超时后续查成功", "prov": [{"page_no": 1}]}],
                                }
                            },
                        },
                    )
                    return
                _send_json_response(self, {"detail": "Not Found"}, status=404)

        with _LoopbackServer(Handler) as srv:
            settings = DoclingSettings(
                base_url=srv.base_url,
                request_timeout_seconds=1.0,  # type: ignore[arg-type]
                poll_interval_millis=1200,
                document_timeout=1,  # 总预算 2.0s；第一次 poll 1.0s 超时后直接睡完剩余预算 -> 精确测单次 poll 耗时
            )
            poll_started_at: list[float] = []
            first_poll_elapsed: list[float] = []

            def authorize_hook() -> None:
                poll_started_at.append(time.monotonic())

            def sleep_hook(sec: float) -> None:
                if not first_poll_elapsed and poll_started_at:
                    first_poll_elapsed.append(time.monotonic() - poll_started_at[-1])
                time.sleep(sec)

            progress1: list[dict[str, Any]] = []
            timings1: dict[str, Any] = {}
            parser = DoclingParser(settings, sleep_fn=sleep_hook)
            prev_state = {
                "engine": "DOCLING",
                "taskId": "codex-poll-1",
                "endpoint": srv.base_url,
                "state": "pending",
                "options": {},
            }
            with self.assertRaises(SessionError) as ctx:
                parser.parse(
                    self.sample_pdf,
                    "codex_poll.pdf",
                    "application/pdf",
                    previous=prev_state,
                    authorize=authorize_hook,
                    progress=progress1.append,
                    timings_out=timings1,
                )

            self.assertEqual(ctx.exception.status, 504)
            self.assertEqual(ctx.exception.code, "DOCLING_TIMEOUT")
            self.assertEqual(len(first_poll_elapsed), 1)
            self.assertGreaterEqual(first_poll_elapsed[0], 0.95, f"单次poll过早结束: {first_poll_elapsed[0]:.3f}s")
            self.assertLessEqual(
                first_poll_elapsed[0], 1.15, f"单次poll跨头体超标(旧缺陷 ~1.24s): {first_poll_elapsed[0]:.3f}s"
            )
            self.assertEqual(state["posts"], 0)
            self.assertEqual(state["polls"], 1)
            self.assertEqual(timings1["queryFailures"], 1)

            # 验证 taskId 保留并可显式续查成功（零重发 POST）
            carried = check_docling_retry_state(prev_state)
            self.assertEqual(carried["parser"]["taskId"], "codex-poll-1")
            state["mode"] = "ok"
            segs = DoclingParser(settings).parse(
                self.sample_pdf,
                "codex_poll.pdf",
                "application/pdf",
                previous=carried["parser"],
            )
            self.assertEqual(state["posts"], 0)
            self.assertEqual(state["results"], 1)
            self.assertEqual(segs[0].text, "poll超时后续查成功")

    def test_03_codex_1s_split_delay_result_hard_timeout_and_resume(self) -> None:
        """Codex 1 秒复现（result）：0.62s 发响应头 + 0.62s 发正文 -> 单次 result 必须在 ~1.0s 中断，保持 DOCLING_TIMEOUT 与 taskId 可续查。"""
        state: dict[str, Any] = {"mode": "slow_result", "posts": 0, "polls": 0, "results": 0}

        class Handler(BaseHTTPRequestHandler):
            protocol_version = "HTTP/1.1"

            def log_message(self, *_args: Any) -> None:
                return

            def do_POST(self) -> None:
                state["posts"] += 1
                length = int(self.headers.get("Content-Length", "0") or "0")
                if length:
                    self.rfile.read(length)
                _send_json_response(self, {"task_id": "codex-result-1", "task_status": "success"})

            def do_GET(self) -> None:
                if "/status/poll/" in self.path:
                    state["polls"] += 1
                    _send_json_response(self, {"task_id": "codex-result-1", "task_status": "success"})
                    return
                if "/result/" in self.path:
                    state["results"] += 1
                    if state["mode"] == "slow_result":
                        _send_json_response(
                            self,
                            {"status": "success", "document": {"json_content": {}, "md_content": "late"}},
                            header_delay=0.62,
                            body_delay=0.62,
                        )
                        return
                    _send_json_response(
                        self,
                        {
                            "status": "success",
                            "document": {
                                "json_content": {
                                    "body": {"children": [{"$ref": "#/texts/0"}]},
                                    "texts": [{"label": "text", "text": "result超时后续查成功", "prov": [{"page_no": 2}]}],
                                }
                            },
                        },
                    )
                    return
                _send_json_response(self, {"detail": "Not Found"}, status=404)

        with _LoopbackServer(Handler) as srv:
            settings = DoclingSettings(
                base_url=srv.base_url,
                request_timeout_seconds=1.0,  # type: ignore[arg-type]
                poll_interval_millis=1200,
                document_timeout=1,  # 总预算 2.0s
            )
            req_started: list[float] = []
            first_result_elapsed: list[float] = []

            def authorize_hook() -> None:
                req_started.append(time.monotonic())

            def sleep_hook(sec: float) -> None:
                if not first_result_elapsed and req_started:
                    first_result_elapsed.append(time.monotonic() - req_started[-1])
                time.sleep(sec)

            progress1: list[dict[str, Any]] = []
            timings1: dict[str, Any] = {}
            parser = DoclingParser(settings, sleep_fn=sleep_hook)
            with self.assertRaises(SessionError) as ctx:
                parser.parse(
                    self.sample_pdf,
                    "codex_result.pdf",
                    "application/pdf",
                    authorize=authorize_hook,
                    progress=progress1.append,
                    timings_out=timings1,
                )

            self.assertEqual(ctx.exception.status, 504)
            self.assertEqual(ctx.exception.code, "DOCLING_TIMEOUT")
            self.assertEqual(len(first_result_elapsed), 1)
            self.assertGreaterEqual(
                first_result_elapsed[0], 0.95, f"单次result过早结束: {first_result_elapsed[0]:.3f}s"
            )
            self.assertLessEqual(
                first_result_elapsed[0], 1.15, f"单次result跨头体超标(旧缺陷 ~1.24s): {first_result_elapsed[0]:.3f}s"
            )
            self.assertEqual(state["posts"], 1)
            self.assertEqual(state["results"], 1)
            self.assertEqual(progress1[-1]["taskId"], "codex-result-1")
            self.assertEqual(progress1[-1]["state"], "success")

            # 恢复后携带 taskId 续查，绝不重发 POST
            carried = check_docling_retry_state(progress1[-1])
            state["mode"] = "ok"
            segs = DoclingParser(settings).parse(
                self.sample_pdf,
                "codex_result.pdf",
                "application/pdf",
                previous=carried["parser"],
            )
            self.assertEqual(state["posts"], 1)
            self.assertEqual(segs[0].page, 2)
            self.assertEqual(segs[0].text, "result超时后续查成功")

    def test_04_normal_full_pipeline_and_timings(self) -> None:
        """正常响应：合成 PDF 完整走通 submit -> poll(pending->success) -> result 并产出完整分段耗时。"""
        state: dict[str, Any] = {"posts": 0, "polls": 0, "results": 0, "api_keys": set()}

        class Handler(BaseHTTPRequestHandler):
            protocol_version = "HTTP/1.1"

            def log_message(self, *_args: Any) -> None:
                return

            def do_POST(self) -> None:
                state["posts"] += 1
                state["api_keys"].add(self.headers.get("X-Api-Key"))
                length = int(self.headers.get("Content-Length", "0") or "0")
                if length:
                    self.rfile.read(length)
                time.sleep(0.04)
                _send_json_response(self, {"task_id": "normal-task-1", "task_status": "pending"})

            def do_GET(self) -> None:
                state["api_keys"].add(self.headers.get("X-Api-Key"))
                if "/status/poll/normal-task-1" in self.path:
                    state["polls"] += 1
                    time.sleep(0.03)
                    status = "pending" if state["polls"] == 1 else "success"
                    _send_json_response(self, {"task_id": "normal-task-1", "task_status": status, "task_position": 1})
                    return
                if "/result/normal-task-1" in self.path:
                    state["results"] += 1
                    time.sleep(0.05)
                    _send_json_response(
                        self,
                        {
                            "status": "success",
                            "document": {
                                "json_content": {
                                    "body": {"children": [{"$ref": "#/texts/0"}, {"$ref": "#/texts/1"}]},
                                    "texts": [
                                        {"label": "section_header", "level": 1, "text": "回归验收标题", "prov": [{"page_no": 1}]},
                                        {"label": "text", "text": "合成 PDF 正常回环解析通过。", "prov": [{"page_no": 2}]},
                                    ],
                                }
                            },
                        },
                    )
                    return
                _send_json_response(self, {"detail": "Not Found"}, status=404)

        with _LoopbackServer(Handler) as srv:
            settings = DoclingSettings(
                base_url=srv.base_url,
                api_key="regression-secret-key",
                request_timeout_seconds=3,
                poll_interval_millis=30,
                document_timeout=5,
            )
            progress: list[dict[str, Any]] = []
            timings: dict[str, Any] = {}
            parser = DoclingParser(settings)
            segs = parser.parse(
                self.sample_pdf,
                "normal_pipeline.pdf",
                "application/pdf",
                headings=True,
                progress=progress.append,
                timings_out=timings,
            )

            self.assertEqual(state["posts"], 1)
            self.assertEqual(state["polls"], 2)
            self.assertEqual(state["results"], 1)
            self.assertEqual(state["api_keys"], {"regression-secret-key"})
            self.assertEqual(len(segs), 2)
            self.assertEqual(segs[0].text, "# 回归验收标题")
            self.assertEqual(segs[0].page, 1)
            self.assertEqual(segs[1].text, "合成 PDF 正常回环解析通过。")
            self.assertEqual(segs[1].page, 2)

            self.assertGreater(timings["submitMs"], 0)
            self.assertGreater(timings["pollMs"], 0)
            self.assertGreater(timings["fetchMs"], 0)
            self.assertGreaterEqual(timings["totalMs"], timings["submitMs"] + timings["fetchMs"])
            self.assertEqual(timings["pollAttempts"], 2)
            self.assertEqual(timings["resultAttempts"], 1)
            self.assertEqual(timings["queryFailures"], 0)
            self.assertEqual(progress[-1]["state"], "RESULT_READ")
            self.assertNotIn("regression-secret-key", json.dumps(progress, ensure_ascii=False))

    def test_05_trickle_body_hard_timeout_cuts_at_1s(self) -> None:
        """分段慢流正文：每 0.25s 发送一小段 JSON，累计 > 1.0s -> 必须在 ~1.0s 硬超时切断。"""
        disconnected_box = {"flag": False}

        class Handler(BaseHTTPRequestHandler):
            protocol_version = "HTTP/1.1"

            def log_message(self, *_args: Any) -> None:
                return

            def do_POST(self) -> None:
                length = int(self.headers.get("Content-Length", "0") or "0")
                if length:
                    self.rfile.read(length)
                # 约 80 字节，每 0.25s 发 8 字节 => 完整需 ~2.25s，单次读间隔仅 0.25s << 1.0s
                disconnected, _dur = _send_json_response(
                    self,
                    {"task_id": "trickle-task-id-0123456789abcdef", "task_status": "pending", "note": "slow-stream"},
                    trickle_chunk_size=8,
                    trickle_interval=0.25,
                )
                disconnected_box["flag"] = disconnected

        with _LoopbackServer(Handler) as srv:
            settings = DoclingSettings(
                base_url=srv.base_url,
                request_timeout_seconds=1.0,  # type: ignore[arg-type]
                poll_interval_millis=50,
                document_timeout=2,
            )
            progress: list[dict[str, Any]] = []
            timings: dict[str, Any] = {}
            t0 = time.monotonic()
            with self.assertRaises(SessionError) as ctx:
                DoclingParser(settings).parse(
                    self.sample_pdf,
                    "trickle.pdf",
                    "application/pdf",
                    progress=progress.append,
                    timings_out=timings,
                )
            elapsed = time.monotonic() - t0

            self.assertEqual(ctx.exception.status, 502)
            self.assertEqual(ctx.exception.code, "DOCLING_SUBMISSION_UNKNOWN")
            self.assertEqual(progress[-1]["state"], "UNKNOWN")
            self.assertGreaterEqual(elapsed, 0.95, f"慢流过早中断: {elapsed:.3f}s")
            self.assertLessEqual(elapsed, 1.15, f"慢流未按整次 1s 硬超时切断: {elapsed:.3f}s")

    def test_06_shorter_remaining_global_budget_cuts_before_request_timeout(self) -> None:
        """较短剩余全局解析预算：request_timeout_seconds=5.0 但全局剩余预算仅 0.5s -> 必须在 ~0.5s 硬超时切断。"""
        state = {"result_calls": 0}

        class Handler(BaseHTTPRequestHandler):
            protocol_version = "HTTP/1.1"

            def log_message(self, *_args: Any) -> None:
                return

            def do_POST(self) -> None:
                length = int(self.headers.get("Content-Length", "0") or "0")
                if length:
                    self.rfile.read(length)
                _send_json_response(self, {"task_id": "budget-short-1", "task_status": "success"})

            def do_GET(self) -> None:
                if "/status/poll/" in self.path:
                    _send_json_response(self, {"task_id": "budget-short-1", "task_status": "success"})
                    return
                state["result_calls"] += 1
                # 0.30s 发头 + 0.80s 发体 = 1.10s，远小于 request_timeout_seconds=5.0，但大于剩余全局预算 0.5s
                _send_json_response(
                    self,
                    {"status": "success", "document": {"json_content": {}, "md_content": "too-late"}},
                    header_delay=0.30,
                    body_delay=0.80,
                )

        with _LoopbackServer(Handler) as srv:
            # 场景 A：request_timeout_seconds=5.0, document_timeout=1（总预算 6.0s），submit 成功后仅剩 0.50s 全局预算
            settings = DoclingSettings(
                base_url=srv.base_url,
                request_timeout_seconds=5.0,  # type: ignore[arg-type]
                poll_interval_millis=50,
                document_timeout=1,
            )
            clock_offset = {"delta": 0.0}
            result_t0 = {"t": 0.0}
            auth_calls = {"n": 0}

            def shifted_monotonic() -> float:
                return time.monotonic() + clock_offset["delta"]

            def authorize_hook() -> None:
                auth_calls["n"] += 1
                if auth_calls["n"] == 2:
                    # submit 结束后将剩余全局预算精准压至 0.50s（总预算 6.0s -> 推进 5.5s）
                    clock_offset["delta"] = 5.50
                    result_t0["t"] = time.monotonic()

            parser = DoclingParser(settings, clock_fn=shifted_monotonic)
            progress: list[dict[str, Any]] = []
            with self.assertRaises(SessionError) as ctx:
                parser.parse(
                    self.sample_pdf,
                    "short_budget_5s.pdf",
                    "application/pdf",
                    authorize=authorize_hook,
                    progress=progress.append,
                )
            result_elapsed = time.monotonic() - result_t0["t"]

            self.assertEqual(ctx.exception.status, 504)
            self.assertEqual(ctx.exception.code, "DOCLING_TIMEOUT")
            self.assertEqual(state["result_calls"], 1)
            self.assertGreaterEqual(result_elapsed, 0.42, f"0.5s 剩余预算过早中断: {result_elapsed:.3f}s")
            self.assertLessEqual(result_elapsed, 0.68, f"未按 0.5s 剩余全局预算截断: {result_elapsed:.3f}s")
            self.assertEqual(progress[-1]["taskId"], "budget-short-1")

    def test_07_real_clock_global_budget_convergence_end_to_end(self) -> None:
        """全真实时钟（无时钟偏移）：总预算 3.0s，submit(1.25s)+poll(1.25s)后剩余 ~0.5s < request_timeout(2.0s)，result 在 ~0.5s 切断。"""
        state = {"result_calls": 0}

        class Handler(BaseHTTPRequestHandler):
            protocol_version = "HTTP/1.1"

            def log_message(self, *_args: Any) -> None:
                return

            def do_POST(self) -> None:
                length = int(self.headers.get("Content-Length", "0") or "0")
                if length:
                    self.rfile.read(length)
                _send_json_response(self, {"task_id": "real-budget-1", "task_status": "pending"}, header_delay=1.25)

            def do_GET(self) -> None:
                if "/status/poll/" in self.path:
                    _send_json_response(self, {"task_id": "real-budget-1", "task_status": "success"}, header_delay=1.25)
                    return
                state["result_calls"] += 1
                _send_json_response(
                    self,
                    {"status": "success", "document": {"json_content": {}, "md_content": "late"}},
                    header_delay=0.25,
                    body_delay=1.20,
                )

        with _LoopbackServer(Handler) as srv:
            settings = DoclingSettings(
                base_url=srv.base_url,
                request_timeout_seconds=2.0,  # type: ignore[arg-type]
                poll_interval_millis=50,
                document_timeout=1,  # 总预算 3.0s
            )
            req_times: list[float] = []

            def authorize_hook() -> None:
                req_times.append(time.monotonic())

            t0 = time.monotonic()
            with self.assertRaises(SessionError) as ctx:
                DoclingParser(settings).parse(
                    self.sample_pdf,
                    "real_budget.pdf",
                    "application/pdf",
                    authorize=authorize_hook,
                )
            total_elapsed = time.monotonic() - t0
            result_elapsed = time.monotonic() - req_times[-1]

            self.assertEqual(ctx.exception.status, 504)
            self.assertEqual(ctx.exception.code, "DOCLING_TIMEOUT")
            self.assertEqual(state["result_calls"], 1)
            self.assertGreaterEqual(total_elapsed, 2.95)
            self.assertLessEqual(total_elapsed, 3.20, f"端到端真实总预算漂移超标: {total_elapsed:.3f}s")
            self.assertLessEqual(result_elapsed, 0.70, f"result 未按剩余 ~0.5s 截断: {result_elapsed:.3f}s")

    def test_08_connect_header_and_read_idle_timeouts(self) -> None:
        """分别验证建连超时、响应头超时、读空闲超时均按剩余截止时间截断并保持语义准确。"""
        # 1) 建连超时（通过本地 AsyncBaseTransport 确定性触发 connect_tcp.started -> 0.5s 剩余预算截断）
        transport = _SlowConnectAsyncTransport(delay_seconds=2.5)
        async_client = httpx.AsyncClient(transport=transport)
        try:
            settings_conn = DoclingSettings(
                base_url="http://127.0.0.1:19999",
                request_timeout_seconds=1.0,  # type: ignore[arg-type]
                poll_interval_millis=50,
                document_timeout=2,
            )
            events_conn: list[dict[str, Any]] = []
            t0 = time.monotonic()
            with self.assertRaises(SessionError) as conn_ctx:
                DoclingParser(settings_conn, http_client=async_client).parse(
                    self.sample_pdf,
                    "connect_timeout.pdf",
                    "application/pdf",
                    progress=events_conn.append,
                )
            conn_elapsed = time.monotonic() - t0

            self.assertEqual(conn_ctx.exception.status, 502)
            self.assertEqual(conn_ctx.exception.code, "DOCLING_UNAVAILABLE")
            self.assertEqual(events_conn[-1]["state"], "NOT_SUBMITTED")
            self.assertEqual(check_docling_retry_state(events_conn[-1]), {})
            self.assertTrue(transport.cancelled)
            self.assertGreaterEqual(conn_elapsed, 0.95)
            self.assertLessEqual(conn_elapsed, 1.15, f"建连超时超标: {conn_elapsed:.3f}s")

            # 1b) 建连超时同样受更短剩余全局预算截断（request_timeout=5.0，全局剩余 0.5s）
            transport.cancelled = False
            settings_conn_short = DoclingSettings(
                base_url="http://127.0.0.1:19999",
                request_timeout_seconds=5.0,  # type: ignore[arg-type]
                poll_interval_millis=50,
                document_timeout=1,  # 总预算 6.0s
            )
            delta_box = {"offset": 0.0}
            conn_short_t0 = {"t": 0.0}

            def conn_clock() -> float:
                return time.monotonic() + delta_box["offset"]

            def conn_auth() -> None:
                delta_box["offset"] = 5.50
                conn_short_t0["t"] = time.monotonic()

            with self.assertRaises(SessionError) as conn_short_ctx:
                DoclingParser(settings_conn_short, http_client=async_client, clock_fn=conn_clock).parse(
                    self.sample_pdf,
                    "connect_short_budget.pdf",
                    "application/pdf",
                    authorize=conn_auth,
                )
            conn_short_elapsed = time.monotonic() - conn_short_t0["t"]
            self.assertEqual(conn_short_ctx.exception.code, "DOCLING_UNAVAILABLE")
            self.assertTrue(transport.cancelled)
            self.assertGreaterEqual(conn_short_elapsed, 0.42)
            self.assertLessEqual(conn_short_elapsed, 0.68, f"建连未按 0.5s 剩余预算截断: {conn_short_elapsed:.3f}s")
        finally:
            asyncio.run(async_client.aclose())

        # 2) 响应头超时（TCP 建连并读完请求后，服务端不发响应头）
        with _RawTcpCloseObserverServer(mode="header_timeout", hold_seconds=2.5) as srv_hdr:
            settings_hdr = DoclingSettings(
                base_url=srv_hdr.base_url,
                request_timeout_seconds=1.0,  # type: ignore[arg-type]
                poll_interval_millis=50,
                document_timeout=2,
            )
            events_hdr: list[dict[str, Any]] = []
            t0 = time.monotonic()
            with self.assertRaises(SessionError) as hdr_ctx:
                DoclingParser(settings_hdr).parse(
                    self.sample_pdf,
                    "header_timeout.pdf",
                    "application/pdf",
                    progress=events_hdr.append,
                )
            hdr_elapsed = time.monotonic() - t0
            self.assertEqual(hdr_ctx.exception.status, 502)
            self.assertEqual(hdr_ctx.exception.code, "DOCLING_SUBMISSION_UNKNOWN")
            self.assertEqual(events_hdr[-1]["state"], "UNKNOWN")
            self.assertGreaterEqual(hdr_elapsed, 0.95)
            self.assertLessEqual(hdr_elapsed, 1.15, f"响应头超时超标: {hdr_elapsed:.3f}s")
            time.sleep(0.15)
            self.assertTrue(srv_hdr.close_events and srv_hdr.close_events[0]["closedEarly"])
            self.assertLessEqual(srv_hdr.close_events[0]["closedAt"], 1.35)

        # 3) 读空闲超时（立即发响应头后，服务端不再发送正文）
        with _RawTcpCloseObserverServer(mode="read_idle", header_delay=0.0, hold_seconds=2.5) as srv_idle:
            settings_idle = DoclingSettings(
                base_url=srv_idle.base_url,
                request_timeout_seconds=1.0,  # type: ignore[arg-type]
                poll_interval_millis=50,
                document_timeout=2,
            )
            events_idle: list[dict[str, Any]] = []
            t0 = time.monotonic()
            with self.assertRaises(SessionError) as idle_ctx:
                DoclingParser(settings_idle).parse(
                    self.sample_pdf,
                    "read_idle_timeout.pdf",
                    "application/pdf",
                    progress=events_idle.append,
                )
            idle_elapsed = time.monotonic() - t0
            self.assertEqual(idle_ctx.exception.status, 502)
            self.assertEqual(idle_ctx.exception.code, "DOCLING_SUBMISSION_UNKNOWN")
            self.assertEqual(events_idle[-1]["state"], "UNKNOWN")
            self.assertGreaterEqual(idle_elapsed, 0.95)
            self.assertLessEqual(idle_elapsed, 1.15, f"读空闲超时超标: {idle_elapsed:.3f}s")
            time.sleep(0.15)
            self.assertTrue(srv_idle.close_events and srv_idle.close_events[0]["closedEarly"])
            self.assertLessEqual(srv_idle.close_events[0]["closedAt"], 1.35)

    def test_09_repeated_timeouts_no_thread_connection_or_warning_leak(self) -> None:
        """取消清理与无泄漏：连续多次超时（含主线程与运行中事件循环内同步调用），验证零线程泄露、连接及时 EOF、零 Warning/未捕获异常。"""
        unraisable_errors: list[Any] = []
        orig_unraisable = sys.unraisablehook

        def _capture_unraisable(args: Any) -> None:
            unraisable_errors.append(args)
            orig_unraisable(args)

        sys.unraisablehook = _capture_unraisable
        try:
            with _RawTcpCloseObserverServer(mode="split_delay", header_delay=0.62, hold_seconds=2.5) as srv:
                settings = DoclingSettings(
                    base_url=srv.base_url,
                    request_timeout_seconds=1.0,  # type: ignore[arg-type]
                    poll_interval_millis=50,
                    document_timeout=2,
                )
                with warnings.catch_warnings(record=True) as caught:
                    warnings.simplefilter("always")
                    threads_before = set(threading.enumerate())

                    # 连续 3 次普通同步调用硬超时
                    for idx in range(3):
                        t0 = time.monotonic()
                        with self.assertRaises(SessionError) as ctx:
                            DoclingParser(settings).parse(
                                self.sample_pdf, f"leak_sync_{idx}.pdf", "application/pdf"
                            )
                        elapsed = time.monotonic() - t0
                        self.assertEqual(ctx.exception.code, "DOCLING_SUBMISSION_UNKNOWN")
                        self.assertGreaterEqual(elapsed, 0.95)
                        self.assertLessEqual(elapsed, 1.15)
                        self.assertEqual([t.name for t in threading.enumerate() if "docling" in t.name.lower()], [])

                    # 连续 2 次已有运行中事件循环内同步调用硬超时
                    async def _run_in_loop_twice() -> list[float]:
                        durations: list[float] = []
                        for idx in range(2):
                            t0 = time.monotonic()
                            with self.assertRaises(SessionError) as ctx:
                                DoclingParser(settings).parse(
                                    self.sample_pdf, f"leak_loop_{idx}.pdf", "application/pdf"
                                )
                            durations.append(time.monotonic() - t0)
                            self.assertEqual(ctx.exception.code, "DOCLING_SUBMISSION_UNKNOWN")
                            self.assertEqual(
                                [t.name for t in threading.enumerate() if "docling" in t.name.lower()], []
                            )
                        return durations

                    loop_durations = asyncio.run(_run_in_loop_twice())
                    for dur in loop_durations:
                        self.assertGreaterEqual(dur, 0.95)
                        self.assertLessEqual(dur, 1.18)

                    # 精确等待本测试服务端创建的所有连接处理线程退出并触发 GC 检查析构告警
                    srv.join_workers(timeout=2.0)
                    gc.collect()
                    leaked_new_threads = [
                        t.name for t in threading.enumerate() if t not in threads_before and t.is_alive()
                    ]

                self.assertEqual(
                    leaked_new_threads,
                    [],
                    f"连续超时后本测试期间新建线程存在残留: {leaked_new_threads}",
                )
                self.assertEqual([t.name for t in threading.enumerate() if "docling" in t.name.lower()], [])
                self.assertEqual(len(srv.close_events), 5)
                for idx, ev in enumerate(srv.close_events):
                    self.assertTrue(ev["closedEarly"], f"第 {idx + 1} 次超时连接未被服务端及时观测到关闭/EOF")
                    self.assertLessEqual(
                        ev["closedAt"], 1.35, f"第 {idx + 1} 次超时服务端关闭观测过晚: {ev['closedAt']:.3f}s"
                    )

                bad_warnings = [
                    w for w in caught if issubclass(w.category, (ResourceWarning, RuntimeWarning))
                ]
                self.assertEqual(
                    bad_warnings,
                    [],
                    f"检测到 ResourceWarning/RuntimeWarning: {[str(w.message) for w in bad_warnings]}",
                )
                self.assertEqual(unraisable_errors, [], f"检测到未捕获析构异常: {unraisable_errors}")
        finally:
            sys.unraisablehook = orig_unraisable

    def test_10_same_parse_recovers_cleanly_after_first_poll_hard_timeout(self) -> None:
        """同一次 parse() 复用 AsyncClient 时，首次 poll 跨头/体硬超时取消后，后续 poll 与 result 不受半闭连接污染。"""
        state = {"polls": 0, "results": 0}

        class Handler(BaseHTTPRequestHandler):
            protocol_version = "HTTP/1.1"

            def log_message(self, *_args: Any) -> None:
                return

            def do_POST(self) -> None:
                length = int(self.headers.get("Content-Length", "0") or "0")
                if length:
                    self.rfile.read(length)
                _send_json_response(self, {"task_id": "pool-recover-1", "task_status": "pending"})

            def do_GET(self) -> None:
                if "/status/poll/" in self.path:
                    state["polls"] += 1
                    if state["polls"] == 1:
                        _send_json_response(
                            self,
                            {"task_id": "pool-recover-1", "task_status": "pending"},
                            header_delay=0.62,
                            body_delay=0.62,
                        )
                        return
                    _send_json_response(self, {"task_id": "pool-recover-1", "task_status": "success"})
                    return
                if "/result/" in self.path:
                    state["results"] += 1
                    _send_json_response(
                        self,
                        {
                            "status": "success",
                            "document": {
                                "json_content": {
                                    "body": {"children": [{"$ref": "#/texts/0"}]},
                                    "texts": [{"label": "text", "text": "连接池取消隔离恢复成功", "prov": [{"page_no": 1}]}],
                                }
                            },
                        },
                    )
                    return
                _send_json_response(self, {"detail": "Not Found"}, status=404)

        with _LoopbackServer(Handler) as srv:
            settings = DoclingSettings(
                base_url=srv.base_url,
                request_timeout_seconds=1.0,  # type: ignore[arg-type]
                poll_interval_millis=50,
                document_timeout=3,
            )
            timings: dict[str, Any] = {}
            segs = DoclingParser(settings).parse(
                self.sample_pdf,
                "pool_recover.pdf",
                "application/pdf",
                timings_out=timings,
            )
            self.assertEqual(state["polls"], 2)
            self.assertEqual(state["results"], 1)
            self.assertEqual(timings["queryFailures"], 1)
            self.assertEqual(segs[0].text, "连接池取消隔离恢复成功")

    def test_11_sync_client_1s_split_delay_submit_poll_result_and_reuse(self) -> None:
        """注入真实同步 httpx.Client：submit/poll/result 均按 1s 跨头体硬超时切断、服务端观测 EOF，且同一 client 可立即复用。"""
        state: dict[str, Any] = {
            "submit_mode": "slow",
            "poll_mode": "slow",
            "result_mode": "slow",
            "posts": 0,
            "polls": 0,
            "results": 0,
            "disconnects": {},
        }
        state_lock = threading.Lock()

        class Handler(BaseHTTPRequestHandler):
            protocol_version = "HTTP/1.1"

            def log_message(self, *_args: Any) -> None:
                return

            def do_POST(self) -> None:
                length = int(self.headers.get("Content-Length", "0") or "0")
                if length:
                    self.rfile.read(length)
                with state_lock:
                    state["posts"] += 1
                    mode = state["submit_mode"]
                if mode == "slow":
                    disconnected, dur = _send_json_response(
                        self,
                        {"task_id": "sync-submit-late", "task_status": "pending"},
                        header_delay=0.62,
                        body_delay=0.62,
                        keep_alive=True,
                    )
                    with state_lock:
                        state["disconnects"]["submit"] = (disconnected, dur)
                    return
                _send_json_response(
                    self,
                    {"task_id": "sync-task-ok", "task_status": "success"},
                    keep_alive=True,
                )

            def do_GET(self) -> None:
                if self.path == "/health":
                    _send_json_response(self, {"ok": True}, keep_alive=True)
                    return
                if "/status/poll/" in self.path:
                    with state_lock:
                        state["polls"] += 1
                        mode = state["poll_mode"]
                    if mode == "slow":
                        disconnected, dur = _send_json_response(
                            self,
                            {"task_id": "sync-poll-task", "task_status": "success"},
                            header_delay=0.62,
                            body_delay=0.62,
                            keep_alive=True,
                        )
                        with state_lock:
                            state["disconnects"]["poll"] = (disconnected, dur)
                        return
                    _send_json_response(
                        self,
                        {"task_id": "sync-poll-task", "task_status": "success"},
                        keep_alive=True,
                    )
                    return
                if "/result/" in self.path:
                    with state_lock:
                        state["results"] += 1
                        mode = state["result_mode"]
                    if mode == "slow":
                        disconnected, dur = _send_json_response(
                            self,
                            {"status": "success", "document": {"json_content": {}, "md_content": "late"}},
                            header_delay=0.62,
                            body_delay=0.62,
                            keep_alive=True,
                        )
                        with state_lock:
                            state["disconnects"]["result"] = (disconnected, dur)
                        return
                    _send_json_response(
                        self,
                        {
                            "status": "success",
                            "document": {
                                "json_content": {
                                    "body": {"children": [{"$ref": "#/texts/0"}]},
                                    "texts": [
                                        {
                                            "label": "text",
                                            "text": f"同步客户端续查成功:{self.path}",
                                            "prov": [{"page_no": 1}],
                                        }
                                    ],
                                }
                            },
                        },
                        keep_alive=True,
                    )
                    return
                _send_json_response(self, {"detail": "Not Found"}, status=404, keep_alive=True)

        with _LoopbackServer(Handler) as srv:
            settings = DoclingSettings(
                base_url=srv.base_url,
                request_timeout_seconds=1.0,  # type: ignore[arg-type]
                poll_interval_millis=1200,
                document_timeout=1,  # 总预算 2.0s，便于精确测量单次 poll/result 1.0s 硬超时
            )
            client = httpx.Client(trust_env=False)
            try:
                parser = DoclingParser(settings, http_client=client)

                # A. submit 阶段：0.62s 响应头 + 0.62s 正文 -> ~1.0s 中断、DOCLING_SUBMISSION_UNKNOWN / UNKNOWN
                submit_progress: list[dict[str, Any]] = []
                submit_timings: dict[str, Any] = {}
                t0 = time.monotonic()
                with self.assertRaises(SessionError) as submit_ctx:
                    parser.parse(
                        self.sample_pdf,
                        "sync_submit.pdf",
                        "application/pdf",
                        progress=submit_progress.append,
                        timings_out=submit_timings,
                    )
                submit_elapsed = time.monotonic() - t0
                self.assertEqual(submit_ctx.exception.status, 502)
                self.assertEqual(submit_ctx.exception.code, "DOCLING_SUBMISSION_UNKNOWN")
                self.assertEqual(submit_progress[-1]["state"], "UNKNOWN")
                self.assertGreaterEqual(submit_elapsed, 0.94, f"sync submit 过早失败: {submit_elapsed:.3f}s")
                self.assertLessEqual(submit_elapsed, 1.15, f"sync submit 跨头体超标: {submit_elapsed:.3f}s")
                self.assertLessEqual(submit_timings["submitMs"], 1150)

                # 防盲目重发契约保持不变
                with self.assertRaises(SessionError) as retry_ctx:
                    check_docling_retry_state(submit_progress[-1])
                self.assertEqual(retry_ctx.exception.status, 409)
                self.assertEqual(retry_ctx.exception.code, "DOCLING_SUBMISSION_UNKNOWN")

                # 立即复用同一个同步 httpx.Client 发起正常请求成功（连接池洁净）
                self.assertEqual(
                    parser._request_json(client, "GET", "/health", phase="poll", authorize=lambda: None, timeout_seconds=1),
                    {"ok": True},
                )

                # B. poll 阶段：复用同一个同步 httpx.Client（已含 keep-alive 空闲连接），1s 硬超时 -> DOCLING_TIMEOUT 保留 taskId
                poll_started: list[float] = []
                poll_first_elapsed: list[float] = []

                def poll_auth() -> None:
                    poll_started.append(time.monotonic())

                def poll_sleep(sec: float) -> None:
                    if not poll_first_elapsed and poll_started:
                        poll_first_elapsed.append(time.monotonic() - poll_started[-1])
                    time.sleep(sec)

                poll_parser = DoclingParser(settings, http_client=client, sleep_fn=poll_sleep)
                prev_poll = {
                    "engine": "DOCLING",
                    "taskId": "sync-poll-task",
                    "endpoint": srv.base_url,
                    "state": "pending",
                    "options": {},
                }
                with self.assertRaises(SessionError) as poll_ctx:
                    poll_parser.parse(
                        self.sample_pdf,
                        "sync_poll.pdf",
                        "application/pdf",
                        previous=prev_poll,
                        authorize=poll_auth,
                    )
                self.assertEqual(poll_ctx.exception.status, 504)
                self.assertEqual(poll_ctx.exception.code, "DOCLING_TIMEOUT")
                self.assertEqual(len(poll_first_elapsed), 1)
                self.assertGreaterEqual(poll_first_elapsed[0], 0.94)
                self.assertLessEqual(poll_first_elapsed[0], 1.15, f"sync poll 跨头体超标: {poll_first_elapsed[0]:.3f}s")

                # 使用同一个同步 httpx.Client 续查 poll 原任务恢复成功（零重复 POST）
                posts_before_resume = state["posts"]
                state["poll_mode"] = "ok"
                state["result_mode"] = "ok"
                carried_poll = check_docling_retry_state(prev_poll)
                self.assertEqual(carried_poll["parser"]["taskId"], "sync-poll-task")
                segs_poll = parser.parse(
                    self.sample_pdf,
                    "sync_poll.pdf",
                    "application/pdf",
                    previous=carried_poll["parser"],
                )
                self.assertEqual(state["posts"], posts_before_resume)
                self.assertIn("sync-poll-task", segs_poll[0].text)

                # C. result 阶段：复用同一个同步 httpx.Client，submit 秒返 success 后 result 跨头体 1s 硬超时
                state["submit_mode"] = "ok"
                state["result_mode"] = "slow"
                res_started: list[float] = []
                res_first_elapsed: list[float] = []

                def res_auth() -> None:
                    res_started.append(time.monotonic())

                def res_sleep(sec: float) -> None:
                    if not res_first_elapsed and res_started:
                        res_first_elapsed.append(time.monotonic() - res_started[-1])
                    time.sleep(sec)

                res_progress: list[dict[str, Any]] = []
                res_parser = DoclingParser(settings, http_client=client, sleep_fn=res_sleep)
                with self.assertRaises(SessionError) as res_ctx:
                    res_parser.parse(
                        self.sample_pdf,
                        "sync_result.pdf",
                        "application/pdf",
                        authorize=res_auth,
                        progress=res_progress.append,
                    )
                self.assertEqual(res_ctx.exception.status, 504)
                self.assertEqual(res_ctx.exception.code, "DOCLING_TIMEOUT")
                self.assertEqual(len(res_first_elapsed), 1)
                self.assertGreaterEqual(res_first_elapsed[0], 0.94)
                self.assertLessEqual(res_first_elapsed[0], 1.15, f"sync result 跨头体超标: {res_first_elapsed[0]:.3f}s")
                self.assertEqual(res_progress[-1]["taskId"], "sync-task-ok")
                self.assertEqual(res_progress[-1]["state"], "success")

                # 使用同一个同步 httpx.Client 续查 result 原任务恢复成功（零重复 POST）
                posts_before_res_resume = state["posts"]
                state["result_mode"] = "ok"
                carried_res = check_docling_retry_state(res_progress[-1])
                segs_res = parser.parse(
                    self.sample_pdf,
                    "sync_result.pdf",
                    "application/pdf",
                    previous=carried_res["parser"],
                )
                self.assertEqual(state["posts"], posts_before_res_resume)
                self.assertIn("sync-task-ok", segs_res[0].text)

                # 校验 submit / poll / result 三次硬超时均被服务端明确观测到断开/EOF
                client.close()
                srv.join_handlers(timeout=2.0)
                for phase_name in ("submit", "poll", "result"):
                    self.assertIn(phase_name, state["disconnects"], f"缺少服务端断开记录: {phase_name}")
                    disconnected, dur = state["disconnects"][phase_name]
                    self.assertTrue(disconnected, f"sync {phase_name} 超时后服务端未观测到断开/EOF")
                    self.assertLessEqual(dur, 1.35, f"sync {phase_name} 服务端观测断开过晚: {dur:.3f}s")
            finally:
                client.close()

    def test_12_sync_client_trickle_stream_disconnect_and_reuse(self) -> None:
        """注入真实同步 httpx.Client：分段慢流在 ~1.0s 硬超时切断、服务端观测 EOF，且同一 client 立即正常解析成功。"""
        state: dict[str, Any] = {"trickle": True, "disconnected": False, "disconnect_dur": 0.0}

        class Handler(BaseHTTPRequestHandler):
            protocol_version = "HTTP/1.1"

            def log_message(self, *_args: Any) -> None:
                return

            def do_POST(self) -> None:
                length = int(self.headers.get("Content-Length", "0") or "0")
                if length:
                    self.rfile.read(length)
                if state["trickle"]:
                    disconnected, dur = _send_json_response(
                        self,
                        {"task_id": "sync-trickle-0123456789abcdef", "task_status": "pending", "pad": "slow"},
                        trickle_chunk_size=8,
                        trickle_interval=0.25,
                        keep_alive=True,
                    )
                    state["disconnected"] = disconnected
                    state["disconnect_dur"] = dur
                    return
                _send_json_response(self, {"task_id": "sync-trickle-ok", "task_status": "success"}, keep_alive=True)

            def do_GET(self) -> None:
                if "/result/" in self.path:
                    _send_json_response(
                        self,
                        {"status": "success", "document": {"json_content": {}, "md_content": "同步慢流后复用成功"}},
                        keep_alive=True,
                    )
                    return
                _send_json_response(self, {"task_id": "sync-trickle-ok", "task_status": "success"}, keep_alive=True)

        with _LoopbackServer(Handler) as srv:
            settings = DoclingSettings(
                base_url=srv.base_url,
                request_timeout_seconds=1.0,  # type: ignore[arg-type]
                poll_interval_millis=50,
                document_timeout=2,
            )
            client = httpx.Client(trust_env=False)
            try:
                parser = DoclingParser(settings, http_client=client)
                progress: list[dict[str, Any]] = []
                t0 = time.monotonic()
                with self.assertRaises(SessionError) as ctx:
                    parser.parse(
                        self.sample_pdf,
                        "sync_trickle.pdf",
                        "application/pdf",
                        progress=progress.append,
                    )
                elapsed = time.monotonic() - t0
                self.assertEqual(ctx.exception.status, 502)
                self.assertEqual(ctx.exception.code, "DOCLING_SUBMISSION_UNKNOWN")
                self.assertEqual(progress[-1]["state"], "UNKNOWN")
                self.assertGreaterEqual(elapsed, 0.94)
                self.assertLessEqual(elapsed, 1.15, f"sync 分段慢流未在 1s 切断: {elapsed:.3f}s")

                # 使用同一个同步 httpx.Client 紧接着完成完整解析
                state["trickle"] = False
                segs = parser.parse(self.sample_pdf, "sync_after_trickle.pdf", "application/pdf")
                self.assertEqual(segs[0].text, "同步慢流后复用成功")

                client.close()
                srv.join_handlers(timeout=2.0)
                self.assertTrue(state["disconnected"], "同步分段慢流超时后服务端未观测到断开/EOF")
                self.assertLessEqual(state["disconnect_dur"], 1.35)
            finally:
                client.close()

    def test_13_sync_client_shorter_remaining_global_budget_and_reuse(self) -> None:
        """注入真实同步 httpx.Client：单次超时 5s 但剩余全局预算仅 0.5s -> 必须在 ~0.5s 切断，且同一 client 可续查成功。"""
        state: dict[str, Any] = {"slow_result": True, "disconnected": False, "disconnect_dur": 0.0, "posts": 0}

        class Handler(BaseHTTPRequestHandler):
            protocol_version = "HTTP/1.1"

            def log_message(self, *_args: Any) -> None:
                return

            def do_POST(self) -> None:
                length = int(self.headers.get("Content-Length", "0") or "0")
                if length:
                    self.rfile.read(length)
                state["posts"] += 1
                _send_json_response(self, {"task_id": "sync-budget-1", "task_status": "success"}, keep_alive=True)

            def do_GET(self) -> None:
                if "/status/poll/" in self.path:
                    _send_json_response(self, {"task_id": "sync-budget-1", "task_status": "success"}, keep_alive=True)
                    return
                if state["slow_result"]:
                    disconnected, dur = _send_json_response(
                        self,
                        {"status": "success", "document": {"json_content": {}, "md_content": "late"}},
                        header_delay=0.30,
                        body_delay=0.80,
                        keep_alive=True,
                    )
                    state["disconnected"] = disconnected
                    state["disconnect_dur"] = dur
                    return
                _send_json_response(
                    self,
                    {"status": "success", "document": {"json_content": {}, "md_content": "同步短预算续查成功"}},
                    keep_alive=True,
                )

        with _LoopbackServer(Handler) as srv:
            settings = DoclingSettings(
                base_url=srv.base_url,
                request_timeout_seconds=5.0,  # type: ignore[arg-type]
                poll_interval_millis=50,
                document_timeout=1,  # 总预算 6.0s
            )
            client = httpx.Client(trust_env=False)
            try:
                clock_offset = {"delta": 0.0}
                result_t0 = {"t": 0.0}
                auth_calls = {"n": 0}

                def shifted_clock() -> float:
                    return time.monotonic() + clock_offset["delta"]

                def auth_hook() -> None:
                    auth_calls["n"] += 1
                    if auth_calls["n"] == 2:
                        # submit 结束后将剩余全局预算精准压至 0.50s（远小于单次超时 5.0s）
                        clock_offset["delta"] = 5.50
                        result_t0["t"] = time.monotonic()

                progress: list[dict[str, Any]] = []
                parser = DoclingParser(settings, http_client=client, clock_fn=shifted_clock)
                with self.assertRaises(SessionError) as ctx:
                    parser.parse(
                        self.sample_pdf,
                        "sync_short_budget.pdf",
                        "application/pdf",
                        authorize=auth_hook,
                        progress=progress.append,
                    )
                result_elapsed = time.monotonic() - result_t0["t"]
                self.assertEqual(ctx.exception.status, 504)
                self.assertEqual(ctx.exception.code, "DOCLING_TIMEOUT")
                self.assertGreaterEqual(result_elapsed, 0.42)
                self.assertLessEqual(result_elapsed, 0.68, f"sync 客户端未按 0.5s 剩余预算截断: {result_elapsed:.3f}s")
                self.assertEqual(progress[-1]["taskId"], "sync-budget-1")

                # 恢复后使用同一个同步 httpx.Client 续查原任务（零重复 POST）
                state["slow_result"] = False
                carried = check_docling_retry_state(progress[-1])
                segs = DoclingParser(settings, http_client=client).parse(
                    self.sample_pdf,
                    "sync_short_budget.pdf",
                    "application/pdf",
                    previous=carried["parser"],
                )
                self.assertEqual(state["posts"], 1)
                self.assertEqual(segs[0].text, "同步短预算续查成功")

                client.close()
                srv.join_handlers(timeout=2.0)
                self.assertTrue(state["disconnected"], "同步短预算超时后服务端未观测到断开/EOF")
                self.assertLessEqual(state["disconnect_dur"], 0.85)
            finally:
                client.close()

    def test_14_sync_client_connect_and_tls_timeout_not_submitted_and_retryable(self) -> None:
        """注入真实同步 httpx.Client：建连/TLS 握手超时返回 DOCLING_UNAVAILABLE/NOT_SUBMITTED、服务端观测 EOF 且可重试。"""
        with _RawTcpCloseObserverServer(mode="tls_handshake_stall", hold_seconds=2.5) as tls_srv:
            client = httpx.Client(trust_env=False, verify=False)
            try:
                # 1) 1s 预算 TLS 建连握手挂起
                settings_1s = DoclingSettings(
                    base_url=f"https://127.0.0.1:{tls_srv.port}",
                    request_timeout_seconds=1.0,  # type: ignore[arg-type]
                    poll_interval_millis=50,
                    document_timeout=2,
                )
                events_1s: list[dict[str, Any]] = []
                t0 = time.monotonic()
                with self.assertRaises(SessionError) as ctx_1s:
                    DoclingParser(settings_1s, http_client=client).parse(
                        self.sample_pdf,
                        "sync_tls_1s.pdf",
                        "application/pdf",
                        progress=events_1s.append,
                    )
                elapsed_1s = time.monotonic() - t0
                self.assertEqual(ctx_1s.exception.status, 502)
                self.assertEqual(ctx_1s.exception.code, "DOCLING_UNAVAILABLE")
                self.assertEqual(events_1s[-1]["state"], "NOT_SUBMITTED")
                self.assertEqual(check_docling_retry_state(events_1s[-1]), {})
                self.assertGreaterEqual(elapsed_1s, 0.94)
                self.assertLessEqual(elapsed_1s, 1.15, f"sync TLS 建连超时超标: {elapsed_1s:.3f}s")

                # 2) 更短剩余全局预算（request_timeout=5s，剩余全局预算 0.5s）下的同步建连超时
                settings_short = DoclingSettings(
                    base_url=f"https://127.0.0.1:{tls_srv.port}",
                    request_timeout_seconds=5.0,  # type: ignore[arg-type]
                    poll_interval_millis=50,
                    document_timeout=1,  # 总预算 6.0s
                )
                delta_box = {"offset": 0.0}
                short_t0 = {"t": 0.0}

                def shifted_clock() -> float:
                    return time.monotonic() + delta_box["offset"]

                def auth_hook() -> None:
                    delta_box["offset"] = 5.50
                    short_t0["t"] = time.monotonic()

                events_short: list[dict[str, Any]] = []
                with self.assertRaises(SessionError) as ctx_short:
                    DoclingParser(settings_short, http_client=client, clock_fn=shifted_clock).parse(
                        self.sample_pdf,
                        "sync_tls_short.pdf",
                        "application/pdf",
                        authorize=auth_hook,
                        progress=events_short.append,
                    )
                elapsed_short = time.monotonic() - short_t0["t"]
                self.assertEqual(ctx_short.exception.status, 502)
                self.assertEqual(ctx_short.exception.code, "DOCLING_UNAVAILABLE")
                self.assertEqual(events_short[-1]["state"], "NOT_SUBMITTED")
                self.assertGreaterEqual(elapsed_short, 0.42)
                self.assertLessEqual(elapsed_short, 0.68, f"sync 短预算建连超时超标: {elapsed_short:.3f}s")

                # 确认两次建连超时服务端均观测到及时断开/EOF，且同一同步客户端随后可正常访问健康服务
                tls_srv.join_workers(timeout=2.0)
                self.assertEqual(len(tls_srv.close_events), 2)
                self.assertTrue(tls_srv.close_events[0]["closedEarly"])
                self.assertLessEqual(tls_srv.close_events[0]["closedAt"], 1.35)
                self.assertTrue(tls_srv.close_events[1]["closedEarly"])
                self.assertLessEqual(tls_srv.close_events[1]["closedAt"], 0.85)

                class OkHandler(BaseHTTPRequestHandler):
                    protocol_version = "HTTP/1.1"

                    def log_message(self, *_args: Any) -> None:
                        return

                    def do_GET(self) -> None:
                        _send_json_response(self, {"ok": True}, keep_alive=True)

                with _LoopbackServer(OkHandler) as ok_srv:
                    ok_parser = DoclingParser(
                        DoclingSettings(base_url=ok_srv.base_url, request_timeout_seconds=2, document_timeout=2),
                        http_client=client,
                    )
                    self.assertEqual(
                        ok_parser._request_json(
                            client, "GET", "/ok", phase="poll", authorize=lambda: None, timeout_seconds=2
                        ),
                        {"ok": True},
                    )
                self.assertEqual([t.name for t in threading.enumerate() if "docling" in t.name.lower()], [])
            finally:
                client.close()

    def test_15_sync_client_repeated_timeouts_pool_reuse_zero_thread_leak(self) -> None:
        """同一个真实同步 httpx.Client 连续多次硬超时（含 keep-alive 复用连接）与正常请求交替，零线程/连接/告警泄漏。"""
        unraisable_errors: list[Any] = []
        orig_unraisable = sys.unraisablehook

        def _capture_unraisable(args: Any) -> None:
            unraisable_errors.append(args)
            orig_unraisable(args)

        disconnects: list[tuple[bool, float]] = []
        disconnect_lock = threading.Lock()

        class Handler(BaseHTTPRequestHandler):
            protocol_version = "HTTP/1.1"

            def log_message(self, *_args: Any) -> None:
                return

            def do_GET(self) -> None:
                if self.path == "/ok":
                    _send_json_response(self, {"ok": True}, keep_alive=True)
                    return
                disconnected, dur = _send_json_response(
                    self,
                    {"task_id": "repeat-late", "task_status": "pending"},
                    header_delay=0.62,
                    body_delay=0.62,
                    keep_alive=True,
                )
                with disconnect_lock:
                    disconnects.append((disconnected, dur))

        sys.unraisablehook = _capture_unraisable
        try:
            with _LoopbackServer(Handler) as srv:
                settings = DoclingSettings(
                    base_url=srv.base_url,
                    request_timeout_seconds=1.0,  # type: ignore[arg-type]
                    poll_interval_millis=50,
                    document_timeout=2,
                )
                client = httpx.Client(trust_env=False)
                try:
                    parser = DoclingParser(settings, http_client=client)
                    with warnings.catch_warnings(record=True) as caught:
                        warnings.simplefilter("always")
                        threads_before = set(threading.enumerate())

                        # 连续 4 轮：每轮先触发 1s 跨头体硬超时，紧接用同一 client 发起正常 keep-alive 请求（下一轮复用该空闲连接再超时）
                        for round_idx in range(4):
                            t0 = time.monotonic()
                            with self.assertRaises(SessionError) as ctx:
                                parser._request_json(
                                    client,
                                    "GET",
                                    f"/slow?r={round_idx}",
                                    phase="submit",
                                    authorize=lambda: None,
                                    timeout_seconds=1,
                                )
                            elapsed = time.monotonic() - t0
                            self.assertEqual(ctx.exception.code, "DOCLING_SUBMISSION_UNKNOWN")
                            self.assertGreaterEqual(elapsed, 0.94, f"第 {round_idx + 1} 轮过早失败: {elapsed:.3f}s")
                            self.assertLessEqual(elapsed, 1.15, f"第 {round_idx + 1} 轮超标: {elapsed:.3f}s")
                            self.assertEqual(
                                [t.name for t in threading.enumerate() if "docling" in t.name.lower()], []
                            )
                            self.assertEqual(
                                parser._request_json(
                                    client, "GET", "/ok", phase="submit", authorize=lambda: None, timeout_seconds=1
                                ),
                                {"ok": True},
                            )

                        # 关闭客户端释放 keep-alive 连接，精确等待本测试服务端所有 handler 线程退出
                        client.close()
                        srv.join_handlers(timeout=2.0)
                        gc.collect()
                        leaked_new_threads = [
                            t.name for t in threading.enumerate() if t not in threads_before and t.is_alive()
                        ]

                    self.assertEqual(
                        leaked_new_threads,
                        [],
                        f"同步 client 连续超时后本测试期间新建线程残留: {leaked_new_threads}",
                    )
                    self.assertEqual([t.name for t in threading.enumerate() if "docling" in t.name.lower()], [])
                    self.assertEqual(len(disconnects), 4)
                    for idx, (disconnected, dur) in enumerate(disconnects):
                        self.assertTrue(disconnected, f"第 {idx + 1} 轮超时服务端未观测到断开/EOF")
                        self.assertLessEqual(dur, 1.35, f"第 {idx + 1} 轮服务端断开观测过晚: {dur:.3f}s")

                    bad_warnings = [
                        w for w in caught if issubclass(w.category, (ResourceWarning, RuntimeWarning))
                    ]
                    self.assertEqual(
                        bad_warnings,
                        [],
                        f"检测到 ResourceWarning/RuntimeWarning: {[str(w.message) for w in bad_warnings]}",
                    )
                    self.assertEqual(unraisable_errors, [], f"检测到未捕获析构异常: {unraisable_errors}")
                finally:
                    client.close()
        finally:
            sys.unraisablehook = orig_unraisable


if __name__ == "__main__":
    unittest.main()
