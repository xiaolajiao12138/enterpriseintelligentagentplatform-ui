"""模块三（7 & 8）综合实测脚本：存量数据兼容/备份恢复/双向切流演练 + 部署运行指标（耗时/重复SQL/并发/重启/多实例/停机退出码3）。

使用独立临时 PostgreSQL 16、合成业务数据和本地回环模拟服务，不触碰现用 Java 服务、业务库或默认流量。
输出结构化 JSON 指标供复验包留证。
"""

from __future__ import annotations

import base64
from concurrent.futures import ThreadPoolExecutor
from contextlib import contextmanager
from hashlib import sha256
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import os
from pathlib import Path
import secrets
import signal
import subprocess
import sys
from tempfile import TemporaryDirectory
import threading
from time import monotonic, perf_counter, sleep

import httpx
from sqlalchemy import create_engine, event, text
from sqlalchemy.engine import URL

ROOT = Path(__file__).resolve().parents[2]
if str(ROOT / "scripts/verification") not in sys.path:
    sys.path.insert(0, str(ROOT / "scripts/verification"))
if str(ROOT / "server-python") not in sys.path:
    sys.path.insert(0, str(ROOT / "server-python"))

from service.http_requests import CredentialCipher  # noqa: E402
from verify_navigation_sql import pg  # noqa: E402
from verify_workflow_http import free_port  # noqa: E402

PG_BIN = Path(os.getenv("NEWPLATFORM_TEST_PG_BIN", "D:/PostgreSQL/bin"))
JAVA_BIN = Path(os.getenv("NEWPLATFORM_TEST_JAVA", "C:/DevTools/jdk-21.0.13.1+2/bin/java.exe"))
JAVA_JAR = ROOT / "server/target/newplatform-server-1.0.0.jar"


def _parse_sse(body: str) -> list[dict]:
    return [
        json.loads(line.partition(":")[2])
        for line in body.splitlines()
        if line.startswith("data:") and line.partition(":")[2].strip()
    ]


class DrillUpstreamState:
    def __init__(self, llm_key: str) -> None:
        self.llm_key = llm_key
        self.qdrant: dict[str, dict] = {}


