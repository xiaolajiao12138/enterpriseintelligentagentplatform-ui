"""MIMS 补采游标窗口单元测试与独立临时 PostgreSQL 端到端测试。

覆盖目标（对齐 Java AttachmentMigrationService / MimsAttachmentCollector / AttachmentLedger）：
1. 显式 mimsFrom 手动补采较新窗口时，不读取也不推进默认共享游标，随后定时同步仍能补齐较早附件；
2. 定时/增量同步（无 mimsFrom 且 incremental=True）读取共享水位并回退 120 秒重叠窗口；
3. 推进条件严格校验：完整扫描到合法空页 + limitPerKind 为空 + 无显式 mimsFrom + 无 MIMS 失败 + 非空最大时间（含全 DWG）；
4. 覆盖多页分页、同时间多条、重复页/分页失败、单件下载失败可重试不丢水位、重建实例重启续跑、重复采集幂等与游标 SQL 次数检查。
"""

from __future__ import annotations

import base64
from collections import Counter
from hashlib import sha256
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import os
from pathlib import Path
import re
import secrets
import subprocess
import sys
from tempfile import TemporaryDirectory
import threading
import unittest
from unittest.mock import patch
from urllib.parse import unquote, urlsplit

from fastapi.testclient import TestClient
from sqlalchemy import create_engine, event, text
from sqlalchemy.engine import Engine, URL

ROOT = Path(__file__).resolve().parents[2]
if str(ROOT / "scripts/verification") not in sys.path:
    sys.path.insert(0, str(ROOT / "scripts/verification"))

import main  # noqa: E402
from service.attachment_migration import ScheduleTicketStore  # noqa: E402
from service.http_requests import CredentialCipher  # noqa: E402
from service.local_session import SessionError  # noqa: E402
from service.mims_cursor import (  # noqa: E402
    MIMS_INITIAL_TIME,
    MimsScanProgress,
    MimsScanWindow,
    is_mims_dwg,
    parse_mims_time,
    resolve_mims_window,
    should_advance_mims_cursor,
)

PG_BIN = Path(os.getenv("NEWPLATFORM_TEST_PG_BIN", "D:/PostgreSQL/bin"))


class _FakeScalarResult:
    def __init__(self, value):
        self._value = value

    def scalar_one_or_none(self):
        return self._value


class _FakeConn:
    def __init__(self, cursor_value):
        self._cursor_value = cursor_value
        self.queries = []

    def __enter__(self):
        return self

    def __exit__(self, *_args):
        return False

    def execute(self, statement, params=None):
        self.queries.append(str(statement))
        return _FakeScalarResult(self._cursor_value)


class _FakeEngine:
    def __init__(self, cursor_value):
        self.conn = _FakeConn(cursor_value)

    def connect(self):
        return self.conn


