"""模块一.1 回归测试：标准启动通过部署配置自动装配知识库索引 Worker、LangChain 嵌入与多向量检索。

验证要点：
1. 不向 main.create_app() 手工注入 index_worker 或 search_index，仅通过部署配置文件连接本地模拟 Embedding / Qdrant / Docling。
2. 覆盖普通知识库（DEFAULT 部署向量连接）和自定义向量连接（CUSTOM 专用加密向量密钥）。
3. 覆盖文件上传（含复杂文档经 Docling 解析）、后台自动索引、任务与统计状态查询、向量检索。
4. 覆盖换版与旧索引可见性：v2 新版索引失败期间 v1 旧索引仍可正常检索；故障恢复后重试切换到 v2 并自动清理 v1 旧集合。
5. 覆盖越权访问拒绝（403）与撤权后立即禁止检索/查看（403）。
"""

from __future__ import annotations

import base64
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import os
from pathlib import Path
import secrets
import subprocess
import sys
from tempfile import TemporaryDirectory
import threading
from time import monotonic, sleep
import unittest
from unittest.mock import patch

from fastapi.testclient import TestClient
from sqlalchemy import create_engine, text
from sqlalchemy.engine import URL

ROOT = Path(__file__).resolve().parents[2]
if str(ROOT / "scripts/verification") not in sys.path:
    sys.path.insert(0, str(ROOT / "scripts/verification"))

import main  # noqa: E402
from service.http_requests import CredentialCipher  # noqa: E402


PG_BIN = Path(os.getenv("NEWPLATFORM_TEST_PG_BIN", "D:/PostgreSQL/bin"))


class MockKnowledgeBackend:
    """本地回环模拟服务：同时扮演 OpenAI Embeddings、默认 Qdrant、自定义 Qdrant 与 Docling 服务。"""

    def __init__(self, *, expected_embed_key: str, default_qdrant_key: str, custom_qdrant_key: str) -> None:
        self.expected_embed_key = expected_embed_key
        self.default_qdrant_key = default_qdrant_key
        self.custom_qdrant_key = custom_qdrant_key
        self.fail_embeddings = False
        self.fail_attachment = True
        self.global_withdrawn = False
        self.directory_present = True
        self.default_collections: dict[str, dict] = {}
        self.custom_collections: dict[str, dict] = {}
        self.deleted_collections: list[tuple[str, str]] = []
        self.docling_tasks: dict[str, str] = {}

    @staticmethod
    def vectorize(text_val: str) -> list[float]:
        t = text_val.lower()
        return [
            1.0 if ("光伏" in text_val or "solar" in t) else 0.05,
            1.0 if ("风电" in text_val or "wind" in t) else 0.05,
            1.0 if ("储能" in text_val or "battery" in t) else 0.05,
            1.0 if ("氢能" in text_val or "hydrogen" in t) else 0.05,
        ]