def start_drill_upstream(state: DrillUpstreamState):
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
            self.close_connection = True

        def do_GET(self):
            if self.path.startswith("/collections/"):
                col = self.path.split("/collections/", 1)[1].split("/", 1)[0]
                if col not in state.qdrant:
                    self._json(404, {"status": {"error": "not found"}})
                    return
                self._json(
                    200,
                    {"status": "ok", "result": {"config": {"params": {"vectors": {"size": 4, "distance": "Cosine"}}}}},
                )
                return
            self._json(404, {"error": "not_found"})

        def do_PUT(self):
            length = int(self.headers.get("Content-Length", "0") or "0")
            body = json.loads(self.rfile.read(length).decode("utf-8")) if length > 0 else {}
            if "/points" in self.path:
                col = self.path.split("/collections/", 1)[1].split("/points", 1)[0]
                pts = state.qdrant.setdefault(col, {"points": {}})["points"]
                for p in body.get("points") or []:
                    pts[str(p["id"])] = p
                self._json(200, {"status": "ok", "result": {"status": "completed"}})
                return
            if self.path.startswith("/collections/"):
                col = self.path.split("/collections/", 1)[1].split("?", 1)[0]
                state.qdrant[col] = {"points": {}}
                self._json(200, {"status": "ok", "result": True})
                return
            self._json(404, {"error": "not_found"})

        def do_POST(self):
            length = int(self.headers.get("Content-Length", "0") or "0")
            body = json.loads(self.rfile.read(length).decode("utf-8")) if length > 0 else {}
            if self.path == "/v1/embeddings":
                inputs = body.get("input") or []
                if isinstance(inputs, str):
                    inputs = [inputs]
                vecs = [
                    {
                        "object": "embedding",
                        "index": i,
                        "embedding": [
                            1.0 if ("存量" in str(t) or "回滚" in str(t) or "风电" in str(t)) else 0.1,
                            1.0 if ("切换" in str(t) or "并发" in str(t)) else 0.1,
                            0.2,
                            0.2,
                        ],
                    }
                    for i, t in enumerate(inputs)
                ]
                self._json(
                    200,
                    {
                        "object": "list",
                        "data": vecs,
                        "model": str(body.get("model") or "drill-emb"),
                        "usage": {"prompt_tokens": max(1, len(vecs) * 4), "total_tokens": max(1, len(vecs) * 4)},
                    },
                )
                return

            if self.path == "/v1/chat/completions":
                model_name = str(body.get("model") or "drill-llm")
                msgs = body.get("messages") or []
                last_user = next((str(m.get("content") or "") for m in reversed(msgs) if m.get("role") == "user"), "")
                chunks = [
                    {
                        "id": "drill-c1",
                        "object": "chat.completion.chunk",
                        "created": 1735000000,
                        "model": model_name,
                        "choices": [{"index": 0, "delta": {"role": "assistant", "content": f"演练回复:{last_user[:40]}"}, "finish_reason": None}],
                    },
                    {
                        "id": "drill-c1",
                        "object": "chat.completion.chunk",
                        "created": 1735000000,
                        "model": model_name,
                        "choices": [{"index": 0, "delta": {}, "finish_reason": "stop"}],
                        "usage": {"prompt_tokens": 12, "completion_tokens": 8, "total_tokens": 20},
                    },
                ]
                raw = ("".join(f"data: {json.dumps(c, ensure_ascii=False)}\n\n" for c in chunks) + "data: [DONE]\n\n").encode("utf-8")
                self.send_response(200)
                self.send_header("Content-Type", "text/event-stream; charset=utf-8")
                self.send_header("Content-Length", str(len(raw)))
                self.send_header("Connection", "close")
                self.end_headers()
                self.wfile.write(raw)
                self.close_connection = True
                return

            if "/points/search" in self.path:
                col = self.path.split("/collections/", 1)[1].split("/points/search", 1)[0]
                col_data = state.qdrant.get(col) or {"points": {}}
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
                    scored.append({"id": pid, "score": (dot / (na * nb)) if na and nb else 0.0})
                scored.sort(key=lambda x: -x["score"])
                self._json(200, {"status": "ok", "result": scored[:limit]})
                return

            self._json(404, {"error": "not_found"})

    srv = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
    threading.Thread(target=srv.serve_forever, daemon=True).start()
    return srv


@contextmanager
def _managed_proc(cmd: list[str], cwd: Path, log_path: Path, env: dict[str, str], *, new_process_group: bool = False):
    kwargs = {"cwd": str(cwd), "env": env, "stdout": None, "stderr": None}
    if new_process_group and sys.platform == "win32":
        kwargs["creationflags"] = subprocess.CREATE_NEW_PROCESS_GROUP
    with log_path.open("wb") as log_file:
        kwargs["stdout"] = log_file
        kwargs["stderr"] = log_file
        proc = subprocess.Popen(cmd, **kwargs)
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
    deadline = monotonic() + 45.0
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


def _db_fingerprint(eng) -> dict:
    with eng.connect() as db:
        counts = {}
        for tbl in (
            "asset_resource",
            "kb_document",
            "kb_chunk",
            "file_object",
            "chat_session",
            "runtime_run",
            "chat_message",
            "ops_audit_event",
        ):
            counts[tbl] = int(db.execute(text(f"SELECT count(*) FROM newplatform.{tbl}")).scalar_one())
        return counts