class MimsCursorUnitTests(unittest.TestCase):
    def test_parse_mims_time_strict_validation(self):
        self.assertEqual(parse_mims_time("2026-12-20 08:09:10"), "2026-12-20 08:09:10")
        for bad in ("2026-02-30 00:00:00", "2026-2-3 01:02:03", "", "   ", "2026-12-20T08:09:10", 12345, None):
            with self.assertRaises(SessionError) as ctx:
                parse_mims_time(bad)
            self.assertEqual((ctx.exception.status, ctx.exception.code), (400, "MIMS_SCAN_DATE_INVALID"))

    def test_resolve_mims_window_rules(self):
        # 显式 mimsFrom 不读取数据库水位、不回退 120 秒、标记 explicit_from=True
        eng_explicit = _FakeEngine("2026-12-10 10:00:00")
        w_explicit = resolve_mims_window(eng_explicit, {"mimsFrom": "2026-12-20 00:00:00", "incremental": True})
        self.assertEqual(w_explicit, MimsScanWindow(since="2026-12-20 00:00:00", explicit_from=True, watermark=""))
        self.assertEqual(len(eng_explicit.conn.queries), 0)

        # 纯空白 mimsFrom 等价于未指定，按增量水位回退 120 秒
        eng_inc = _FakeEngine("2026-12-15 10:00:00")
        w_inc = resolve_mims_window(eng_inc, {"mimsFrom": "   ", "incremental": True})
        self.assertEqual(
            w_inc,
            MimsScanWindow(since="2026-12-15 09:58:00", explicit_from=False, watermark="2026-12-15 10:00:00"),
        )
        self.assertEqual(len(eng_inc.conn.queries), 1)

        # 水位接近 1970 起点时回退 120 秒钳制到 1970-01-01 00:00:00
        eng_epoch = _FakeEngine("1970-01-01 00:01:00")
        w_epoch = resolve_mims_window(eng_epoch, {"incremental": True})
        self.assertEqual(w_epoch.since, MIMS_INITIAL_TIME)
        self.assertFalse(w_epoch.explicit_from)

        # 增量但无历史水位时从 1970-01-01 00:00:00 起步
        eng_empty = _FakeEngine(None)
        w_empty = resolve_mims_window(eng_empty, {"incremental": True})
        self.assertEqual(w_empty, MimsScanWindow(since=MIMS_INITIAL_TIME, explicit_from=False, watermark=""))

        # 非增量且无 mimsFrom 时直接全量起点且不查水位
        eng_full = _FakeEngine("2026-12-15 10:00:00")
        w_full = resolve_mims_window(eng_full, {"incremental": False})
        self.assertEqual(w_full, MimsScanWindow(since=MIMS_INITIAL_TIME, explicit_from=False, watermark=""))
        self.assertEqual(len(eng_full.conn.queries), 0)

    def test_should_advance_mims_cursor_all_conditions(self):
        base_window = MimsScanWindow(since="2026-12-15 09:58:00", explicit_from=False, watermark="2026-12-15 10:00:00")
        done = MimsScanProgress(complete=True, maximum_created_time="2026-12-20 12:00:00")

        self.assertTrue(should_advance_mims_cursor(base_window, done, limit_per_kind=None, failures=[]))
        # 非 MIMS 失败不影响 MIMS 游标推进
        self.assertTrue(
            should_advance_mims_cursor(
                base_window, done, limit_per_kind=None, failures=[{"kind": "GLOBAL", "reason": "X"}]
            )
        )
        # 显式 mimsFrom 严禁推进
        self.assertFalse(
            should_advance_mims_cursor(
                MimsScanWindow(since="2026-12-20 00:00:00", explicit_from=True),
                done,
                limit_per_kind=None,
                failures=[],
            )
        )
        # 未扫到空页严禁推进
        self.assertFalse(
            should_advance_mims_cursor(
                base_window,
                MimsScanProgress(complete=False, maximum_created_time="2026-12-20 12:00:00"),
                limit_per_kind=None,
                failures=[],
            )
        )
        # 存在 limitPerKind 严禁推进
        self.assertFalse(should_advance_mims_cursor(base_window, done, limit_per_kind=1, failures=[]))
        # 存在任一 MIMS 失败严禁推进
        self.assertFalse(
            should_advance_mims_cursor(
                base_window,
                done,
                limit_per_kind=None,
                failures=[{"kind": "MIMS", "reason": "ATTACHMENT_DOWNLOAD_FAILED"}],
            )
        )
        # 空扫描无最大创建时间不推进
        self.assertFalse(
            should_advance_mims_cursor(
                base_window, MimsScanProgress(complete=True, maximum_created_time=""), limit_per_kind=None, failures=[]
            )
        )

    def test_is_mims_dwg_detection(self):
        self.assertTrue(is_mims_dwg("锅炉总图.DWG"))
        self.assertTrue(is_mims_dwg("图纸", "image/vnd.dwg"))
        self.assertTrue(is_mims_dwg("图纸", ".DWG"))
        self.assertFalse(is_mims_dwg("检验报告.pdf", "application/pdf"))


