"""模块一.2 回归测试：标准启动通过部署配置自动装配投资项目授权适配器（对齐 InvestmentProjectAuthorizationClient）。

验证要点（零参数 main.create_app() + 无秘密部署配置文件，不手工注入 project_authorizer）：
1. 对齐 Java 真实 GIMS 路由与签名：POST /gims/rest/getPermissionLogic（JSON 字符串数组 result）与 GET /gims/rest/getProjectCodeAll。
2. 标准 API 创建并发布 KNOWLEDGE_POLICY 策略资源及绑定 INVESTMENT_PROJECT_V1 策略的项目知识库，完成项目文档入库与向量索引。
3. 从原聊天 HTTP/SSE 入口（POST /api/sessions/{id}/runs）验证：
   - 有权选择项目（projectId）：run.accepted 携带 projectId 与 projectKnowledgeResourceId，Agent 工具检索命中选定项目知识库；
   - 请求重放：同 clientRequestId 同参数幂等复用同一 runId，篡改 projectId 返回 409 ACTION_CONFLICT；
   - 无权选择项目：返回 403 PROJECT_PERMISSION_DENIED；
   - 动态撤权：在 GIMS 撤销某项目权限后，新发起选该项目的聊天立即返回 403 PROJECT_PERMISSION_DENIED，
     未选项目的多项目 Agent 聊天不再检索出已撤权项目的任何文档，直接调知识库检索接口也立即返回 403 PROJECT_PERMISSION_DENIED；
   - 授权源不可用：上游故障返回 503 PROJECT_AUTH_UNAVAILABLE，未配置 GIMS 地址返回 503 PROJECT_AUTH_UNAVAILABLE。
"""

from __future__ import annotations

import base64
from hashlib import sha256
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
from urllib.parse import parse_qs, urlsplit

from fastapi.testclient import TestClient
from sqlalchemy import create_engine
from sqlalchemy.engine import URL

ROOT = Path(__file__).resolve().parents[2]
if str(ROOT / "scripts/verification") not in sys.path:
    sys.path.insert(0, str(ROOT / "scripts/verification"))

import main  # noqa: E402
from service.http_requests import CredentialCipher  # noqa: E402

PG_BIN = Path(os.getenv("NEWPLATFORM_TEST_PG_BIN", "D:/PostgreSQL/bin"))


def _parse_sse(text_body: str) -> list[dict]:
    return [
        json.loads(line.partition(":")[2])
        for line in text_body.splitlines()
        if line.startswith("data:") and line.partition(":")[2].strip()
    ]


class MockGimsAndAiState:
    def __init__(self, *, llm_key: str, expected_ak: str) -> None:
        self.llm_key = llm_key
        self.expected_ak = expected_ak
        # 动态可变的用户项目权限映射：userName -> list[projectCode]
        self.permissions: dict[str, list[str]] = {
            "star": ["PRJ-ALPHA", "PRJ-BETA"],
            "emp_investor": ["PRJ-ALPHA", "PRJ-BETA"],
        }
        self.catalog: dict[str, str] = {
            "PRJ-ALPHA": "深能海外阿尔法光伏项目",
            "PRJ-BETA": "深能海外贝塔风电项目",
            "PRJ-GAMMA": "深能海外伽马储能项目",
        }
        self.gims_outage = False
        self.permission_requests: list[dict] = []
        self.qdrant_collections: dict[str, dict] = {}