def start_mock_knowledge_servers(state: MockKnowledgeBackend):
    def make_qdrant_handler(store: dict[str, dict], expected_key: str, label: str):
        class QdrantHandler(BaseHTTPRequestHandler):
            protocol_version = "HTTP/1.1"

            def log_message(self, *_args):
                return

            def _check_auth(self) -> bool:
                if expected_key and self.headers.get("api-key") != expected_key:
                    self._json(401, {"status": {"error": "unauthorized"}})
                    return False
                return True

            def _json(self, code: int, payload: dict):
                raw = json.dumps(payload, ensure_ascii=False).encode("utf-8")
                self.send_response(code)
                self.send_header("Content-Type", "application/json; charset=utf-8")
                self.send_header("Content-Length", str(len(raw)))
                self.end_headers()
                self.wfile.write(raw)

            def do_GET(self):
                if not self._check_auth():
                    return
                if self.path.startswith("/collections/"):
                    col = self.path.split("/collections/", 1)[1].split("?", 1)[0].split("/", 1)[0]
                    if col not in store:
                        self._json(404, {"status": {"error": "not found"}})
                        return
                    dim = store[col]["dim"]
                    self._json(200, {
                        "status": "ok",
                        "result": {"config": {"params": {"vectors": {"size": dim, "distance": "Cosine"}}}},
                    })
                    return
                self._json(404, {"status": {"error": "not found"}})

            def do_PUT(self):
                if not self._check_auth():
                    return
                length = int(self.headers.get("Content-Length", "0") or "0")
                body = json.loads(self.rfile.read(length).decode("utf-8")) if length > 0 else {}
                if "/points" in self.path:
                    col = self.path.split("/collections/", 1)[1].split("/points", 1)[0]
                    pts = store.setdefault(col, {"dim": 4, "points": {}})["points"]
                    for p in body.get("points") or []:
                        pts[str(p["id"])] = p
                    self._json(200, {"status": "ok", "result": {"status": "completed"}})
                    return
                if self.path.startswith("/collections/"):
                    col = self.path.split("/collections/", 1)[1].split("?", 1)[0]
                    size = int(((body.get("vectors") or {}).get("size")) or 4)
                    store[col] = {"dim": size, "points": {}}
                    self._json(200, {"status": "ok", "result": True})
                    return
                self._json(404, {"status": {"error": "not found"}})

            def do_POST(self):
                if not self._check_auth():
                    return
                length = int(self.headers.get("Content-Length", "0") or "0")
                body = json.loads(self.rfile.read(length).decode("utf-8")) if length > 0 else {}
                if "/points/search" in self.path:
                    col = self.path.split("/collections/", 1)[1].split("/points/search", 1)[0]
                    col_data = store.get(col) or {"points": {}}
                    qvec = body.get("vector") or [0, 0, 0, 0]
                    limit = int(body.get("limit") or 8)
                    must = ((body.get("filter") or {}).get("must")) or []
                    expected_doc = next((m["match"]["value"] for m in must if m.get("key") == "documentId"), None)
                    expected_ver = next((m["match"]["value"] for m in must if m.get("key") == "sourceVersion"), None)
                    scored = []
                    for pid, pt in col_data["points"].items():
                        pl = pt.get("payload") or {}
                        if expected_doc is not None and pl.get("documentId") != expected_doc:
                            continue
                        if expected_ver is not None and int(pl.get("sourceVersion", -1)) != int(expected_ver):
                            continue
                        pvec = pt.get("vector") or []
                        dot = sum(float(a) * float(b) for a, b in zip(qvec, pvec))
                        na = sum(float(a) ** 2 for a in qvec) ** 0.5
                        nb = sum(float(b) ** 2 for b in pvec) ** 0.5
                        score = dot / (na * nb) if na and nb else 0.0
                        scored.append({"id": pid, "score": score})
                    scored.sort(key=lambda x: -x["score"])
                    self._json(200, {"status": "ok", "result": scored[:limit]})
                    return
                if "/points/count" in self.path:
                    col = self.path.split("/collections/", 1)[1].split("/points/count", 1)[0]
                    col_data = store.get(col) or {"points": {}}
                    self._json(200, {"status": "ok", "result": {"count": len(col_data["points"])}})
                    return
                self._json(404, {"status": {"error": "not found"}})

            def do_DELETE(self):
                if not self._check_auth():
                    return
                if self.path.startswith("/collections/"):
                    col = self.path.split("/collections/", 1)[1].split("?", 1)[0]
                    existed = store.pop(col, None) is not None
                    state.deleted_collections.append((label, col))
                    self._json(200, {"status": "ok", "result": existed})
                    return
                self._json(404, {"status": {"error": "not found"}})

        return QdrantHandler

    class AiAndDoclingHandler(BaseHTTPRequestHandler):
        protocol_version = "HTTP/1.1"

        def log_message(self, *_args):
            return

        def _json(self, code: int, payload):
            raw = json.dumps(payload, ensure_ascii=False).encode("utf-8")
            self.send_response(code)
            self.send_header("Content-Type", "application/json; charset=utf-8")
            self.send_header("Content-Length", str(len(raw)))
            self.end_headers()
            self.wfile.write(raw)

        def do_GET(self):
            from urllib.parse import parse_qs, urlsplit

            route = urlsplit(self.path)
            if route.path == "/gims/rest/getLoadDocData":
                if self.headers.get("ak") != "fixture-ak" or not self.headers.get("signature"):
                    self._json(403, {})
                    return
                category = parse_qs(route.query).get("type")
                self._json(200, [{"id": 10, "fileUrl": "/upload/global.txt", "fileName": "global.txt",
                                 "isDeleted": int(state.global_withdrawn), "version": "1"}]
                           if category == ["POLICY_DOCUMENT"] else [])
                return
            if route.path in ("/gims/upload/global.txt", "/mims/rest/open/attachments/download/mims-01"):
                if state.fail_attachment:
                    self._json(502, {})
                    return
                if self.headers.get("If-None-Match") == '"fixture-v1"':
                    self.send_response(304)
                    self.send_header("Content-Length", "0")
                    self.end_headers()
                    return
                raw = ("风电采集附件正文" if route.path.startswith("/gims/") else "金属监督普通文本附件").encode()
                self.send_response(200)
                self.send_header("Content-Type", "text/plain")
                self.send_header("Content-Length", str(len(raw)))
                self.send_header("ETag", '"fixture-v1"')
                self.end_headers()
                self.wfile.write(raw)
                return
            if self.path.startswith("/docling/v1/status/poll/"):
                tid = self.path.rsplit("/", 1)[-1].split("?", 1)[0]
                if tid not in state.docling_tasks:
                    self._json(404, {"detail": "not found"})
                    return
                self._json(200, {"task_id": tid, "task_status": "success"})
                return
            if self.path.startswith("/docling/v1/result/"):
                tid = self.path.rsplit("/", 1)[-1].split("?", 1)[0]
                md = state.docling_tasks.get(tid, "")
                self._json(200, {"status": "success", "document": {"md_content": md}})
                return
            self._json(404, {"error": "not_found"})

        def do_POST(self):
            if self.path in ("/mims/rest/open/attachments/list", "/userhub/rest/selectPageQuery",
                             "/userhub/rest/queryDepartment"):
                data = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
                if self.path.startswith("/mims/"):
                    rows = [{"id": "mims-01", "fileName": "metal.txt", "createdTime": "2026-12-01 10:00:00"}]
                    self._json(200, {"code": "200", "data": rows if data["page"] == 1 else []})
                elif self.headers.get("Authorization") != "Bearer directory-fixture":
                    self._json(401, {})
                elif self.path.endswith("queryDepartment"):
                    self._json(200, [{"id": "fixture-dept", "name": "模拟部门", "parentId": ""}])
                else:
                    row = {"userId": "fixture-user", "userName": "fixtureuser",
                           "displayName": "模拟员工", "departmentIds": "fixture-dept"}
                    matches = all(row.get(k) == v for k, v in data.items() if k in ("userId", "userName"))
                    rows = [row] if state.directory_present and matches else []
                    self._json(200, {"success": True, "code": 200, "total": len(rows), "data": rows})
                return
            if self.path == "/v1/embeddings":
                length = int(self.headers.get("Content-Length", "0") or "0")
                body = json.loads(self.rfile.read(length).decode("utf-8")) if length > 0 else {}
                if self.headers.get("Authorization") != f"Bearer {state.expected_embed_key}":
                    self._json(401, {"error": {"message": "bad api key"}})
                    return
                if state.fail_embeddings:
                    self._json(502, {"error": {"message": "simulated upstream embedding outage"}})
                    return
                inputs = body.get("input") or []
                if isinstance(inputs, str):
                    inputs = [inputs]
                data = [
                    {"object": "embedding", "index": idx, "embedding": state.vectorize(str(item))}
                    for idx, item in enumerate(inputs)
                ]
                self._json(200, {"object": "list", "model": body.get("model"), "data": data})
                return
            if self.path == "/docling/v1/convert/file/async":
                length = int(self.headers.get("Content-Length", "0") or "0")
                _ = self.rfile.read(length) if length > 0 else b""
                tid = "docling-" + secrets.token_hex(4)
                state.docling_tasks[tid] = "# 氢能综合利用报告\n\n深圳能源氢能示范基地运行规程正文。"
                self._json(200, {"task_id": tid, "task_status": "pending"})
                return
            self._json(404, {"error": "not_found"})

    ai_srv = ThreadingHTTPServer(("127.0.0.1", 0), AiAndDoclingHandler)
    qd_default_srv = ThreadingHTTPServer(
        ("127.0.0.1", 0),
        make_qdrant_handler(state.default_collections, state.default_qdrant_key, "default"),
    )
    qd_custom_srv = ThreadingHTTPServer(
        ("127.0.0.1", 0),
        make_qdrant_handler(state.custom_collections, state.custom_qdrant_key, "custom"),
    )
    for s in (ai_srv, qd_default_srv, qd_custom_srv):
        threading.Thread(target=s.serve_forever, daemon=True).start()
    return ai_srv, qd_default_srv, qd_custom_srv