class MockMimsUpstream:
    """支持真分页、同时间多条、DWG、重复整页、指定页故障和单件下载故障的本地 MIMS 替身。"""

    def __init__(self) -> None:
        self.records: list[dict] = []
        self.payloads: dict[str, tuple[bytes, str]] = {}
        self.list_requests: list[dict] = []
        self.download_requests: list[tuple[str, str]] = []
        self.fail_list_page: int | None = None
        self.repeat_page_mode: bool = False
        self.fail_download_ids: set[str] = set()
        self.qdrant_collections: dict[str, dict] = {}

    def add_record(self, att_id: str, file_name: str, created_time: str, content: str, *, file_type: str = "txt"):
        self.records.append(
            {
                "id": att_id,
                "fileName": file_name,
                "fileType": file_type,
                "createdTime": created_time,
            }
        )
        self.payloads[att_id] = (content.encode("utf-8"), f'"etag-{att_id}"')


def _start_mock_server(state: MockMimsUpstream) -> ThreadingHTTPServer:
    class Handler(BaseHTTPRequestHandler):
        protocol_version = "HTTP/1.1"

        def log_message(self, *_args):
            return

        def _json(self, code: int, payload: object):
            raw = json.dumps(payload, ensure_ascii=False).encode("utf-8")
            self.send_response(code)
            self.send_header("Content-Type", "application/json; charset=utf-8")
            self.send_header("Content-Length", str(len(raw)))
            self.send_header("Connection", "close")
            self.end_headers()
            self.wfile.write(raw)

        def do_GET(self):
            parsed = urlsplit(self.path)
            if parsed.path.startswith("/mims/rest/open/attachments/download/"):
                att_id = unquote(parsed.path.rsplit("/", 1)[-1])
                if_none_match = self.headers.get("If-None-Match") or ""
                state.download_requests.append((att_id, if_none_match))
                if att_id in state.fail_download_ids:
                    self._json(500, {"code": "500", "msg": "injected download error"})
                    return
                if att_id not in state.payloads:
                    self._json(404, {"code": "404", "msg": "not found"})
                    return
                raw, etag = state.payloads[att_id]
                if if_none_match == etag:
                    self.send_response(304)
                    self.send_header("ETag", etag)
                    self.send_header("Content-Length", "0")
                    self.send_header("Connection", "close")
                    self.end_headers()
                    return
                self.send_response(200)
                self.send_header("Content-Type", "text/plain; charset=utf-8")
                self.send_header("ETag", etag)
                self.send_header("Content-Length", str(len(raw)))
                self.send_header("Connection", "close")
                self.end_headers()
                self.wfile.write(raw)
                return
            if parsed.path.startswith("/collections/"):
                col = parsed.path.split("/collections/", 1)[1].split("/", 1)[0]
                if col not in state.qdrant_collections:
                    self._json(404, {"status": {"error": "not found"}})
                    return
                dim = state.qdrant_collections[col]["dim"]
                self._json(
                    200,
                    {"status": "ok", "result": {"config": {"params": {"vectors": {"size": dim, "distance": "Cosine"}}}}},
                )
                return
            self._json(404, {"error": "not_found"})

        def do_PUT(self):
            length = int(self.headers.get("Content-Length", "0") or "0")
            body = json.loads(self.rfile.read(length).decode("utf-8")) if length > 0 else {}
            if "/points" in self.path:
                col = self.path.split("/collections/", 1)[1].split("/points", 1)[0]
                pts = state.qdrant_collections.setdefault(col, {"dim": 4, "points": {}})["points"]
                for p in body.get("points") or []:
                    pts[str(p["id"])] = p
                self._json(200, {"status": "ok", "result": {"status": "completed"}})
                return
            if self.path.startswith("/collections/"):
                col = self.path.split("/collections/", 1)[1].split("?", 1)[0]
                size = int(((body.get("vectors") or {}).get("size")) or 4)
                state.qdrant_collections[col] = {"dim": size, "points": {}}
                self._json(200, {"status": "ok", "result": True})
                return
            self._json(404, {"error": "not_found"})

        def do_POST(self):
            length = int(self.headers.get("Content-Length", "0") or "0")
            body = json.loads(self.rfile.read(length).decode("utf-8")) if length > 0 else {}
            if self.path == "/mims/rest/open/attachments/list":
                page = int(body.get("page", 1))
                size = int(body.get("size", 20))
                since = str(body.get("date") or MIMS_INITIAL_TIME)
                state.list_requests.append({"page": page, "size": size, "date": since})
                if state.fail_list_page is not None and page == state.fail_list_page:
                    self._json(500, {"code": "500", "msg": "injected list failure"})
                    return
                matched = sorted(
                    [r for r in state.records if r["createdTime"] >= since],
                    key=lambda r: (r["createdTime"], r["id"]),
                )
                if state.repeat_page_mode:
                    # 模拟源接口忽略 page，始终返回第 1 页
                    sliced = matched[:size]
                else:
                    sliced = matched[(page - 1) * size : page * size]
                self._json(200, {"code": "200", "data": sliced})
                return
            if self.path == "/v1/embeddings":
                inputs = body.get("input") or []
                if isinstance(inputs, str):
                    inputs = [inputs]
                vecs = [{"object": "embedding", "index": i, "embedding": [0.5, 0.5, 0.5, 0.5]} for i, _ in enumerate(inputs)]
                self._json(200, {"object": "list", "data": vecs})
                return
            self._json(404, {"error": "not_found"})

    srv = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
    threading.Thread(target=srv.serve_forever, daemon=True).start()
    return srv