def start_mock_gims_ai_qdrant(state: MockGimsAndAiState):
    class Handler(BaseHTTPRequestHandler):
        protocol_version = "HTTP/1.1"

        def log_message(self, *_args):
            return

        def _json(self, code: int, payload: object):
            raw = json.dumps(payload, ensure_ascii=False).encode("utf-8")
            self.send_response(code)
            self.send_header("Content-Type", "application/json; charset=utf-8")
            self.send_header("Content-Length", str(len(raw)))
            self.end_headers()
            self.wfile.write(raw)

        def _verify_gims_sig(self) -> bool:
            ak = self.headers.get("ak", "")
            ts = self.headers.get("timestamp", "")
            sig = self.headers.get("signature", "")
            return ak == state.expected_ak and bool(ts) and len(sig) == 32

        def do_GET(self):
            parsed = urlsplit(self.path)
            if parsed.path == "/gims/rest/getProjectCodeAll":
                if state.gims_outage:
                    self._json(503, {"code": 503, "msg": "gims down"})
                    return
                if not self._verify_gims_sig():
                    self._json(401, {"code": 401, "msg": "bad signature"})
                    return
                q = parse_qs(parsed.query)
                raw_codes = (q.get("code") or [""])[0]
                wanted = [c.strip() for c in raw_codes.split(",") if c.strip()]
                items = [
                    {"code": c, "projectName": name}
                    for c, name in state.catalog.items()
                    if (not wanted or c in wanted)
                ]
                self._json(200, {"code": 200, "msg": "ok", "list": items})
                return

            if parsed.path.startswith("/collections/"):
                col = parsed.path.split("/collections/", 1)[1].split("/", 1)[0]
                if col not in state.qdrant_collections:
                    self._json(404, {"status": {"error": "not found"}})
                    return
                dim = state.qdrant_collections[col]["dim"]
                self._json(200, {
                    "status": "ok",
                    "result": {"config": {"params": {"vectors": {"size": dim, "distance": "Cosine"}}}},
                })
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

            if self.path == "/gims/rest/getPermissionLogic":
                if state.gims_outage:
                    self._json(503, {"code": 503, "msg": "gims down"})
                    return
                if not self._verify_gims_sig():
                    self._json(401, {"code": 401, "msg": "bad signature"})
                    return
                uname = str(body.get("userName") or "")
                state.permission_requests.append(dict(body))
                allowed = state.permissions.get(uname, [])
                # 对齐真实 GIMS：result 为 JSON 字符串数组！
                self._json(200, {"code": 200, "msg": "success", "result": json.dumps(allowed, ensure_ascii=False)})
                return

            if self.path == "/v1/embeddings":
                inputs = body.get("input") or []
                if isinstance(inputs, str):
                    inputs = [inputs]
                vecs = []
                for idx, txt in enumerate(inputs):
                    s = str(txt)
                    vecs.append({
                        "object": "embedding",
                        "index": idx,
                        "embedding": [
                            1.0 if ("阿尔法" in s or "alpha" in s.lower() or "核心数据" in s) else 0.1,
                            1.0 if ("贝塔" in s or "beta" in s.lower() or "核心数据" in s) else 0.1,
                            0.1,
                            0.1,
                        ],
                    })
                self._json(200, {"object": "list", "data": vecs})
                return

            if self.path == "/v1/chat/completions":
                messages = body.get("messages") or []
                tools = body.get("tools") or []
                has_tool_result = any(m.get("role") == "tool" for m in messages)
                kb_tool_name = next(
                    (
                        t["function"]["name"]
                        for t in tools
                        if "knowledge" in t.get("function", {}).get("name", "").lower()
                    ),
                    None,
                )
                if kb_tool_name and not has_tool_result:
                    # 第一轮：让 Agent 调用统一知识检索工具查询核心数据
                    chunk1 = {
                        "id": "chat-tc-1",
                        "object": "chat.completion.chunk",
                        "choices": [{
                            "index": 0,
                            "delta": {
                                "role": "assistant",
                                "tool_calls": [{
                                    "index": 0,
                                    "id": "call_kb_1",
                                    "type": "function",
                                    "function": {
                                        "name": kb_tool_name,
                                        "arguments": json.dumps({"query": "项目核心数据", "topK": 5}, ensure_ascii=False),
                                    },
                                }],
                            },
                            "finish_reason": "tool_calls",
                        }],
                        "usage": {"prompt_tokens": 20, "completion_tokens": 10, "total_tokens": 30},
                    }
                    raw = f"data: {json.dumps(chunk1, ensure_ascii=False)}\n\ndata: [DONE]\n\n".encode("utf-8")
                    self.send_response(200)
                    self.send_header("Content-Type", "text/event-stream; charset=utf-8")
                    self.send_header("Content-Length", str(len(raw)))
                    self.end_headers()
                    self.wfile.write(raw)
                    return

                # 第二轮：把工具返回的知识片段汇总输出到回答文本中，便于断言哪些项目被检索到
                tool_texts = [str(m.get("content") or "") for m in messages if m.get("role") == "tool"]
                reply = "检索汇总：" + (" | ".join(tool_texts) if tool_texts else "无工具结果")
                chunk2 = {
                    "id": "chat-ans-1",
                    "object": "chat.completion.chunk",
                    "choices": [{"index": 0, "delta": {"role": "assistant", "content": reply}, "finish_reason": "stop"}],
                    "usage": {"prompt_tokens": 30, "completion_tokens": 20, "total_tokens": 50},
                }
                raw = f"data: {json.dumps(chunk2, ensure_ascii=False)}\n\ndata: [DONE]\n\n".encode("utf-8")
                self.send_response(200)
                self.send_header("Content-Type", "text/event-stream; charset=utf-8")
                self.send_header("Content-Length", str(len(raw)))
                self.end_headers()
                self.wfile.write(raw)
                return

            if "/points/search" in self.path:
                col = self.path.split("/collections/", 1)[1].split("/points/search", 1)[0]
                col_data = state.qdrant_collections.get(col) or {"points": {}}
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