@unittest.skipUnless((PG_BIN / "initdb.exe").exists() or (PG_BIN / "initdb").exists(), "需要本地 PostgreSQL 二进制")
class ProductionKnowledgeAssemblyTest(unittest.TestCase):
    def test_standard_create_app_wires_knowledge_worker_and_search_from_deployment_config(self):
        from verify_navigation_sql import pg
        from verify_workflow_http import free_port

        embed_secret = "sk-embed-" + secrets.token_hex(6)
        default_qdrant_secret = "qd-default-" + secrets.token_hex(6)
        custom_qdrant_secret = "qd-custom-" + secrets.token_hex(6)
        enc_key = base64.b64encode(secrets.token_bytes(32)).decode("ascii")

        state = MockKnowledgeBackend(
            expected_embed_key=embed_secret,
            default_qdrant_key=default_qdrant_secret,
            custom_qdrant_key=custom_qdrant_secret,
        )
        ai_srv, qd_def_srv, qd_cus_srv = start_mock_knowledge_servers(state)
        ai_port = ai_srv.server_address[1]
        qd_def_port = qd_def_srv.server_address[1]
        qd_cus_port = qd_cus_srv.server_address[1]

        try:
            with TemporaryDirectory(prefix="np-prod-kb-") as tmp:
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

                    emp_auth_token = secrets.token_urlsafe(24)
                    emp_out_token = secrets.token_urlsafe(24)
                    from hashlib import sha256 as _sha256

                    cipher = CredentialCipher(enc_key)
                    with engine.begin() as db:
                        for cname, secret_val in (
                            ("embed.apiKey", embed_secret),
                            ("qdrant.default.apiKey", default_qdrant_secret),
                            ("userhub.fixture", "directory-fixture"),
                        ):
                            conn_val = cipher.encrypt(cname, secret_val)
                            db.exec_driver_sql(
                                "INSERT INTO newplatform.platform_credential (name, encrypted_value, created_at, updated_at) "
                                "VALUES (%s, %s, now(), now())",
                                (cname, conn_val),
                            )
                        # 预置测试部门及两名普通员工用于验证授权、越权与撤权
                        db.exec_driver_sql(
                            "INSERT INTO newplatform.iam_org (id, name, org_type, directory_source, enabled, directory_present, synced_at, created_at, updated_at) "
                            "VALUES ('org-kb-auth', '新能源知识授权部', 'DEPARTMENT', 'USERHUB', TRUE, TRUE, now(), now(), now())"
                        )
                        for uid, uname in (("emp-authorized", "授权员工"), ("emp-outsider", "外部员工")):
                            db.exec_driver_sql(
                                "INSERT INTO newplatform.iam_principal (id, principal_type, created_at, updated_at) "
                                "VALUES (%s, 'USER', now(), now())",
                                (uid,),
                            )
                            db.exec_driver_sql(
                                "INSERT INTO newplatform.iam_user (id, user_name, display_name, enabled, profile_synced_at, membership_synced_at, created_at, updated_at) "
                                "VALUES (%s, %s, %s, TRUE, now(), now(), now(), now())",
                                (uid, uid, uname),
                            )
                        db.exec_driver_sql(
                            "INSERT INTO newplatform.iam_user_org (user_id, org_id, ordinal, created_at, updated_at) "
                            "VALUES ('emp-authorized', 'org-kb-auth', 0, now(), now())"
                        )
                        for uid, raw_tok in (("emp-authorized", emp_auth_token), ("emp-outsider", emp_out_token)):
                            db.exec_driver_sql(
                                "INSERT INTO newplatform.iam_login_session (id, user_id, session_kind, expires_at, created_at, updated_at) "
                                "VALUES (%s, %s, 'BROWSER', now() + interval '1 hour', now(), now())",
                                (_sha256(raw_tok.encode("utf-8")).hexdigest(), uid),
                            )

                    # 编写无明文秘密的部署配置文件（凭证仅使用 DB: 引用，密钥由环境变量注入）
                    cfg_path = root / "deployment.yml"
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
                                    "identity-mode": "simulated",
                                    "maintenance-login": {
                                        "password-sha256": _sha256(("1" * 64).encode()).hexdigest(),
                                    },
                                    "userhub": {
                                        "base-url": f"http://127.0.0.1:{ai_port}",
                                        "authentication": "bearer",
                                        "credential-ref": "DB:userhub.fixture",
                                    },
                                    "mims": {"base-url": f"http://127.0.0.1:{ai_port}"},
                                    "http-requests": {
                                        "allowed-origins": f"http://127.0.0.1:{ai_port}",
                                    },
                                    "knowledge": {
                                        "attachment-automation": {"enabled": True},
                                        "docling": {
                                            "base-url": f"http://127.0.0.1:{ai_port}/docling",
                                            "poll-interval-millis": 50,
                                            "request-timeout-seconds": 10,
                                            "document-timeout": 30,
                                        },
                                        "vector": {
                                            "type": "QDRANT",
                                            "url": f"http://127.0.0.1:{qd_def_port}",
                                            "credential-ref": "DB:qdrant.default.apiKey",
                                        },
                                    },
                                },
                                "agent": {"external-api": {"base-url": f"http://127.0.0.1:{ai_port}",
                                                           "ak": "fixture-ak", "sk": "fixture-sk"}},
                            },
                            ensure_ascii=False,
                        ),
                        encoding="utf-8",
                    )

                    env_overrides = {
                        "NEWPLATFORM_CONFIG_FILE": str(cfg_path),
                        "NEWPLATFORM_CREDENTIAL_ENCRYPTION_KEY": enc_key,
                        "NEWPLATFORM_MODEL_ALLOWED_ORIGINS": f"http://127.0.0.1:{ai_port}",
                    }
                    with patch.dict(os.environ, env_overrides, clear=False):
                        # 关键断言：零参数调用 create_app()，绝不手工注入 index_worker 或 search_index
                        app = main.create_app()
                        with TestClient(app) as client:
                            # 管理员登录
                            r = client.post("/api/auth/login", json={"userName": "star", "password": "star" + "agent"})
                            self.assertEqual(r.status_code, 200, r.text)
                            self.assertEqual(client.post("/api/auth/maintenance-login",
                                                         json={"password": "1" * 64}).status_code, 404)
                            ids = client.app.openapi()["paths"]["/auth/ticket/{entry}"] if hasattr(client, "app") else (
                                client.get("/openapi.json").json()["paths"]["/auth/ticket/{entry}"])
                            self.assertNotEqual(ids["get"]["operationId"], ids["post"]["operationId"])
                            admin_cookie = client.cookies.get("NP_SESSION")
                            directory_login = {"userName": "fixtureuser", "password": "fixtureuser" + "agent"}
                            r = client.post("/api/auth/login", json=directory_login)
                            self.assertEqual(r.status_code, 200, r.text)
                            self.assertEqual(r.json()["userId"], "fixture-user")
                            state.directory_present = False
                            missing = client.post("/api/auth/login", json={
                                "userId": "fixture-user", "password": directory_login["password"],
                            })
                            self.assertEqual(missing.status_code, 404, missing.text)
                            self.assertEqual(client.get("/api/auth/me").status_code, 403)
                            client.cookies.clear()
                            client.cookies.set("NP_SESSION", admin_cookie)

                            # 1. 创建并发布 Embedding 模型
                            emb_res = client.post(
                                "/api/resources",
                                json={
                                    "type": "MODEL",
                                    "name": "部署装配嵌入模型",
                                    "ownerOrgId": "",
                                    "config": {
                                        "baseUrl": f"http://127.0.0.1:{ai_port}/v1",
                                        "model": "bge-m3-mock",
                                        "credentialRef": "DB:embed.apiKey",
                                        "capabilities": ["EMBEDDING"],
                                        "dimension": 4,
                                    },
                                },
                            )
                            self.assertEqual(emb_res.status_code, 200, emb_res.text)
                            emb_id = emb_res.json()["id"]
                            self.assertEqual(client.post(f"/api/resources/{emb_id}/publish").status_code, 200)

                            # 2. 创建并发布普通知识库（DEFAULT 向量连接）
                            kb_res = client.post(
                                "/api/resources",
                                json={
                                    "type": "KNOWLEDGE",
                                    "name": "普通默认连接知识库",
                                    "ownerOrgId": "",
                                    "config": {
                                        "embeddingModelId": emb_id,
                                        "chunkStrategy": "PARENT_CHILD",
                                        "chunkSize": 120,
                                        "chunkOverlap": 20,
                                        "parentChunkSize": 400,
                                    },
                                },
                            )
                            self.assertEqual(kb_res.status_code, 200, kb_res.text)
                            kb_id = kb_res.json()["id"]
                            self.assertEqual(client.post(f"/api/resources/{kb_id}/publish").status_code, 200)

                            # 3. 上传 v1 文档 + PDF 文档（走 Docling）并入库，等待后台索引自动完成
                            f_v1 = client.post(
                                "/api/files",
                                files={"file": ("solar-v1.txt", "深圳光伏发电场一期并网技术参数。".encode("utf-8"), "text/plain")},
                            )
                            self.assertEqual(f_v1.status_code, 200, f_v1.text)
                            doc1 = client.post(
                                f"/api/knowledge-spaces/{kb_id}/documents",
                                json={"fileId": f_v1.json()["id"]},
                            )
                            self.assertEqual(doc1.status_code, 200, doc1.text)
                            doc1_id = doc1.json()["id"]

                            f_pdf = client.post(
                                "/api/files",
                                files={"file": ("hydrogen.pdf", b"%PDF-1.4\n%synthetic pdf content\n%%EOF", "application/pdf")},
                            )
                            self.assertEqual(f_pdf.status_code, 200, f_pdf.text)
                            doc_pdf = client.post(
                                f"/api/knowledge-spaces/{kb_id}/documents",
                                json={"fileId": f_pdf.json()["id"]},
                            )
                            self.assertEqual(doc_pdf.status_code, 200, doc_pdf.text)

                            def wait_job(job_id: str, expected: str) -> dict:
                                deadline = monotonic() + 10.0
                                last = None
                                while monotonic() < deadline:
                                    jr = client.get("/api/jobs", params={"resourceId": kb_id, "page": 1, "q": job_id})
                                    self.assertEqual(jr.status_code, 200, jr.text)
                                    items = jr.json()["items"]
                                    matched = next((it for it in items if it["id"] == job_id), None)
                                    if matched:
                                        last = matched
                                        if last["status"] == expected:
                                            return last
                                    sleep(0.1)
                                self.fail(f"等待任务 {job_id} 进入 {expected} 超时，最后状态: {last}")

                            wait_job(doc1.json()["jobId"], "SUCCEEDED")
                            wait_job(doc_pdf.json()["jobId"], "SUCCEEDED")
                            self.assertGreaterEqual(len(state.default_collections), 2)

                            # 状态与统计查询
                            stats = client.get(f"/api/knowledge-spaces/{kb_id}/statistics")
                            self.assertEqual(stats.status_code, 200, stats.text)
                            self.assertEqual(stats.json()["indexedDocumentCount"], 2)
                            self.assertFalse(stats.json()["rebuildRequired"])

                            # 向量检索（命中 v1 光伏与 PDF 氢能）
                            s1 = client.post(f"/api/knowledge-spaces/{kb_id}/search", json={"query": "光伏并网参数", "topK": 3})
                            self.assertEqual(s1.status_code, 200, s1.text)
                            self.assertEqual(s1.json()["mode"], "VECTOR")
                            self.assertTrue(any("光伏" in item["text"] for item in s1.json()["items"]), s1.json())

                            spdf = client.post(f"/api/knowledge-spaces/{kb_id}/search", json={"query": "氢能示范基地", "topK": 3})
                            self.assertEqual(spdf.status_code, 200, spdf.text)
                            self.assertTrue(any("氢能" in item["text"] for item in spdf.json()["items"]), spdf.json())

                            # 4. 换版与故障恢复 + 旧索引可见性：让上游 Embedding 故障，上传 v2（风电），验证失败期间 v1（光伏）仍可检索！
                            state.fail_embeddings = True
                            f_v2 = client.post(
                                "/api/files",
                                files={"file": ("wind-v2.txt", "海上风电机组二期运维手册。".encode("utf-8"), "text/plain")},
                            ).json()
                            ver2 = client.post(
                                f"/api/knowledge-spaces/{kb_id}/documents/{doc1_id}/versions",
                                json={"fileId": f_v2["id"]},
                            )
                            self.assertEqual(ver2.status_code, 200, ver2.text)
                            failed_job = wait_job(ver2.json()["jobId"], "FAILED")
                            self.assertEqual(failed_job["errorCode"], "EMBEDDING_UPSTREAM_FAILED")

                            # 恢复上游 Embedding，但在重试前验证：v1 旧索引依然可见并可被向量检索！
                            state.fail_embeddings = False
                            still_v1 = client.post(
                                f"/api/knowledge-spaces/{kb_id}/search",
                                json={"query": "光伏并网参数", "topK": 3},
                            )
                            self.assertEqual(still_v1.status_code, 200, still_v1.text)
                            self.assertTrue(
                                any(item["documentId"] == doc1_id and item["sourceVersion"] == 1 for item in still_v1.json()["items"]),
                                still_v1.json(),
                            )

                            # 显式重试后切换到 v2，并自动清理 v1 的远端向量集合
                            retried = client.post(f"/api/knowledge-spaces/{kb_id}/documents/{doc1_id}/retry")
                            self.assertEqual(retried.status_code, 200, retried.text)
                            wait_job(retried.json()["id"], "SUCCEEDED")

                            # 等待后台 DELETE_INDEX 清理任务完成
                            deadline = monotonic() + 5.0
                            while monotonic() < deadline and not any(lbl == "default" for lbl, _ in state.deleted_collections):
                                sleep(0.1)
                            self.assertTrue(any(lbl == "default" for lbl, _ in state.deleted_collections))

                            now_v2 = client.post(
                                f"/api/knowledge-spaces/{kb_id}/search",
                                json={"query": "海上风电运维", "topK": 3},
                            ).json()
                            self.assertTrue(
                                any(item["documentId"] == doc1_id and item["sourceVersion"] == 2 for item in now_v2["items"]),
                                now_v2,
                            )

                            # 5. 自定义向量连接知识库（CUSTOM + 专用加密凭证）
                            custom_url = f"http://127.0.0.1:{qd_cus_port}"
                            cred_resp = client.post(
                                "/api/knowledge-vector-credentials",
                                json={
                                    "vectorType": "QDRANT",
                                    "vectorUrl": custom_url,
                                    "value": custom_qdrant_secret,
                                },
                            )
                            self.assertEqual(cred_resp.status_code, 200, cred_resp.text)
                            vec_ref = cred_resp.json()["credentialRef"]

                            kb_custom = client.post(
                                "/api/resources",
                                json={
                                    "type": "KNOWLEDGE",
                                    "name": "自定义向量连接知识库",
                                    "ownerOrgId": "",
                                    "config": {
                                        "embeddingModelId": emb_id,
                                        "chunkStrategy": "GENERAL",
                                        "chunkSize": 200,
                                        "chunkOverlap": 20,
                                        "vectorMode": "CUSTOM",
                                        "vectorType": "QDRANT",
                                        "vectorUrl": custom_url,
                                        "vectorCredentialRef": vec_ref,
                                    },
                                },
                            )
                            self.assertEqual(kb_custom.status_code, 200, kb_custom.text)
                            kb_cus_id = kb_custom.json()["id"]
                            self.assertEqual(client.post(f"/api/resources/{kb_cus_id}/publish").status_code, 200)

                            f_bat = client.post(
                                "/api/files",
                                files={"file": ("battery.txt", "电化学储能电站磷酸铁锂电池簇技术规范。".encode("utf-8"), "text/plain")},
                            ).json()
                            doc_cus = client.post(
                                f"/api/knowledge-spaces/{kb_cus_id}/documents",
                                json={"fileId": f_bat["id"]},
                            ).json()
                            # 轮询自定义知识库任务成功
                            deadline = monotonic() + 10.0
                            while monotonic() < deadline:
                                cjobs = client.get("/api/jobs", params={"resourceId": kb_cus_id, "page": 1}).json()["items"]
                                if cjobs and cjobs[0]["status"] == "SUCCEEDED":
                                    break
                                sleep(0.1)
                            self.assertEqual(len(state.custom_collections), 1)
                            scus = client.post(
                                f"/api/knowledge-spaces/{kb_cus_id}/search",
                                json={"query": "储能磷酸铁锂", "topK": 3},
                            )
                            self.assertEqual(scus.status_code, 200, scus.text)
                            self.assertTrue(any("储能" in item["text"] for item in scus.json()["items"]))

                            # 6. 权限校验：越权拒绝（403）与撤权立即生效（403）
                            bundle = client.post(
                                "/api/resource-bundles",
                                json={"name": "知识库测试授权包", "description": "仅授予USE", "resourceIds": [kb_id]},
                            )
                            self.assertEqual(bundle.status_code, 200, bundle.text)
                            bundle_id = bundle.json()["id"]
                            grant_resp = client.post(
                                "/api/resource-bundle-grants",
                                json={
                                    "bundleId": bundle_id,
                                    "subjectType": "ORG",
                                    "subjectId": "org-kb-auth",
                                    "orgScope": "SELF",
                                    "actions": ["USE"],
                                },
                            )
                            self.assertEqual(grant_resp.status_code, 200, grant_resp.text)
                            grants_list = grant_resp.json()
                            grant_id = grants_list[0]["id"] if isinstance(grants_list, list) else grants_list["id"]

                            # 外部未授权员工 -> 检索 403
                            outsider_headers = {"Authorization": f"Bearer {emp_out_token}"}
                            denied = client.post(
                                f"/api/knowledge-spaces/{kb_id}/search",
                                headers=outsider_headers,
                                json={"query": "风电", "topK": 3},
                            )
                            self.assertEqual(denied.status_code, 403)
                            self.assertEqual(denied.json()["code"], "PERMISSION_DENIED")

                            # 获授 USE 的员工 -> 检索 200，但查看原文文档列表 403（无 VIEW）
                            emp_headers = {"Authorization": f"Bearer {emp_auth_token}"}
                            allowed = client.post(
                                f"/api/knowledge-spaces/{kb_id}/search",
                                headers=emp_headers,
                                json={"query": "海上风电", "topK": 3},
                            )
                            self.assertEqual(allowed.status_code, 200, allowed.text)
                            self.assertGreaterEqual(len(allowed.json()["items"]), 1)

                            view_denied = client.get(f"/api/knowledge-spaces/{kb_id}/documents", headers=emp_headers)
                            self.assertEqual(view_denied.status_code, 403)

                            # 管理员撤销该员工授权 -> 同一会话再次检索立即返回 403！
                            rev = client.delete(f"/api/resource-bundle-grants/{grant_id}")
                            self.assertEqual(rev.status_code, 200, rev.text)

                            after_revoke = client.post(
                                f"/api/knowledge-spaces/{kb_id}/search",
                                headers=emp_headers,
                                json={"query": "海上风电", "topK": 3},
                            )
                            self.assertEqual(after_revoke.status_code, 403)
                            self.assertEqual(after_revoke.json()["code"], "PERMISSION_DENIED")

                            # 配置创建真实采集器，测试接口不向 create_app 传入采集函数。
                            with engine.begin() as db:
                                db.execute(text("""INSERT INTO newplatform.kb_attachment_target
                                    (source_kind,target_key,knowledge_resource_id) VALUES ('GLOBAL','',:resource),
                                    ('MIMS','',:resource)"""), {"resource": kb_id})
                            route = "/api/knowledge-attachment-migrations"
                            denied_migration = client.post(route, headers=emp_headers, json={"kinds": ["GLOBAL"]})
                            self.assertEqual(denied_migration.status_code, 403)
                            first = client.post(route, json={"kinds": ["GLOBAL"]})
                            self.assertEqual(first.json()["failures"][0]["reason"], "ATTACHMENT_DOWNLOAD_FAILED")
                            state.fail_attachment = False
                            imported = client.post(route, json={"kinds": ["GLOBAL", "MIMS"]})
                            self.assertEqual(imported.status_code, 200, imported.text)
                            self.assertEqual(imported.json()["failures"], [], imported.text)
                            self.assertEqual({a["kind"] for a in imported.json()["items"]}, {"GLOBAL", "MIMS"})
                            for item in imported.json()["items"]:
                                wait_job(item["jobId"], "SUCCEEDED")
                                readback = client.get(f"/api/files/{item['fileId']}/download")
                                self.assertEqual(readback.status_code, 200, readback.text)
                                self.assertIn("附件", readback.content.decode())
                            repeated = client.post(route, json={"kinds": ["GLOBAL", "MIMS"], "incremental": True})
                            self.assertEqual(repeated.json()["failures"], [], repeated.text)
                            self.assertEqual(len(repeated.json()["items"]), 2)
                            self.assertTrue(all(a["unchanged"] for a in repeated.json()["items"]))
                            attachment_hits = client.post(f"/api/knowledge-spaces/{kb_id}/search",
                                                          json={"query": "风电采集附件正文", "topK": 15})
                            self.assertTrue(any("风电采集附件正文" in hit["text"]
                                                for hit in attachment_hits.json()["items"]), attachment_hits.text)
                            state.global_withdrawn = True
                            withdrawn = client.post(route, json={"kinds": ["GLOBAL"]})
                            self.assertTrue(withdrawn.json()["items"][0]["withdrawn"], withdrawn.text)
                            wait_job(withdrawn.json()["items"][0]["jobId"], "SUCCEEDED")

                    with patch.dict(os.environ, {**env_overrides, "NEWPLATFORM_IDENTITY_MODE": "disabled",
                                                "NEWPLATFORM_PROFILE": "prod"}):
                        with TestClient(main.create_app(), base_url="https://localhost",
                                        client=("127.0.0.1", 50501)) as maintenance:
                            route = "/api/auth/maintenance-login"
                            self.assertEqual(maintenance.post("http://localhost" + route,
                                                              json={"password": "1" * 64}).status_code, 403)
                            self.assertEqual(maintenance.post(route, json={"password": "2" * 64}).status_code, 401)
                            signed = maintenance.post(route, json={"password": "1" * 64})
                            self.assertEqual(signed.status_code, 200, signed.text)
                            self.assertIn("secure", signed.headers["set-cookie"].lower())
                            self.assertEqual(maintenance.get("/api/auth/me").status_code, 200)
                            self.assertEqual(maintenance.post("/api/auth/logout").status_code, 200)
                            self.assertEqual(maintenance.get("/api/auth/me").status_code, 401)
                finally:
                    engine.dispose()
                    subprocess.run(
                        [str(PG_BIN / "pg_ctl"), "-D", str(data), "-m", "fast", "stop"],
                        stdout=subprocess.DEVNULL,
                        stderr=subprocess.DEVNULL,
                        check=False,
                    )
        finally:
            for s in (ai_srv, qd_def_srv, qd_cus_srv):
                s.shutdown()
                s.server_close()


if __name__ == "__main__":
    unittest.main()