def _normalize_sql(stmt: str) -> str:
    return re.sub(r"\s+", " ", stmt.strip())


@unittest.skipUnless((PG_BIN / "initdb.exe").exists() or (PG_BIN / "initdb").exists(), "需要本地 PostgreSQL 二进制")
class MimsCursorWindowEndToEndTest(unittest.TestCase):
    def test_mims_cursor_window_pagination_retry_restart_and_idempotency(self):
        from verify_navigation_sql import pg
        from verify_workflow_http import free_port

        emb_secret = "sk-mims-emb-" + secrets.token_hex(6)
        enc_key = base64.b64encode(secrets.token_bytes(32)).decode("ascii")
        state = MockMimsUpstream()
        srv = _start_mock_server(state)
        mock_port = srv.server_address[1]

        try:
            with TemporaryDirectory(prefix="np-mims-cursor-") as tmp:
                root = Path(tmp).resolve()
                if sys.platform == "win32":
                    subprocess.run(
                        ["icacls", str(root), "/grant", "Everyone:(OI)(CI)F", "/Q"],
                        check=True,
                        capture_output=True,
                    )
                data = root / "pgdata"
                pw = secrets.token_urlsafe(18)
                pwfile = root / "pw"
                pwfile.write_text(pw + "\n", encoding="ascii")
                try:
                    pg(
                        PG_BIN,
                        "initdb",
                        "-D",
                        data,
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
                        str(PG_BIN / "pg_ctl"),
                        "-D",
                        str(data),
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
                engine = create_engine(
                    URL.create(
                        "postgresql+psycopg",
                        username="fixture",
                        password=pw,
                        host="127.0.0.1",
                        port=pg_port,
                        database="postgres",
                    )
                )
                try:
                    with engine.connect().execution_options(isolation_level="AUTOCOMMIT") as conn:
                        conn.exec_driver_sql("CREATE SCHEMA newplatform")
                        conn.exec_driver_sql("CREATE ROLE misdb_gims NOLOGIN")
                        for name in ("newplatform_ddl.sql", "newplatform_runtime_dml.sql"):
                            conn.exec_driver_sql((ROOT / "db" / name).read_text(encoding="utf-8"))

                    cipher = CredentialCipher(enc_key)
                    with engine.begin() as db:
                        db.exec_driver_sql(
                            "INSERT INTO newplatform.platform_credential (name, encrypted_value, created_at, updated_at) "
                            "VALUES ('emb.apiKey', %s, now(), now())",
                            (cipher.encrypt("emb.apiKey", emb_secret),),
                        )

                    # 阶段 0：通过标准模拟模式创建并发布 Embedding 模型和 MIMS 知识库
                    cfg_init = root / "deploy-init.yml"
                    cfg_init.write_text(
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
                                    "identity-mode": "simulated",
                                    "knowledge": {
                                        "vector": {"type": "QDRANT", "url": f"http://127.0.0.1:{mock_port}"}
                                    },
                                },
                            },
                            ensure_ascii=False,
                        ),
                        encoding="utf-8",
                    )
                    with patch.dict(
                        os.environ,
                        {
                            "NEWPLATFORM_CONFIG_FILE": str(cfg_init),
                            "NEWPLATFORM_CREDENTIAL_ENCRYPTION_KEY": enc_key,
                            "NEWPLATFORM_MODEL_ALLOWED_ORIGINS": f"http://127.0.0.1:{mock_port}",
                        },
                        clear=False,
                    ):
                        with TestClient(main.create_app()) as c_init:
                            login = c_init.post("/api/auth/login", json={"userName": "star", "password": "star" + "agent"})
                            self.assertEqual(login.status_code, 200, login.text)
                            hdr = {"Cookie": f"NP_SESSION={login.cookies.get('NP_SESSION') or c_init.cookies.get('NP_SESSION')}"}
                            emb = c_init.post(
                                "/api/resources",
                                headers=hdr,
                                json={
                                    "type": "MODEL",
                                    "name": "MIMS测试嵌入模型",
                                    "ownerOrgId": "",
                                    "config": {
                                        "baseUrl": f"http://127.0.0.1:{mock_port}/v1",
                                        "model": "mock-mims-emb",
                                        "credentialRef": "DB:emb.apiKey",
                                        "capabilities": ["EMBEDDING"],
                                        "dimension": 4,
                                    },
                                },
                            ).json()
                            self.assertEqual(c_init.post(f"/api/resources/{emb['id']}/publish", headers=hdr).status_code, 200)
                            kb_mims = c_init.post(
                                "/api/resources",
                                headers=hdr,
                                json={
                                    "type": "KNOWLEDGE",
                                    "name": "金属监督附件库",
                                    "ownerOrgId": "",
                                    "config": {"embeddingModelId": emb["id"]},
                                },
                            ).json()
                            kb_mims_id = kb_mims["id"]
                            self.assertEqual(c_init.post(f"/api/resources/{kb_mims_id}/publish", headers=hdr).status_code, 200)

                    cfg_run = root / "deploy-run.yml"
                    cfg_run.write_text(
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
                                    "identity-mode": "simulated",
                                    "mims": {"base-url": f"http://127.0.0.1:{mock_port}"},
                                    "knowledge": {
                                        "vector": {"type": "QDRANT", "url": f"http://127.0.0.1:{mock_port}"},
                                        "attachment-automation": {
                                            "enabled": True,
                                            "mims-resource-id": kb_mims_id,
                                        },
                                    },
                                },
                            },
                            ensure_ascii=False,
                        ),
                        encoding="utf-8",
                    )

                    def read_cursor() -> str | None:
                        with engine.connect() as db:
                            return db.execute(
                                text(
                                    "SELECT cursor_time FROM newplatform.kb_attachment_target "
                                    "WHERE source_kind='MIMS' AND target_key=''"
                                )
                            ).scalar_one_or_none()

                    def collected_external_ids() -> set[str]:
                        with engine.connect() as db:
                            return {
                                row[0]
                                for row in db.execute(
                                    text(
                                        "SELECT DISTINCT external_id FROM newplatform.kb_attachment_source_version "
                                        "WHERE source_kind='MIMS'"
                                    )
                                ).all()
                            }

                    def count_documents() -> int:
                        with engine.connect() as db:
                            return db.execute(
                                text(
                                    "SELECT COUNT(*) FROM newplatform.kb_document "
                                    "WHERE knowledge_resource_id=:rid AND status_cd='VALID'"
                                ),
                                {"rid": kb_mims_id},
                            ).scalar_one()

                    def open_client():
                        tickets = ScheduleTicketStore()
                        app = main.create_app(schedule_tickets=tickets)
                        return app, tickets

                    def trigger_scheduled(client: TestClient, tickets: ScheduleTicketStore):
                        trig = "trig-" + secrets.token_hex(4)
                        tkt = tickets.issue("system-metal-attachments", trig)
                        return client.post(
                            "/internal/automation/attachment-migrations/system-metal-attachments",
                            headers={"X-Schedule-Trigger": trig, "X-Schedule-Ticket": tkt},
                        )

                    run_env = {
                        "NEWPLATFORM_CONFIG_FILE": str(cfg_run),
                        "NEWPLATFORM_CREDENTIAL_ENCRYPTION_KEY": enc_key,
                        "NEWPLATFORM_MODEL_ALLOWED_ORIGINS": f"http://127.0.0.1:{mock_port}",
                    }

                    with patch.dict(os.environ, run_env, clear=False):
                        app1, tickets1 = open_client()
                        with TestClient(app1) as client:
                            login = client.post("/api/auth/login", json={"userName": "star", "password": "star" + "agent"})
                            self.assertEqual(login.status_code, 200)
                            admin_hdr = {"Cookie": f"NP_SESSION={login.cookies.get('NP_SESSION') or client.cookies.get('NP_SESSION')}"}

                            # =====================================================================
                            # 场景 1：显式较新窗口手动补采后，不推进共享游标；定时同步仍补齐较早附件
                            # =====================================================================
                            state.add_record("m-early-01", "早期主蒸汽管检测.txt", "2026-12-10 10:00:00", "早期附件正文")
                            state.add_record("m-newer-01", "近期过热器检测.txt", "2026-12-20 12:00:00", "近期附件正文")

                            state.list_requests.clear()
                            manual_new = client.post(
                                "/api/knowledge-attachment-migrations",
                                headers=admin_hdr,
                                json={"kinds": ["MIMS"], "mimsFrom": "2026-12-20 00:00:00"},
                            )
                            self.assertEqual(manual_new.status_code, 200, manual_new.text)
                            self.assertEqual(manual_new.json()["counts"]["MIMS"], 1)
                            self.assertEqual(manual_new.json()["failures"], [])
                            self.assertEqual(state.list_requests[0]["date"], "2026-12-20 00:00:00")
                            self.assertEqual(collected_external_ids(), {"m-newer-01"})
                            # 关键断言：显式 mimsFrom 绝对不能推进共享游标！
                            self.assertIsNone(read_cursor(), "显式 mimsFrom 手动补采不得推进默认共享游标")

                            # 紧接着执行定时增量同步：因共享游标仍为空，必须从 1970-01-01 00:00:00 扫描并补齐早期附件
                            state.list_requests.clear()
                            sched1 = trigger_scheduled(client, tickets1)
                            self.assertEqual(sched1.status_code, 200, sched1.text)
                            self.assertTrue(sched1.json()["successful"], sched1.json())
                            self.assertEqual(state.list_requests[0]["date"], MIMS_INITIAL_TIME)
                            self.assertIn("processed=1", sched1.json()["summary"])
                            self.assertIn("unchanged=1", sched1.json()["summary"])
                            self.assertEqual(collected_external_ids(), {"m-early-01", "m-newer-01"})
                            self.assertEqual(count_documents(), 2, "已采集的较新附件应幂等复用，不重复建文档")
                            self.assertEqual(read_cursor(), "2026-12-20 12:00:00")

                            # =====================================================================
                            # 场景 2：已有水位时显式较新窗口补采不覆盖水位；定时同步回退 120s 补齐中间及重叠窗口
                            # =====================================================================
                            state.add_record("m-overlap-01", "边界重叠窗口报告.txt", "2026-12-20 11:59:00", "120秒回看窗口内补录")
                            state.add_record("m-mid-01", "中间窗口报告.txt", "2026-12-22 08:00:00", "中间较早附件")
                            state.add_record("m-latest-01", "最新窗口报告.txt", "2026-12-25 09:00:00", "最新手工补采附件")

                            manual_newer = client.post(
                                "/api/knowledge-attachment-migrations",
                                headers=admin_hdr,
                                json={"kinds": ["MIMS"], "mimsFrom": "2026-12-25 00:00:00", "incremental": True},
                            )
                            self.assertEqual(manual_newer.status_code, 200, manual_newer.text)
                            self.assertEqual(manual_newer.json()["counts"]["MIMS"], 1)
                            # 水位仍应稳稳停留在 2026-12-20 12:00:00
                            self.assertEqual(read_cursor(), "2026-12-20 12:00:00")

                            # 定时增量同步读取水位并回退 120 秒 -> 2026-12-20 11:58:00
                            state.list_requests.clear()
                            sched2 = trigger_scheduled(client, tickets1)
                            self.assertEqual(sched2.status_code, 200, sched2.text)
                            self.assertTrue(sched2.json()["successful"], sched2.json())
                            self.assertEqual(state.list_requests[0]["date"], "2026-12-20 11:58:00")
                            self.assertEqual(
                                collected_external_ids(),
                                {"m-early-01", "m-newer-01", "m-overlap-01", "m-mid-01", "m-latest-01"},
                            )
                            self.assertEqual(count_documents(), 5)
                            self.assertEqual(read_cursor(), "2026-12-25 09:00:00")

                            # =====================================================================
                            # 场景 3：多页分页（25条）+ 同时间多条跨页 + 全 DWG 推进 + 重复页/第2页故障不推进
                            # =====================================================================
                            same_ts = "2026-12-26 10:00:00"
                            for i in range(1, 26):
                                ts = same_ts if 18 <= i <= 23 else f"2026-12-26 09:{i:02d}:00" if i < 18 else f"2026-12-26 10:05:{i:02d}"
                                state.add_record(f"m-page-{i:02d}", f"分页金属检验-{i:02d}.txt", ts, f"分页正文-{i:02d}")

                            # 3a. 第 2 页列表失败：不推进水位
                            state.fail_list_page = 2
                            sched_page_fail = trigger_scheduled(client, tickets1)
                            self.assertEqual(sched_page_fail.status_code, 200)
                            self.assertFalse(sched_page_fail.json()["successful"], "第 2 页失败必须标记失败")
                            self.assertEqual(read_cursor(), "2026-12-25 09:00:00", "分页中途失败不得推进水位")
                            state.fail_list_page = None

                            # 3b. 重复整页响应（MIMS_LIST_REPEATED）：不推进水位
                            state.repeat_page_mode = True
                            sched_repeat_fail = trigger_scheduled(client, tickets1)
                            self.assertEqual(sched_repeat_fail.status_code, 200)
                            self.assertFalse(sched_repeat_fail.json()["successful"], "重复整页必须标记失败")
                            self.assertEqual(read_cursor(), "2026-12-25 09:00:00", "重复整页不得推进水位")
                            state.repeat_page_mode = False

                            # 3c. limitPerKind 限额采集：不推进水位
                            limited_res = client.post(
                                "/api/knowledge-attachment-migrations",
                                headers=admin_hdr,
                                json={"kinds": ["MIMS"], "incremental": True, "limitPerKind": 2},
                            )
                            self.assertEqual(limited_res.status_code, 200, limited_res.text)
                            self.assertEqual(limited_res.json()["counts"]["MIMS"], 2)
                            self.assertEqual(read_cursor(), "2026-12-25 09:00:00", "limitPerKind 限额扫描不得推进水位")

                            # 3d. 故障解除后完整多页扫描（覆盖第 1 页已入库件幂等 + 第 2 页同时间多条补齐 + 第 3 页空页）
                            state.list_requests.clear()
                            sched_pages_ok = trigger_scheduled(client, tickets1)
                            self.assertEqual(sched_pages_ok.status_code, 200, sched_pages_ok.text)
                            self.assertTrue(sched_pages_ok.json()["successful"], sched_pages_ok.json())
                            self.assertGreaterEqual(len(state.list_requests), 3, "25 条数据应至少翻 2 页加 1 个空页")
                            self.assertEqual(count_documents(), 30)
                            self.assertEqual(read_cursor(), "2026-12-26 10:05:25")

                            # 3e. 全 DWG 批次：跳过不下载，但完整扫到空页后水位仍应推进到 DWG 最大时间
                            state.add_record("m-dwg-01", "汽轮机图纸.DWG", "2026-12-27 14:00:00", "dwg-binary", file_type="image/vnd.dwg")
                            state.download_requests.clear()
                            sched_dwg = trigger_scheduled(client, tickets1)
                            self.assertEqual(sched_dwg.status_code, 200, sched_dwg.text)
                            self.assertTrue(sched_dwg.json()["successful"], sched_dwg.json())
                            self.assertFalse(any(att_id == "m-dwg-01" for att_id, _ in state.download_requests), "DWG 不应触发下载")
                            self.assertEqual(read_cursor(), "2026-12-27 14:00:00", "全 DWG 完整扫描应推进最大创建时间水位")

                            # =====================================================================
                            # 场景 4：单件下载失败不丢水位 -> 模拟进程重启续跑恢复 -> 重复采集幂等 + SQL 次数检查
                            # =====================================================================
                            state.add_record("m-retry-ok", "重试批次成功件.txt", "2026-12-28 08:00:00", "成功件内容")
                            state.add_record("m-retry-bad", "重试批次故障件.txt", "2026-12-28 09:00:00", "故障件内容")
                            state.fail_download_ids.add("m-retry-bad")

                            sched_item_fail = trigger_scheduled(client, tickets1)
                            self.assertEqual(sched_item_fail.status_code, 200, sched_item_fail.text)
                            self.assertFalse(sched_item_fail.json()["successful"], "单件下载失败必须视为本轮失败")
                            self.assertIn("m-retry-ok", collected_external_ids())
                            self.assertNotIn("m-retry-bad", collected_external_ids())
                            self.assertEqual(read_cursor(), "2026-12-27 14:00:00", "存在单件失败时绝不可推进水位")

                        # 销毁 app1 并在同一临时 PostgreSQL 上重新创建 app2（模拟服务重启续跑）
                        state.fail_download_ids.clear()
                        app2, tickets2 = open_client()
                        sql_counts: Counter[str] = Counter()
                        counting = False

                        def _count_sql(_conn, _cursor, statement, _params, _context, _executemany):
                            if counting:
                                sql_counts[_normalize_sql(statement)] += 1

                        event.listen(Engine, "before_cursor_execute", _count_sql)
                        try:
                            with TestClient(app2) as client2:
                                state.list_requests.clear()
                                counting = True
                                sched_resume = trigger_scheduled(client2, tickets2)
                                counting = False
                                self.assertEqual(sched_resume.status_code, 200, sched_resume.text)
                                self.assertTrue(sched_resume.json()["successful"], sched_resume.json())
                                self.assertEqual(state.list_requests[0]["date"], "2026-12-27 13:58:00")
                                self.assertIn("processed=1", sched_resume.json()["summary"])
                                self.assertIn("unchanged=1", sched_resume.json()["summary"])
                                self.assertIn("m-retry-bad", collected_external_ids())
                                self.assertEqual(count_documents(), 32)
                                self.assertEqual(read_cursor(), "2026-12-28 09:00:00")

                                cursor_reads = sum(
                                    cnt
                                    for sql, cnt in sql_counts.items()
                                    if "SELECT cursor_time FROM newplatform.kb_attachment_target" in sql
                                )
                                cursor_writes = sum(
                                    cnt
                                    for sql, cnt in sql_counts.items()
                                    if "INSERT INTO newplatform.kb_attachment_target" in sql
                                    and "cursor_time" in sql
                                )
                                self.assertEqual(cursor_reads, 1, f"单次增量同步应只读 1 次游标，实际 {cursor_reads}")
                                self.assertEqual(cursor_writes, 1, f"单次增量同步应只写 1 次游标，实际 {cursor_writes}")

                                # 再次重复触发定时同步：全部幂等 unchanged，文档数量不增
                                sched_idem = trigger_scheduled(client2, tickets2)
                                self.assertEqual(sched_idem.status_code, 200, sched_idem.text)
                                self.assertTrue(sched_idem.json()["successful"], sched_idem.json())
                                self.assertIn("processed=0", sched_idem.json()["summary"])
                                self.assertEqual(count_documents(), 32)
                                self.assertEqual(read_cursor(), "2026-12-28 09:00:00")
                        finally:
                            event.remove(Engine, "before_cursor_execute", _count_sql)
                finally:
                    engine.dispose()
                    subprocess.run(
                        [str(PG_BIN / "pg_ctl"), "-D", str(data), "-m", "fast", "stop"],
                        stdout=subprocess.DEVNULL,
                        stderr=subprocess.DEVNULL,
                        check=False,
                    )
        finally:
            srv.shutdown()
            srv.server_close()


if __name__ == "__main__":
    unittest.main()