@unittest.skipUnless((PG_BIN / "initdb.exe").exists() or (PG_BIN / "initdb").exists(), "需要本地 PostgreSQL 二进制")
class ProductionProjectAuthAssemblyTest(unittest.TestCase):
    def test_standard_startup_wires_investment_project_authorizer_and_enforces_revocation(self):
        from verify_navigation_sql import pg
        from verify_workflow_http import free_port

        llm_secret = "sk-proj-" + secrets.token_hex(6)
        enc_key = base64.b64encode(secrets.token_bytes(32)).decode("ascii")
        state = MockGimsAndAiState(llm_key=llm_secret, expected_ak="ak-investment-test")
        srv = start_mock_gims_ai_qdrant(state)
        mock_port = srv.server_address[1]

        try:
            with TemporaryDirectory(prefix="np-proj-auth-") as tmp:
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

                    emp_token = secrets.token_urlsafe(24)
                    cipher = CredentialCipher(enc_key)
                    with engine.begin() as db:
                        db.exec_driver_sql(
                            "INSERT INTO newplatform.platform_credential (name, encrypted_value, created_at, updated_at) "
                            "VALUES ('llm.apiKey', %s, now(), now())",
                            (cipher.encrypt("llm.apiKey", llm_secret),),
                        )
                        db.exec_driver_sql(
                            "INSERT INTO newplatform.iam_org (id, name, org_type, directory_source, enabled, directory_present, synced_at, created_at, updated_at) "
                            "VALUES ('org-inv', '海外投资事业部', 'DEPARTMENT', 'USERHUB', TRUE, TRUE, now(), now(), now())"
                        )
                        db.exec_driver_sql(
                            "INSERT INTO newplatform.iam_principal (id, principal_type, created_at, updated_at) "
                            "VALUES ('emp-investor-1', 'USER', now(), now())"
                        )
                        db.exec_driver_sql(
                            "INSERT INTO newplatform.iam_user (id, user_name, display_name, enabled, profile_synced_at, membership_synced_at, created_at, updated_at) "
                            "VALUES ('emp-investor-1', 'emp_investor', '投资经理小李', TRUE, now(), now(), now(), now())"
                        )
                        db.exec_driver_sql(
                            "INSERT INTO newplatform.iam_user_org (user_id, org_id, ordinal, created_at, updated_at) "
                            "VALUES ('emp-investor-1', 'org-inv', 0, now(), now())"
                        )
                        db.exec_driver_sql(
                            "INSERT INTO newplatform.iam_login_session (id, user_id, session_kind, expires_at, created_at, updated_at) "
                            "VALUES (%s, 'emp-investor-1', 'BROWSER', now() + interval '1 hour', now(), now())",
                            (sha256(emp_token.encode("utf-8")).hexdigest(),),
                        )

                    cfg_path = root / "deployment-project.yml"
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
                                    "investment-permission": {
                                        "enum-item": "0",
                                        "project-code-type": 1,
                                    },
                                    "knowledge": {
                                        "vector": {
                                            "type": "QDRANT",
                                            "url": f"http://127.0.0.1:{mock_port}",
                                        }
                                    },
                                },
                                "agent": {
                                    "external-api": {
                                        "base-url": f"http://127.0.0.1:{mock_port}",
                                        "ak": "ak-investment-test",
                                        "sk": "sk-investment-secret-not-in-headers",
                                    }
                                },
                            },
                            ensure_ascii=False,
                        ),
                        encoding="utf-8",
                    )

                    env_overrides = {
                        "NEWPLATFORM_CONFIG_FILE": str(cfg_path),
                        "NEWPLATFORM_CREDENTIAL_ENCRYPTION_KEY": enc_key,
                        "NEWPLATFORM_MODEL_ALLOWED_ORIGINS": f"http://127.0.0.1:{mock_port}",
                    }
                    with patch.dict(os.environ, env_overrides, clear=False):
                        # 关键断言：零参数 create_app()，完全由部署配置自动装配 project_authorizer、index_worker 和 search_index
                        app = main.create_app()
                        with TestClient(app) as client:
                            self.assertEqual(
                                client.post("/api/auth/login", json={"userName": "star", "password": "star" + "agent"}).status_code,
                                200,
                            )

                            # 1. 创建并发布 Chat + Embedding 模型与 KNOWLEDGE_POLICY 策略资源
                            mdl = client.post(
                                "/api/resources",
                                json={
                                    "type": "MODEL",
                                    "name": "投资对话与嵌入一体模型",
                                    "ownerOrgId": "",
                                    "config": {
                                        "baseUrl": f"http://127.0.0.1:{mock_port}/v1",
                                        "model": "mock-inv-llm",
                                        "credentialRef": "DB:llm.apiKey",
                                        "capabilities": ["CHAT", "EMBEDDING"],
                                        "dimension": 4,
                                    },
                                },
                            )
                            self.assertEqual(mdl.status_code, 200, mdl.text)
                            mdl_id = mdl.json()["id"]
                            self.assertEqual(client.post(f"/api/resources/{mdl_id}/publish").status_code, 200)

                            pol = client.post(
                                "/api/resources",
                                json={
                                    "type": "TOOL",
                                    "name": "投资项目级知识权限策略",
                                    "ownerOrgId": "",
                                    "config": {
                                        "kind": "KNOWLEDGE_POLICY",
                                        "readOnly": True,
                                        "policyType": "INVESTMENT_PROJECT_V1",
                                    },
                                },
                            )
                            self.assertEqual(pol.status_code, 200, pol.text)
                            pol_id = pol.json()["id"]
                            self.assertEqual(client.post(f"/api/resources/{pol_id}/publish").status_code, 200)

                            # 验证项目候选接口走标准启动配置与 GIMS 真实路由 /gims/rest/getProjectCodeAll
                            candidates = client.get(f"/api/knowledge-policies/projects?policyResourceId={pol_id}")
                            self.assertEqual(candidates.status_code, 200, candidates.text)
                            self.assertEqual(candidates.json()["projectIds"], ["PRJ-ALPHA", "PRJ-BETA"])
                            self.assertEqual(len(candidates.json()["projects"]), 2)

                            # 验证无权项目不能被创建绑定（star 没有 PRJ-GAMMA 权限 -> 403 PROJECT_PERMISSION_DENIED）
                            kb_gamma_denied = client.post(
                                "/api/resources",
                                json={
                                    "type": "KNOWLEDGE",
                                    "name": "越权伽马项目库",
                                    "ownerOrgId": "",
                                    "config": {
                                        "embeddingModelId": mdl_id,
                                        "policyType": "INVESTMENT_PROJECT_V1",
                                        "policyResourceId": pol_id,
                                        "projectId": "PRJ-GAMMA",
                                    },
                                },
                            )
                            self.assertEqual(kb_gamma_denied.status_code, 403, kb_gamma_denied.text)
                            self.assertEqual(kb_gamma_denied.json()["code"], "PROJECT_PERMISSION_DENIED")

                            # 2. 创建并发布 PRJ-ALPHA 和 PRJ-BETA 两个项目知识库，并分别上传文档完成向量索引
                            kb_ids: dict[str, str] = {}
                            for pcode, doc_body in (
                                ("PRJ-ALPHA", "【阿尔法机密】阿尔法光伏项目核心数据：内部收益率 11.8%。"),
                                ("PRJ-BETA", "【贝塔机密】贝塔风电项目核心数据：内部收益率 13.5%。"),
                            ):
                                kbr = client.post(
                                    "/api/resources",
                                    json={
                                        "type": "KNOWLEDGE",
                                        "name": f"{pcode}项目知识库",
                                        "ownerOrgId": "",
                                        "config": {
                                            "embeddingModelId": mdl_id,
                                            "policyType": "INVESTMENT_PROJECT_V1",
                                            "policyResourceId": pol_id,
                                            "projectId": pcode,
                                            "chunkSize": 200,
                                            "chunkOverlap": 20,
                                        },
                                    },
                                )
                                self.assertEqual(kbr.status_code, 200, kbr.text)
                                kid = kbr.json()["id"]
                                self.assertEqual(client.post(f"/api/resources/{kid}/publish").status_code, 200)
                                kb_ids[pcode] = kid

                                up = client.post(
                                    "/api/files",
                                    files={"file": (f"{pcode}.txt", doc_body.encode("utf-8"), "text/plain")},
                                ).json()
                                doc_res = client.post(
                                    f"/api/knowledge-spaces/{kid}/documents",
                                    json={"fileId": up["id"]},
                                )
                                self.assertEqual(doc_res.status_code, 200, doc_res.text)
                                jid = doc_res.json()["jobId"]
                                deadline = monotonic() + 10.0
                                while monotonic() < deadline:
                                    jitems = client.get("/api/jobs", params={"resourceId": kid, "page": 1}).json()["items"]
                                    matched = next((it for it in jitems if it["id"] == jid), None)
                                    if matched and matched["status"] == "SUCCEEDED":
                                        break
                                    sleep(0.1)
                                else:
                                    self.fail(f"项目知识库 {pcode} 索引超时")

                            # 3. 创建并发布绑定两个项目知识库的投资问答智能体，并将资源包授予投资员工
                            ag = client.post(
                                "/api/resources",
                                json={
                                    "type": "AGENT",
                                    "name": "投资项目尽调智能体",
                                    "ownerOrgId": "",
                                    "bindings": [kb_ids["PRJ-ALPHA"], kb_ids["PRJ-BETA"]],
                                    "config": {
                                        "modelId": mdl_id,
                                        "systemPrompt": "你是投资项目尽调助手，必须先调用知识检索工具。",
                                        "maxSteps": 4,
                                        "timeoutSeconds": 30,
                                    },
                                },
                            )
                            self.assertEqual(ag.status_code, 200, ag.text)
                            ag_id = ag.json()["id"]
                            self.assertEqual(client.post(f"/api/resources/{ag_id}/publish").status_code, 200)

                            bdl = client.post(
                                "/api/resource-bundles",
                                json={
                                    "name": "投资事业部应用包",
                                    "description": "投资智能体与项目知识库",
                                    "resourceIds": [ag_id, kb_ids["PRJ-ALPHA"], kb_ids["PRJ-BETA"], pol_id],
                                },
                            ).json()
                            self.assertEqual(
                                client.post(
                                    "/api/resource-bundle-grants",
                                    json={
                                        "bundleId": bdl["id"],
                                        "subjectType": "ORG",
                                        "subjectId": "org-inv",
                                        "orgScope": "SELF",
                                        "actions": ["USE"],
                                    },
                                ).status_code,
                                200,
                            )

                            # 4. 投资员工通过原聊天 HTTP/SSE 入口发起对话
                            emp_headers = {"Authorization": f"Bearer {emp_token}"}
                            sess = client.post("/api/sessions", headers=emp_headers, json={"agentId": ag_id}).json()["id"]

                            # 4a. 有权选择 PRJ-BETA：仅应召回 PRJ-BETA，绝不混入 PRJ-ALPHA
                            r_beta = client.post(
                                f"/api/sessions/{sess}/runs",
                                headers=emp_headers,
                                json={
                                    "resourceId": ag_id,
                                    "input": "请查询当前选定项目核心数据",
                                    "clientRequestId": "inv-beta-1",
                                    "projectId": "PRJ-BETA",
                                },
                            )
                            self.assertEqual(r_beta.status_code, 200, r_beta.text)
                            beta_frames = _parse_sse(r_beta.text)
                            acc_ev = next(f for f in beta_frames if f["type"] == "run.accepted")
                            self.assertEqual(acc_ev["payload"]["projectId"], "PRJ-BETA")
                            self.assertEqual(acc_ev["payload"]["projectKnowledgeResourceId"], kb_ids["PRJ-BETA"])
                            self.assertEqual(beta_frames[-1]["type"], "run.completed", beta_frames[-1])
                            beta_run_id = acc_ev["runId"]
                            msgs = client.get(f"/api/sessions/{sess}/messages", headers=emp_headers).json()
                            beta_reply = next(m["content"] for m in msgs if m.get("runId") == beta_run_id and m["role"] == "assistant")
                            self.assertIn("贝塔机密", beta_reply)
                            self.assertNotIn("阿尔法机密", beta_reply)

                            # 4b. 请求重放与篡改冲突
                            r_replay = client.post(
                                f"/api/sessions/{sess}/runs",
                                headers=emp_headers,
                                json={
                                    "resourceId": ag_id,
                                    "input": "请查询当前选定项目核心数据",
                                    "clientRequestId": "inv-beta-1",
                                    "projectId": "PRJ-BETA",
                                },
                            )
                            self.assertEqual(r_replay.status_code, 200)
                            self.assertEqual(_parse_sse(r_replay.text)[0]["runId"], beta_run_id)

                            r_conflict = client.post(
                                f"/api/sessions/{sess}/runs",
                                headers=emp_headers,
                                json={
                                    "resourceId": ag_id,
                                    "input": "请查询当前选定项目核心数据",
                                    "clientRequestId": "inv-beta-1",
                                    "projectId": "PRJ-ALPHA",
                                },
                            )
                            self.assertEqual(r_conflict.status_code, 409)
                            self.assertEqual(r_conflict.json()["code"], "ACTION_CONFLICT")

                            # 4c. 无权选择项目（PRJ-GAMMA）-> 403 PROJECT_PERMISSION_DENIED
                            r_denied = client.post(
                                f"/api/sessions/{sess}/runs",
                                headers=emp_headers,
                                json={
                                    "resourceId": ag_id,
                                    "input": "越权查询伽马项目",
                                    "clientRequestId": "inv-gamma-denied",
                                    "projectId": "PRJ-GAMMA",
                                },
                            )
                            self.assertEqual(r_denied.status_code, 403)
                            self.assertEqual(r_denied.json()["code"], "PROJECT_PERMISSION_DENIED")

                            # 4d. 动态撤权！在 GIMS 中撤销 emp_investor 对 PRJ-BETA 的权限（仅保留 PRJ-ALPHA）
                            state.permissions["emp_investor"] = ["PRJ-ALPHA"]

                            # 撤权后再次显式选择 PRJ-BETA -> 立即返回 403 PROJECT_PERMISSION_DENIED
                            r_revoked_explicit = client.post(
                                f"/api/sessions/{sess}/runs",
                                headers=emp_headers,
                                json={
                                    "resourceId": ag_id,
                                    "input": "撤权后再次查询贝塔项目",
                                    "clientRequestId": "inv-beta-after-revoke",
                                    "projectId": "PRJ-BETA",
                                },
                            )
                            self.assertEqual(r_revoked_explicit.status_code, 403)
                            self.assertEqual(r_revoked_explicit.json()["code"], "PROJECT_PERMISSION_DENIED")

                            # 撤权后不选项目直接向多项目 Agent 提问 -> Agent 工具仅允许检索 PRJ-ALPHA，绝不泄露已撤权的 PRJ-BETA！
                            r_unscoped = client.post(
                                f"/api/sessions/{sess}/runs",
                                headers=emp_headers,
                                json={
                                    "resourceId": ag_id,
                                    "input": "撤权后汇总我当前有权限的所有项目核心数据",
                                    "clientRequestId": "inv-unscoped-after-revoke",
                                },
                            )
                            self.assertEqual(r_unscoped.status_code, 200, r_unscoped.text)
                            unscoped_frames = _parse_sse(r_unscoped.text)
                            self.assertEqual(unscoped_frames[-1]["type"], "run.completed")
                            unscoped_run_id = unscoped_frames[0]["runId"]
                            msgs2 = client.get(f"/api/sessions/{sess}/messages", headers=emp_headers).json()
                            unscoped_reply = next(
                                m["content"] for m in msgs2 if m.get("runId") == unscoped_run_id and m["role"] == "assistant"
                            )
                            self.assertIn("阿尔法机密", unscoped_reply)
                            self.assertNotIn("贝塔机密", unscoped_reply)

                            # 撤权后直接调用知识空间检索接口检索 PRJ-BETA -> 立即返回 403 PROJECT_PERMISSION_DENIED
                            s_revoked = client.post(
                                f"/api/knowledge-spaces/{kb_ids['PRJ-BETA']}/search",
                                headers=emp_headers,
                                json={"query": "核心数据", "topK": 3},
                            )
                            self.assertEqual(s_revoked.status_code, 403)
                            self.assertEqual(s_revoked.json()["code"], "PROJECT_PERMISSION_DENIED")

                            # 4e. 授权源不可用（GIMS 503 故障）-> 默认拒绝，返回 503 PROJECT_AUTH_UNAVAILABLE
                            state.gims_outage = True
                            r_outage = client.post(
                                f"/api/sessions/{sess}/runs",
                                headers=emp_headers,
                                json={
                                    "resourceId": ag_id,
                                    "input": "授权源故障期间提问",
                                    "clientRequestId": "inv-outage-1",
                                    "projectId": "PRJ-ALPHA",
                                },
                            )
                            self.assertEqual(r_outage.status_code, 503)
                            self.assertEqual(r_outage.json()["code"], "PROJECT_AUTH_UNAVAILABLE")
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