def run_drill() -> dict:
    llm_key = "sk-drill-" + secrets.token_hex(8)
    enc_key = base64.b64encode(secrets.token_bytes(32)).decode("ascii")
    state = DrillUpstreamState(llm_key)
    upstream = start_drill_upstream(state)
    mock_port = upstream.server_address[1]
    report: dict[str, object] = {}

    try:
        with TemporaryDirectory(prefix="np-ops-drill-") as tmp:
            root = Path(tmp).resolve()
            if sys.platform == "win32":
                subprocess.run(["icacls", str(root), "/grant", "Everyone:(OI)(CI)F", "/Q"], check=True, capture_output=True)
            pgdata = root / "pgdata"
            pw = secrets.token_urlsafe(18)
            pwfile = root / "pw"
            pwfile.write_text(pw + "\n", encoding="ascii")
            try:
                pg(PG_BIN, "initdb", "-D", pgdata, "--username=fixture", "--auth=scram-sha-256", "--encoding=UTF8", "--no-locale", "--pwfile=" + str(pwfile))
            finally:
                pwfile.unlink(missing_ok=True)
            pg_port = free_port()
            subprocess.run(
                [str(PG_BIN / "pg_ctl"), "-D", str(pgdata), "-l", str(root / "pg.log"), "-o", f"-h 127.0.0.1 -p {pg_port} -c unix_socket_directories=", "start"],
                stdout=subprocess.DEVNULL,
                stderr=subprocess.DEVNULL,
                check=True,
            )

            admin_eng = create_engine(
                URL.create("postgresql+psycopg", username="fixture", password=pw, host="127.0.0.1", port=pg_port, database="postgres")
            )
            try:
                with admin_eng.connect().execution_options(isolation_level="AUTOCOMMIT") as conn:
                    conn.exec_driver_sql("CREATE ROLE misdb_gims NOLOGIN")
                    conn.exec_driver_sql("CREATE DATABASE drill_live")
                    conn.exec_driver_sql("CREATE DATABASE drill_restored")

                live_eng = create_engine(
                    URL.create("postgresql+psycopg", username="fixture", password=pw, host="127.0.0.1", port=pg_port, database="drill_live")
                )
                cipher = CredentialCipher(enc_key)
                with live_eng.connect().execution_options(isolation_level="AUTOCOMMIT") as conn:
                    conn.exec_driver_sql("CREATE SCHEMA newplatform")
                    for sql_name in (
                        "newplatform_ddl.sql",
                        "017_http_request_capability.sql",
                        "018_conversational_http_request.sql",
                        "newplatform_runtime_dml.sql",
                    ):
                        conn.exec_driver_sql((ROOT / "db" / sql_name).read_text(encoding="utf-8"))
                with live_eng.begin() as db:
                    db.execute(
                        text(
                            "INSERT INTO newplatform.platform_credential (name, encrypted_value, created_at, updated_at) "
                            "VALUES ('llm.apiKey', :v, now(), now())"
                        ),
                        {"v": cipher.encrypt("llm.apiKey", llm_key)},
                    )
                    # 灌入真实业务规模合成目录（15 组织、30 员工）用于 SQL 计数与耗时基准
                    for i in range(15):
                        db.execute(
                            text(
                                "INSERT INTO newplatform.iam_org (id, parent_id, name, org_type, directory_source, enabled, directory_present, synced_at, created_at, updated_at) "
                                "VALUES (:id, :p, :n, 'DEPARTMENT', 'USERHUB', TRUE, TRUE, now(), now(), now())"
                            ),
                            {"id": f"org-scale-{i}", "p": None if i == 0 else "org-scale-0", "n": f"测试事业部{i}"},
                        )
                    for i in range(30):
                        uid = f"emp-scale-{i}"
                        db.execute(
                            text("INSERT INTO newplatform.iam_principal (id, principal_type, created_at, updated_at) VALUES (:u, 'USER', now(), now())"),
                            {"u": uid},
                        )
                        db.execute(
                            text(
                                "INSERT INTO newplatform.iam_user (id, user_name, display_name, enabled, profile_synced_at, membership_synced_at, created_at, updated_at) "
                                "VALUES (:u, :un, :dn, TRUE, now(), now(), now(), now())"
                            ),
                            {"u": uid, "un": f"scale_u_{i}", "dn": f"规模员工{i}"},
                        )
                        db.execute(
                            text("INSERT INTO newplatform.iam_user_org (user_id, org_id, ordinal, created_at, updated_at) VALUES (:u, :o, 0, now(), now())"),
                            {"u": uid, "o": f"org-scale-{i % 15}"},
                        )

                def _write_cfg(db_name: str, tag: str) -> Path:
                    p = root / f"cfg-{tag}.yml"
                    p.write_text(
                        json.dumps(
                            {
                                "spring": {
                                    "datasource": {
                                        "url": f"jdbc:postgresql://127.0.0.1:{pg_port}/{db_name}?currentSchema=newplatform",
                                        "username": "fixture",
                                        "password": pw,
                                    }
                                },
                                "platform": {
                                    "runtime-directory": str(root / f"rt-{tag}"),
                                    "identity-mode": "simulated",
                                    "credentials": {"encryption-key": enc_key},
                                    "files": {"backend": "database"},
                                    "knowledge": {
                                        "vector": {"type": "QDRANT", "url": f"http://127.0.0.1:{mock_port}"}
                                    },
                                },
                            },
                            ensure_ascii=False,
                        ),
                        encoding="utf-8",
                    )
                    return p

                base_env = {k: os.environ[k] for k in ("PATH", "SystemRoot", "WINDIR", "TEMP", "TMP") if k in os.environ}
                cfg_live = _write_cfg("drill_live", "live")
                cfg_restored = _write_cfg("drill_restored", "restored")

                # =====================================================================
                # 演练 1：Java 21 创建存量业务数据（模型、知识库文档+向量索引、智能体、聊天会话、授权包）
                # =====================================================================
                java_port1 = free_port()
                java_cmd1 = [
                    str(JAVA_BIN), "-jar", str(JAVA_JAR),
                    "--spring.profiles.active=local",
                    "--spring.config.location=" + cfg_live.as_uri(),
                    "--server.address=127.0.0.1",
                    "--server.port=" + str(java_port1),
                ]
                legacy_file_content = "【存量风电资产】Java 阶段上传的历史文档，装机 500MW，切换前后必须保持逐字节一致。".encode("utf-8")
                legacy_file_sha = sha256(legacy_file_content).hexdigest()
                with _managed_proc(java_cmd1, root, root / "java-seed.log", base_env) as jp1, httpx.Client(
                    base_url=f"http://127.0.0.1:{java_port1}", timeout=30.0, trust_env=False
                ) as jc1:
                    _wait_ready(jc1, jp1, root / "java-seed.log", "Java(存量造数)")
                    assert jc1.post("/api/auth/login", json={"userName": "star", "password": "star" + "agent"}).status_code == 200
                    mdl_id = jc1.post(
                        "/api/resources",
                        json={
                            "type": "MODEL", "name": "存量对话嵌入模型", "ownerOrgId": "",
                            "config": {
                                "baseUrl": f"http://127.0.0.1:{mock_port}/v1", "model": "drill-llm",
                                "credentialRef": "DB:llm.apiKey", "capabilities": ["CHAT", "EMBEDDING"], "dimension": 4,
                            },
                        },
                    ).json()["id"]
                    assert jc1.post(f"/api/resources/{mdl_id}/publish").status_code == 200

                    kb_id = jc1.post(
                        "/api/resources",
                        json={"type": "KNOWLEDGE", "name": "存量风电知识库", "ownerOrgId": "", "config": {"embeddingModelId": mdl_id}},
                    ).json()["id"]
                    assert jc1.post(f"/api/resources/{kb_id}/publish").status_code == 200

                    # 批量创建 25 个额外资源以模拟真实业务目录规模
                    for idx in range(25):
                        jc1.post(
                            "/api/resources",
                            json={
                                "type": "AGENT", "name": f"存量业务智能体-{idx:02d}", "ownerOrgId": "",
                                "config": {"modelId": mdl_id, "systemPrompt": f"业务助手 {idx}"},
                            },
                        )

                    up = jc1.post("/api/files", files={"file": ("legacy_wind.txt", legacy_file_content, "text/plain")}).json()
                    legacy_file_id = up["id"]
                    assert jc1.post(f"/api/knowledge-spaces/{kb_id}/documents", json={"fileId": legacy_file_id}).status_code == 200
                    deadline = monotonic() + 15.0
                    while monotonic() < deadline:
                        jitems = jc1.get("/api/jobs", params={"resourceId": kb_id, "page": 1}).json()["items"]
                        if jitems and all(j["status"] == "SUCCEEDED" for j in jitems):
                            break
                        sleep(0.1)

                    ag_id = jc1.post(
                        "/api/resources",
                        json={
                            "type": "AGENT", "name": "存量主问答智能体", "ownerOrgId": "",
                            "bindings": [kb_id],
                            "config": {"modelId": mdl_id, "systemPrompt": "你是存量演练助手"},
                        },
                    ).json()["id"]
                    assert jc1.post(f"/api/resources/{ag_id}/publish").status_code == 200

                    java_sess = jc1.post("/api/sessions", json={"agentId": ag_id}).json()["id"]
                    r_chat_java = jc1.post(
                        f"/api/sessions/{java_sess}/runs",
                        headers={"Accept": "text/event-stream"},
                        json={"resourceId": ag_id, "input": "Java阶段存量对话", "clientRequestId": "java-seed-chat-1"},
                    )
                    assert r_chat_java.status_code == 200
                    assert _parse_sse(r_chat_java.text)[-1]["type"] == "run.completed"

                # =====================================================================
                # 演练 2：pg_dump 备份基线库并 pg_restore 到独立新库 drill_restored 核验指纹一致
                # =====================================================================
                pre_cutover_fp = _db_fingerprint(live_eng)
                dump_file = root / "drill_live_backup.dump"
                pg_env = {**base_env, "PGPASSWORD": pw}
                subprocess.run(
                    [str(PG_BIN / "pg_dump"), "-h", "127.0.0.1", "-p", str(pg_port), "-U", "fixture", "-Fc", "-f", str(dump_file), "drill_live"],
                    env=pg_env, check=True, capture_output=True,
                )
                subprocess.run(
                    [str(PG_BIN / "pg_restore"), "-h", "127.0.0.1", "-p", str(pg_port), "-U", "fixture", "-d", "drill_restored", "--no-owner", str(dump_file)],
                    env=pg_env, check=True, capture_output=True,
                )
                restored_eng = create_engine(
                    URL.create("postgresql+psycopg", username="fixture", password=pw, host="127.0.0.1", port=pg_port, database="drill_restored")
                )
                restored_fp = _db_fingerprint(restored_eng)
                restored_eng.dispose()
                assert pre_cutover_fp == restored_fp, (pre_cutover_fp, restored_fp)

                # =====================================================================
                # 演练 3：切流到 Python 标准启动进程 -> 读取存量数据、历史文件与并发压测 + 写入新数据
                # =====================================================================
                py_port1 = free_port()
                py_env1 = {
                    **base_env,
                    "NEWPLATFORM_PROFILE": "local",
                    "NEWPLATFORM_CONFIG_FILE": str(cfg_live),
                    "NEWPLATFORM_MODEL_ALLOWED_ORIGINS": f"http://127.0.0.1:{mock_port}",
                }
                py_cmd1 = [sys.executable, "-m", "uvicorn", "main:create_app", "--factory", "--host", "127.0.0.1", "--port", str(py_port1)]
                with _managed_proc(py_cmd1, ROOT / "server-python", root / "py-live1.log", py_env1) as pp1, httpx.Client(
                    base_url=f"http://127.0.0.1:{py_port1}", timeout=30.0, trust_env=False
                ) as pc1:
                    _wait_ready(pc1, pp1, root / "py-live1.log", "Python(切流接管)")
                    login_res = pc1.post("/api/auth/login", json={"userName": "star", "password": "star" + "agent"})
                    assert login_res.status_code == 200
                    cookie_val = login_res.cookies.get("NP_SESSION")
                    hdr = {"Cookie": f"NP_SESSION={cookie_val}"}

                    # 3a. 存量历史文件无损下载 + 存量向量知识库直接检索 + 存量会话历史读取
                    dl_legacy = pc1.get(f"/api/files/{legacy_file_id}/download", headers=hdr)
                    assert dl_legacy.status_code == 200
                    assert sha256(dl_legacy.content).hexdigest() == legacy_file_sha
                    s_legacy = pc1.post(f"/api/knowledge-spaces/{kb_id}/search", headers=hdr, json={"query": "存量风电装机", "topK": 3})
                    assert s_legacy.status_code == 200 and "500MW" in s_legacy.json()["items"][0]["text"]
                    hist_msgs = pc1.get(f"/api/sessions/{java_sess}/messages", headers=hdr).json()
                    assert len(hist_msgs) >= 2

                    # 3b. Python 阶段新增写入（新文件+文档+索引、新聊天）以验证回滚切回 Java 兼容
                    py_doc_bytes = "【Python期间写入】切换演练新增文档，回滚Java后必须可读。".encode("utf-8")
                    py_file_id = pc1.post("/api/files", headers=hdr, files={"file": ("py_added.txt", py_doc_bytes, "text/plain")}).json()["id"]
                    assert pc1.post(f"/api/knowledge-spaces/{kb_id}/documents", headers=hdr, json={"fileId": py_file_id}).status_code == 200
                    deadline = monotonic() + 15.0
                    while monotonic() < deadline:
                        jitems = pc1.get("/api/jobs", params={"resourceId": kb_id, "page": 1}, headers=hdr).json()["items"]
                        if jitems and all(j["status"] == "SUCCEEDED" for j in jitems):
                            break
                        sleep(0.1)

                    r_chat_py = pc1.post(
                        f"/api/sessions/{java_sess}/runs",
                        headers=hdr,
                        json={"resourceId": ag_id, "input": "Python接管期间新对话", "clientRequestId": "py-cutover-chat-1"},
                    )
                    assert r_chat_py.status_code == 200 and _parse_sse(r_chat_py.text)[-1]["type"] == "run.completed"

                    # 3c. 10 并发混合负载压测（目录查询 + 知识向量检索 + SSE 聊天）
                    def _worker_task(idx: int) -> dict:
                        t0 = perf_counter()
                        with httpx.Client(base_url=f"http://127.0.0.1:{py_port1}", timeout=30.0, trust_env=False) as wc:
                            r_list = wc.get("/api/resources", params={"page": 1, "pageSize": 20}, headers=hdr)
                            r_srch = wc.post(f"/api/knowledge-spaces/{kb_id}/search", headers=hdr, json={"query": "风电", "topK": 3})
                            s_id = wc.post("/api/sessions", headers=hdr, json={"agentId": ag_id}).json()["id"]
                            r_sse = wc.post(
                                f"/api/sessions/{s_id}/runs",
                                headers=hdr,
                                json={"resourceId": ag_id, "input": f"并发压测-{idx}", "clientRequestId": f"conc-{idx}"},
                            )
                            ok_sse = r_sse.status_code == 200 and _parse_sse(r_sse.text)[-1]["type"] == "run.completed"
                            return {
                                "idx": idx,
                                "listStatus": r_list.status_code,
                                "searchStatus": r_srch.status_code,
                                "sseOk": ok_sse,
                                "elapsedMs": round((perf_counter() - t0) * 1000, 1),
                            }

                    with ThreadPoolExecutor(max_workers=10) as pool:
                        conc_results = list(pool.map(_worker_task, range(10)))
                    assert all(r["listStatus"] == 200 and r["searchStatus"] == 200 and r["sseOk"] for r in conc_results), conc_results

                    # 3d. 多实例单活保护实测：在实例 1 持有文本聊天单活锁期间启动实例 2
                    py_port2 = free_port()
                    py_cmd2 = [sys.executable, "-m", "uvicorn", "main:create_app", "--factory", "--host", "127.0.0.1", "--port", str(py_port2)]
                    with _managed_proc(py_cmd2, ROOT / "server-python", root / "py-multi2.log", py_env1) as pp2:
                        deadline = monotonic() + 15.0
                        while monotonic() < deadline and pp2.poll() is None:
                            sleep(0.2)
                        multi_exit = pp2.poll()
                        multi_log = (root / "py-multi2.log").read_text(encoding="utf-8", errors="replace")
                        multi_rejected = (multi_exit is not None and multi_exit != 0) or ("已有 Python 文本聊天实例" in multi_log)
                        assert multi_rejected, f"多实例同时启动未被单活锁拦截: exit={multi_exit}\n{multi_log[-500:]}"

                # =====================================================================
                # 演练 4：Python 重启恢复（验证既有会话 Cookie 在重启后仍然有效）
                # =====================================================================
                py_port3 = free_port()
                py_cmd3 = [sys.executable, "-m", "uvicorn", "main:create_app", "--factory", "--host", "127.0.0.1", "--port", str(py_port3)]
                with _managed_proc(py_cmd3, ROOT / "server-python", root / "py-restart.log", py_env1) as pp3, httpx.Client(
                    base_url=f"http://127.0.0.1:{py_port3}", timeout=30.0, trust_env=False
                ) as pc3:
                    _wait_ready(pc3, pp3, root / "py-restart.log", "Python(重启恢复)")
                    me_after_restart = pc3.get("/api/auth/me", headers=hdr)
                    assert me_after_restart.status_code == 200 and me_after_restart.json()["userId"] == "star"

                # =====================================================================
                # 演练 5：回滚切回 Java 21 JAR -> 验证 Python 期间写入的数据全部可读且审计链完整
                # =====================================================================
                java_port2 = free_port()
                java_cmd2 = [
                    str(JAVA_BIN), "-jar", str(JAVA_JAR),
                    "--spring.profiles.active=local",
                    "--spring.config.location=" + cfg_live.as_uri(),
                    "--server.address=127.0.0.1",
                    "--server.port=" + str(java_port2),
                ]
                with _managed_proc(java_cmd2, root, root / "java-rollback.log", base_env) as jp2, httpx.Client(
                    base_url=f"http://127.0.0.1:{java_port2}", timeout=30.0, trust_env=False
                ) as jc2:
                    _wait_ready(jc2, jp2, root / "java-rollback.log", "Java(回滚切回)")
                    # 甚至 Python 阶段签发的 Cookie 也能直接被回滚后的 Java 识别！
                    me_java_rb = jc2.get("/api/auth/me", headers=hdr)
                    assert me_java_rb.status_code == 200 and me_java_rb.json()["userId"] == "star"
                    # 读取 Python 期间新增文件与知识检索与聊天记录
                    dl_py_from_java = jc2.get(f"/api/files/{py_file_id}/download", headers=hdr)
                    assert dl_py_from_java.status_code == 200 and dl_py_from_java.content == py_doc_bytes
                    s_py_from_java = jc2.post(f"/api/knowledge-spaces/{kb_id}/search", headers=hdr, json={"query": "切换演练新增文档", "topK": 3})
                    assert s_py_from_java.status_code == 200 and any("回滚Java后必须可读" in it["text"] for it in s_py_from_java.json()["items"])
                    rb_msgs = jc2.get(f"/api/sessions/{java_sess}/messages", headers=hdr).json()
                    assert any("Python接管期间新对话" in str(m.get("content", "")) for m in rb_msgs)
                    rb_audit = jc2.get("/api/operations/audit-integrity", headers=hdr)
                    assert rb_audit.status_code == 200

                # =====================================================================
                # 演练 6：核心接口耗时与 SQL 执行次数 / N+1 重复查询剖析（SQLAlchemy 事件探针）
                # =====================================================================
                import main as py_main
                from fastapi.testclient import TestClient

                sql_log: list[str] = []

                def _before_sql(_conn, _cursor, statement, _parameters, _context, _executemany):
                    sql_log.append(" ".join(statement.split()))

                event.listen(live_eng, "before_cursor_execute", _before_sql)
                sql_profile: dict[str, dict] = {}
                try:
                    from unittest.mock import patch
                    with patch.dict(os.environ, py_env1, clear=False), patch(
                        "main.local_database", return_value=(live_eng, "newplatform", "simulated")
                    ):
                        app_prof = py_main.create_app()
                        with TestClient(app_prof) as tc:
                            for ep_name, method, path, kwargs in (
                                ("navigation", "GET", "/api/navigation", {"headers": hdr}),
                                ("resources_page1", "GET", "/api/resources", {"params": {"page": 1, "pageSize": 20}, "headers": hdr}),
                                ("kb_documents", "GET", f"/api/knowledge-spaces/{kb_id}/documents", {"params": {"page": 1, "pageSize": 20}, "headers": hdr}),
                                ("kb_search", "POST", f"/api/knowledge-spaces/{kb_id}/search", {"json": {"query": "风电", "topK": 5}, "headers": hdr}),
                                ("audit_records", "GET", "/api/operations/audit-records", {"params": {"page": 1, "pageSize": 20}, "headers": hdr}),
                                ("users_page1", "GET", "/api/identity/users", {"params": {"page": 1, "pageSize": 20}, "headers": hdr}),
                            ):
                                sql_log.clear()
                                t0 = perf_counter()
                                resp = tc.request(method, path, **kwargs)
                                elapsed_ms = round((perf_counter() - t0) * 1000, 2)
                                assert resp.status_code == 200, (ep_name, resp.status_code, resp.text)
                                counts_by_sql: dict[str, int] = {}
                                for stmt in sql_log:
                                    counts_by_sql[stmt] = counts_by_sql.get(stmt, 0) + 1
                                repeated = {k[:90]: v for k, v in counts_by_sql.items() if v > 2}
                                sql_profile[ep_name] = {
                                    "elapsedMs": elapsed_ms,
                                    "totalSql": len(sql_log),
                                    "repeatedSqlCount": len(repeated),
                                    "topRepeated": repeated,
                                }
                finally:
                    event.remove(live_eng, "before_cursor_execute", _before_sql)

                # =====================================================================
                # 演练 7：Windows 原生 CLI Ctrl+Break 退出码 3 实测（验证对发布脚本/服务管理器的影响）
                # =====================================================================
                cli_exit_code = None
                cli_shutdown_clean = False
                if sys.platform == "win32":
                    py_port_sig = free_port()
                    sig_cmd = [
                        sys.executable, "-m", "uvicorn", "main:create_app", "--factory",
                        "--host", "127.0.0.1", "--port", str(py_port_sig),
                        "--timeout-graceful-shutdown", "2", "--no-access-log",
                    ]
                    sig_log = root / "py-ctrl-break.log"
                    with _managed_proc(sig_cmd, ROOT / "server-python", sig_log, py_env1, new_process_group=True) as ps, httpx.Client(
                        base_url=f"http://127.0.0.1:{py_port_sig}", timeout=10.0, trust_env=False
                    ) as sc:
                        _wait_ready(sc, ps, sig_log, "Python(Ctrl+Break测)")
                        ps.send_signal(signal.CTRL_BREAK_EVENT)
                        cli_exit_code = ps.wait(timeout=15)
                    txt = sig_log.read_text(encoding="utf-8", errors="replace")
                    cli_shutdown_clean = ("Application shutdown complete." in txt) and ("Traceback" not in txt)

                report = {
                    "rollbackAndBackup": {
                        "preCutoverFingerprint": pre_cutover_fp,
                        "pgRestoreMatchesExact": pre_cutover_fp == restored_fp,
                        "dumpBytes": dump_file.stat().st_size,
                        "legacyFileSha256Matches": True,
                        "pythonCutoverSearchAndWriteOk": True,
                        "rollbackToJavaReadPythonDataOk": True,
                        "sessionCookieSurvivedRestartAndJavaRollback": True,
                    },
                    "concurrency10": {
                        "totalWorkers": len(conc_results),
                        "allSucceeded": True,
                        "minMs": min(r["elapsedMs"] for r in conc_results),
                        "maxMs": max(r["elapsedMs"] for r in conc_results),
                        "avgMs": round(sum(r["elapsedMs"] for r in conc_results) / len(conc_results), 1),
                    },
                    "multiInstanceSingleActiveLock": {
                        "secondInstanceRejected": multi_rejected,
                        "secondInstanceExitCode": multi_exit,
                    },
                    "sqlAndLatencyProfile": sql_profile,
                    "windowsCtrlBreakNativeCli": {
                        "exitCode": cli_exit_code,
                        "applicationShutdownComplete": cli_shutdown_clean,
                        "serviceManagerRisk": (
                            "exitCode=3 在 Windows 服务管理器(NSSM/WinSW/SCM)与 start.ps1(exit $LASTEXITCODE) 中会被判定为非零异常退出，"
                            "可能误触发崩溃重启策略、告警或 CI/CD 停机步骤失败；需在服务包装层将受控停机退出码 3 映射为 0 或改用受控 ASGI 停机入口。"
                        ),
                    },
                }
                print("DRILL_REPORT_JSON=" + json.dumps(report, ensure_ascii=False, indent=2))
                return report
            finally:
                try:
                    live_eng.dispose()
                except Exception:
                    pass
                admin_eng.dispose()
                subprocess.run([str(PG_BIN / "pg_ctl"), "-D", str(pgdata), "-m", "fast", "stop"], stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, check=False)
    finally:
        upstream.shutdown()
        upstream.server_close()


if __name__ == "__main__":
    run_drill()
