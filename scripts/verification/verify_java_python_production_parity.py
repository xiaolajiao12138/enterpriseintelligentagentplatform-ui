"""可追溯的 Java 21 vs Python 标准启动全模块生产装配同场对照验收脚本（模块三.6）。

在同一套临时 PostgreSQL 16 隔离库（java_parity / python_parity）与同一个回环模拟企业上游服务下，
同场启动原版 Java JAR（server/target/newplatform-server-1.0.0.jar）与 Python 标准 Uvicorn 工厂进程
（main:create_app --factory），使用完全相同的合成请求逐项对照：
1. 协议基线与错误包络（/api/health、/api/auth/mode、未知路由 404 NOT_FOUND、非法方法 405 METHOD_NOT_ALLOWED）；
2. 企业目录 UserHub（DB:userhub.token 解密、目录登录、部门树同步、穿透查人、人员移除停用 403 USER_DISABLED、上游 503）；
3. 知识库生产装配（上传、后台向量索引、向量检索、换版、越权 403、撤权立即 403、审计哈希链完整性）；
4. 投资项目授权与聊天 SSE（候选项目、越权建库 403 + 事务回滚零残留、AGENT 顶层 invocation/agentRole、
   聊天 projectId 选择 SSE 事件序列与隔离召回、clientRequestId 重放幂等与篡改 409、无权 debug 403、GIMS 动态撤权与 503）；
5. 生产 disabled 模式下的应急维护登录（HTTPS 校验、401 错误口令、Cookie 属性、注销失效）与
   三源附件采集（GIMS PROJECT/GLOBAL + MIMS 入库、后台索引、向量检索、原件下载字节一致、重复采集幂等）。
"""

from __future__ import annotations

import base64
from contextlib import contextmanager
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
from urllib.parse import parse_qs, urlsplit

import httpx
from sqlalchemy import create_engine, text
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


class ParityUpstreamState:
    def __init__(self, *, userhub_token: str, gims_ak: str, llm_key: str) -> None:
        self.userhub_token = userhub_token
        self.gims_ak = gims_ak
        self.llm_key = llm_key
        self.reset_dynamic_flags()
        self.qdrant_collections: dict[str, dict] = {}

    def reset_dynamic_flags(self) -> None:
        self.userhub_down = False
        self.gims_down = False
        self.departments = {
            "d-root": {
                "id": "d-root",
                "name": "深能集团总部",
                "parentId": "",
                "code": "SN_ROOT",
                "state": "1",
                "level": 1,
                "isLeaf": 0,
                "deleted": 0,
            },
            "d-inv": {
                "id": "d-inv",
                "name": "海外投资部",
                "parentId": "d-root",
                "parentName": "深能集团总部",
                "code": "SN_INV",
                "state": "1",
                "level": 2,
                "isLeaf": 1,
                "deleted": 0,
            },
        }
        self.users = {
            "u-parity-1": {
                "userId": "u-parity-1",
                "id": "u-parity-1",
                "userName": "uh_parity",
                "displayName": "周对照",
                "workNo": "SN9001",
                "departmentIds": "d-inv",
                "departmentNames": "海外投资部",
                "state": "1",
            }
        }
        self.gims_permissions = {
            "star": ["PRJ-ALPHA", "PRJ-BETA"],
            "uh_parity": ["PRJ-ALPHA", "PRJ-BETA"],
            "v_liyu": ["PRJ-ALPHA", "PRJ-BETA"],
        }
        self.gims_projects = {
            "PRJ-ALPHA": "阿尔法海上风电项目",
            "PRJ-BETA": "贝塔抽水蓄能项目",
            "PRJ-GAMMA": "伽马未授权项目",
        }
        self.project_attachments = {
            ("PRJ-ALPHA", 3): [
                {
                    "code": "PRJ-ALPHA",
                    "name": "投决批复节点",
                    "updateAt": "2026-12-20T10:00:00Z",
                    "file": ["/upload/2026/alpha_decision.txt?fileName=阿尔法投决批复.txt"],
                }
            ]
        }
        self.global_attachments = {
            "POLICY_DOCUMENT": [
                {
                    "id": 901,
                    "fileName": "海外并购风控指引.txt",
                    "fileUrl": "/gims/upload/policy/overseas_risk.txt",
                    "updatedAt": "2026-12-19T08:00:00Z",
                    "version": 1,
                    "isDeleted": 0,
                }
            ],
            "ANALYSIS_MATERIAL": [],
            "INSTITUTIONAL_DOCUMENT": [],
        }
        self.mims_attachments = [
            {
                "id": "mims-901",
                "fileName": "汽轮机转子探伤记录.txt",
                "createdTime": "2026-12-21 12:00:00",
            }
        ]
        self.files = {
            "/gims/upload/2026/alpha_decision.txt": (
                "【项目采集对照】阿尔法海上风电装机 400MW，核准文号 SN-2026-01。".encode("utf-8"),
                '"etag-alpha-1"',
            ),
            "/gims/upload/policy/overseas_risk.txt": (
                "【全局采集对照】海外并购项目汇率对冲比例不得低于 70%。".encode("utf-8"),
                '"etag-global-1"',
            ),
            "/mims/rest/open/attachments/download/mims-901": (
                "【MIMS采集对照】汽轮机高压转子磁粉探伤无裂纹缺陷。".encode("utf-8"),
                '"etag-mims-1"',
            ),
        }


def start_parity_upstream(state: ParityUpstreamState):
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

        def _valid_gims(self) -> bool:
            return (
                self.headers.get("ak") == state.gims_ak
                and bool(self.headers.get("timestamp"))
                and len(self.headers.get("signature") or "") == 32
            )

        def do_GET(self):
            parsed = urlsplit(self.path)
            if parsed.path == "/gims/rest/getProjectCodeAll":
                if state.gims_down:
                    self._json(503, {"code": 503})
                    return
                if not self._valid_gims():
                    self._json(401, {"code": 401})
                    return
                q = parse_qs(parsed.query)
                wanted = [c.strip() for c in (q.get("code") or [""])[0].split(",") if c.strip()]
                items = [
                    {"code": c, "projectName": n}
                    for c, n in state.gims_projects.items()
                    if not wanted or c in wanted
                ]
                self._json(200, {"code": 200, "list": items})
                return

            if parsed.path == "/gims/rest/getLoadDocData":
                if not self._valid_gims():
                    self._json(401, {"code": 401})
                    return
                cat = (parse_qs(parsed.query).get("type") or [""])[0]
                self._json(200, state.global_attachments.get(cat, []))
                return

            if parsed.path in state.files:
                if parsed.path.startswith("/gims/") and not self._valid_gims():
                    self._json(401, {"code": 401})
                    return
                raw, etag = state.files[parsed.path]
                if self.headers.get("If-None-Match") == etag:
                    self.send_response(304)
                    self.send_header("ETag", etag)
                    self.send_header("Content-Length", "0")
                    self.send_header("Connection", "close")
                    self.end_headers()
                    self.close_connection = True
                    return
                self.send_response(200)
                self.send_header("Content-Type", "text/plain; charset=utf-8")
                self.send_header("ETag", etag)
                self.send_header("Content-Length", str(len(raw)))
                self.send_header("Connection", "close")
                self.end_headers()
                self.wfile.write(raw)
                self.close_connection = True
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

        def do_DELETE(self):
            if self.path.startswith("/collections/"):
                col = self.path.split("/collections/", 1)[1].split("/", 1)[0].split("?", 1)[0]
                state.qdrant_collections.pop(col, None)
                self._json(200, {"status": "ok", "result": True})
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

            if self.path == "/userhub/rest/selectPageQuery":
                if state.userhub_down:
                    self._json(503, {"success": False, "code": 503})
                    return
                if self.headers.get("Authorization") != f"Bearer {state.userhub_token}":
                    self._json(401, {"success": False, "code": 401})
                    return
                rows = list(state.users.values())
                if body.get("userName"):
                    rows = [u for u in rows if u.get("userName") == body["userName"]]
                if body.get("userId"):
                    rows = [u for u in rows if u.get("userId") == body["userId"]]
                if body.get("displayName"):
                    rows = [u for u in rows if body["displayName"] in u.get("displayName", "")]
                if body.get("departmentIds"):
                    allowed = set(str(body["departmentIds"]).split(","))
                    rows = [u for u in rows if u.get("departmentIds") in allowed]
                page = int(body.get("page", 1))
                size = int(body.get("size", 20))
                self._json(200, {"success": True, "code": 200, "total": len(rows), "data": rows[(page - 1) * size : page * size]})
                return

            if self.path == "/userhub/rest/queryDepartment":
                if state.userhub_down:
                    self._json(503, {"success": False, "code": 503})
                    return
                if self.headers.get("Authorization") != f"Bearer {state.userhub_token}":
                    self._json(401, {"success": False, "code": 401})
                    return
                depts = list(state.departments.values())
                if body.get("id"):
                    depts = [d for d in depts if d["id"] == str(body["id"])]
                self._json(200, {"success": True, "code": 200, "data": depts})
                return

            if self.path == "/gims/rest/getPermissionLogic":
                if state.gims_down:
                    self._json(503, {"code": 503})
                    return
                if not self._valid_gims():
                    self._json(401, {"code": 401})
                    return
                uname = str(body.get("userName") or "")
                self._json(200, {"code": 200, "result": json.dumps(state.gims_permissions.get(uname, []), ensure_ascii=False)})
                return

            if self.path == "/gims/rest/getAttachmentCollection":
                if not self._valid_gims():
                    self._json(401, {"code": 401})
                    return
                code = str(body.get("code") or "")
                stage = int(body.get("type", 0))
                self._json(200, {"code": 200, "list": state.project_attachments.get((code, stage), [])})
                return

            if self.path == "/mims/rest/open/attachments/list":
                page = int(body.get("page", 1))
                since = str(body.get("date") or "1970-01-01 00:00:00")
                matched = [item for item in state.mims_attachments if item["createdTime"] >= since]
                self._json(200, {"code": "200", "data": matched if page == 1 else []})
                return

            if self.path == "/v1/embeddings":
                if self.headers.get("Authorization") != f"Bearer {state.llm_key}":
                    self._json(401, {"error": {"message": "bad key"}})
                    return
                inputs = body.get("input") or []
                if isinstance(inputs, str):
                    inputs = [inputs]
                vecs = []
                for idx, txt in enumerate(inputs):
                    s = str(txt)
                    vecs.append(
                        {
                            "object": "embedding",
                            "index": idx,
                            "embedding": [
                                1.0 if ("阿尔法" in s or "海上风电" in s or "指标" in s) else 0.1,
                                1.0 if ("贝塔" in s or "抽水蓄能" in s or "指标" in s) else 0.1,
                                1.0 if ("汇率" in s or "并购" in s) else 0.1,
                                1.0 if ("汽轮机" in s or "探伤" in s) else 0.1,
                            ],
                        }
                    )
                self._json(
                    200,
                    {
                        "object": "list",
                        "data": vecs,
                        "model": str(body.get("model") or "parity-llm"),
                        "usage": {"prompt_tokens": max(1, len(vecs) * 4), "total_tokens": max(1, len(vecs) * 4)},
                    },
                )
                return

            if self.path == "/v1/chat/completions":
                if self.headers.get("Authorization") != f"Bearer {state.llm_key}":
                    self._json(401, {"error": {"message": "bad key"}})
                    return
                messages = body.get("messages") or []
                tools = body.get("tools") or []
                has_tool = any(m.get("role") == "tool" for m in messages)
                kb_tool = next(
                    (t["function"]["name"] for t in tools if "knowledge" in t.get("function", {}).get("name", "").lower()),
                    None,
                )
                model_name = str(body.get("model") or "parity-llm")
                if kb_tool and not has_tool:
                    chunks = [
                        {
                            "id": "c-1",
                            "object": "chat.completion.chunk",
                            "created": 1735000000,
                            "model": model_name,
                            "choices": [
                                {
                                    "index": 0,
                                    "delta": {
                                        "role": "assistant",
                                        "tool_calls": [
                                            {
                                                "index": 0,
                                                "id": "tc_1",
                                                "type": "function",
                                                "function": {
                                                    "name": kb_tool,
                                                    "arguments": json.dumps({"query": "项目指标", "topK": 5}, ensure_ascii=False),
                                                },
                                            }
                                        ],
                                    },
                                    "finish_reason": None,
                                }
                            ],
                        },
                        {
                            "id": "c-1",
                            "object": "chat.completion.chunk",
                            "created": 1735000000,
                            "model": model_name,
                            "choices": [{"index": 0, "delta": {}, "finish_reason": "tool_calls"}],
                            "usage": {"prompt_tokens": 15, "completion_tokens": 10, "total_tokens": 25},
                        },
                    ]
                else:
                    tool_out = " | ".join(str(m.get("content") or "") for m in messages if m.get("role") == "tool")
                    chunks = [
                        {
                            "id": "c-2",
                            "object": "chat.completion.chunk",
                            "created": 1735000000,
                            "model": model_name,
                            "choices": [
                                {
                                    "index": 0,
                                    "delta": {"role": "assistant", "content": f"对照答复：{tool_out}"},
                                    "finish_reason": None,
                                }
                            ],
                        },
                        {
                            "id": "c-2",
                            "object": "chat.completion.chunk",
                            "created": 1735000000,
                            "model": model_name,
                            "choices": [{"index": 0, "delta": {}, "finish_reason": "stop"}],
                            "usage": {"prompt_tokens": 25, "completion_tokens": 15, "total_tokens": 40},
                        },
                    ]
                raw = "".join(f"data: {json.dumps(ch, ensure_ascii=False)}\n\n" for ch in chunks) + "data: [DONE]\n\n"
                raw_bytes = raw.encode("utf-8")
                self.send_response(200)
                self.send_header("Content-Type", "text/event-stream; charset=utf-8")
                self.send_header("Content-Length", str(len(raw_bytes)))
                self.send_header("Connection", "close")
                self.end_headers()
                self.wfile.write(raw_bytes)
                self.close_connection = True
                return

            if "/points/count" in self.path:
                col = self.path.split("/collections/", 1)[1].split("/points/count", 1)[0]
                col_data = state.qdrant_collections.get(col)
                if col_data is None:
                    self._json(404, {"status": {"error": "not found"}})
                    return
                must = ((body.get("filter") or {}).get("must")) or []
                expected_doc = next((m["match"]["value"] for m in must if m.get("key") == "documentId"), None)
                expected_ver = next((m["match"]["value"] for m in must if m.get("key") == "sourceVersion"), None)
                matched = 0
                for pt in col_data["points"].values():
                    pl = pt.get("payload") or {}
                    if expected_doc is not None and pl.get("documentId") != expected_doc:
                        continue
                    if expected_ver is not None and int(pl.get("sourceVersion", -1)) != int(expected_ver):
                        continue
                    matched += 1
                self._json(200, {"status": "ok", "result": {"count": matched}})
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
            r = client.get("/api/health")
            if r.status_code == 200:
                return
        except httpx.TransportError:
            pass
        sleep(0.25)
    tail = "\n".join(log_path.read_text(encoding="utf-8", errors="replace").splitlines()[-25:])
    raise RuntimeError(f"{label} 启动失败:\n{tail}")


def _wait_jobs_done(client: httpx.Client, resource_id: str, headers: dict[str, str]) -> list[dict]:
    deadline = monotonic() + 20.0
    while monotonic() < deadline:
        r = client.get("/api/jobs", params={"resourceId": resource_id, "page": 1}, headers=headers)
        assert r.status_code == 200, r.text
        items = r.json()["items"]
        if items and all(it["status"] in ("SUCCEEDED", "FAILED") for it in items):
            return items
        sleep(0.15)
    raise AssertionError(f"知识库 {resource_id} 索引超时")


def _run_simulated_suite(client: httpx.Client, state: ParityUpstreamState, mock_port: int, label: str) -> tuple[dict, dict[str, str]]:
    """在同一套合成操作序列下采集单个后端（Java 或 Python）的全部契约指纹与创建的资源 ID。"""
    state.reset_dynamic_flags()
    summary: dict[str, object] = {}

    # 1. 协议基线与 404/405 错误体契约
    h = client.get("/api/health")
    m = client.get("/api/auth/mode")
    r404 = client.get("/api/not-a-valid-endpoint-parity")
    r405 = client.delete("/api/health")
    r_maint_off = client.post("/api/auth/maintenance-login", json={"userName": "star", "password": "a" * 64})
    summary["protocol"] = {
        "healthStatus": h.status_code,
        "authMode": m.json().get("identityMode"),
        "notFound": (r404.status_code, r404.json().get("code"), bool(r404.json().get("traceId"))),
        "methodNotAllowed": (r405.status_code, r405.json().get("code"), bool(r405.json().get("traceId"))),
        "maintDisabledInSimulated": (r_maint_off.status_code, r_maint_off.json().get("code")),
    }

    # 2. 企业目录 UserHub 登录、部门同步、穿透查人与上游 503
    emp_login = client.post("/api/auth/login", json={"userName": "uh_parity", "password": "uh_parity" + "agent"})
    assert emp_login.status_code == 200, f"[{label}] 目录登录失败: {emp_login.text}"
    emp_cookie = emp_login.cookies.get("NP_SESSION")
    emp_hdr = {"Cookie": f"NP_SESSION={emp_cookie}"}
    client.cookies.clear()

    adm_login = client.post("/api/auth/login", json={"userName": "star", "password": "star" + "agent"})
    assert adm_login.status_code == 200, f"[{label}] 管理员登录失败: {adm_login.text}"
    adm_cookie = adm_login.cookies.get("NP_SESSION")
    adm_hdr = {"Cookie": f"NP_SESSION={adm_cookie}"}
    client.cookies.clear()

    # 同时核对已登录状态下访问未知路由返回 404 NOT_FOUND
    r404_authed = client.get("/api/not-a-valid-endpoint-parity", headers=adm_hdr)
    summary["protocol"]["authedNotFound"] = (
        r404_authed.status_code,
        r404_authed.json().get("code"),
        bool(r404_authed.json().get("traceId")),
    )

    sync_org = client.post("/api/identity/organizations/sync", headers=adm_hdr)
    uh_search = client.get(
        "/api/identity/users",
        params={"source": "userhub", "searchBy": "displayName", "q": "周对照", "page": 1, "pageSize": 20},
        headers=adm_hdr,
    )
    state.userhub_down = True
    uh_down_login = client.post("/api/auth/login", json={"userName": "uh_nobody", "password": "uh_nobody" + "agent"})
    uh_down_search = client.get(
        "/api/identity/users",
        params={"source": "userhub", "searchBy": "displayName", "q": "周对照", "page": 1, "pageSize": 20},
        headers=adm_hdr,
    )
    state.userhub_down = False
    summary["directory"] = {
        "empLogin": (emp_login.status_code, emp_login.json()["userId"], emp_login.json()["orgIds"]),
        "orgSyncCount": (sync_org.status_code, sync_org.json()["count"]),
        "uhSearch": (uh_search.status_code, uh_search.json()["total"], uh_search.json()["items"][0]["id"]),
        "uhDownLoginStatus": uh_down_login.status_code,
        "uhDownSearchStatus": uh_down_search.status_code,
    }

    # 3. 知识库生产索引、检索、换版、越权与撤权
    mdl = client.post(
        "/api/resources",
        headers=adm_hdr,
        json={
            "type": "MODEL",
            "name": "对照一体模型",
            "ownerOrgId": "",
            "config": {
                "baseUrl": f"http://127.0.0.1:{mock_port}/v1",
                "model": "parity-llm",
                "credentialRef": "DB:llm.apiKey",
                "capabilities": ["CHAT", "EMBEDDING"],
                "dimension": 4,
            },
        },
    )
    assert mdl.status_code == 200, f"[{label}] 创建模型失败: {mdl.text}"
    mdl_id = mdl.json()["id"]
    assert client.post(f"/api/resources/{mdl_id}/publish", headers=adm_hdr).status_code == 200

    # 为内置附件同步预建固定模型 ID（system-attachment-embedding & system-attachment-vision）的配置需要走普通目标库即可，
    # 但 Java AttachmentMigrationController.start 的 withDefaults 若未显式传 embeddingModelId/visionModelId 会找内置模型；
    # 因此我们在请求中显式传入已发布的 embeddingModelId 与 visionModelId，保证两边完全用同一合成模型对比！
    vis_mdl = client.post(
        "/api/resources",
        headers=adm_hdr,
        json={
            "type": "MODEL",
            "name": "对照视觉模型",
            "ownerOrgId": "",
            "config": {
                "baseUrl": f"http://127.0.0.1:{mock_port}/v1",
                "model": "parity-vision",
                "credentialRef": "DB:llm.apiKey",
                "capabilities": ["CHAT", "VISION"],
            },
        },
    ).json()
    assert client.post(f"/api/resources/{vis_mdl['id']}/publish", headers=adm_hdr).status_code == 200

    kb_plain = client.post(
        "/api/resources",
        headers=adm_hdr,
        json={
            "type": "KNOWLEDGE",
            "name": "对照普通知识库",
            "ownerOrgId": "",
            "config": {"embeddingModelId": mdl_id, "chunkSize": 200, "chunkOverlap": 20},
        },
    ).json()
    kb_plain_id = kb_plain["id"]
    assert client.post(f"/api/resources/{kb_plain_id}/publish", headers=adm_hdr).status_code == 200

    f1 = client.post(
        "/api/files",
        headers=adm_hdr,
        files={"file": ("rule.txt", "普通知识库v1：汇率对冲比例至少50%。".encode("utf-8"), "text/plain")},
    ).json()
    d1 = client.post(f"/api/knowledge-spaces/{kb_plain_id}/documents", headers=adm_hdr, json={"fileId": f1["id"]})
    assert d1.status_code == 200, d1.text
    doc_id = d1.json()["id"]
    _wait_jobs_done(client, kb_plain_id, adm_hdr)

    # 换版 v2
    f2 = client.post(
        "/api/files",
        headers=adm_hdr,
        files={"file": ("rule.txt", "普通知识库v2：海外并购汇率对冲比例提升至80%。".encode("utf-8"), "text/plain")},
    ).json()
    d2 = client.post(
        f"/api/knowledge-spaces/{kb_plain_id}/documents/{doc_id}/versions",
        headers=adm_hdr,
        json={"fileId": f2["id"]},
    )
    assert d2.status_code == 200, d2.text
    _wait_jobs_done(client, kb_plain_id, adm_hdr)

    # 未授权员工检索 -> 403 PERMISSION_DENIED
    unauth_s = client.post(
        f"/api/knowledge-spaces/{kb_plain_id}/search",
        headers=emp_hdr,
        json={"query": "汇率对冲", "topK": 3},
    )
    # 授权后 -> 200 命中 v2；撤权后 -> 立即 403 PERMISSION_DENIED
    bdl_plain = client.post(
        "/api/resource-bundles",
        headers=adm_hdr,
        json={"name": "普通库对照包", "description": "对照", "resourceIds": [kb_plain_id]},
    ).json()
    gr_plain = client.post(
        "/api/resource-bundle-grants",
        headers=adm_hdr,
        json={"bundleId": bdl_plain["id"], "subjectType": "USER", "subjectId": "u-parity-1", "actions": ["USE"]},
    ).json()
    auth_s = client.post(
        f"/api/knowledge-spaces/{kb_plain_id}/search",
        headers=emp_hdr,
        json={"query": "汇率对冲", "topK": 3},
    )
    assert auth_s.status_code == 200, auth_s.text
    assert client.delete(f"/api/resource-bundle-grants/{gr_plain['id']}", headers=adm_hdr).status_code == 200
    revoked_s = client.post(
        f"/api/knowledge-spaces/{kb_plain_id}/search",
        headers=emp_hdr,
        json={"query": "汇率对冲", "topK": 3},
    )
    summary["knowledge"] = {
        "unauthSearch": (unauth_s.status_code, unauth_s.json().get("code")),
        "authSearchMode": auth_s.json().get("mode"),
        "authSearchHasV2": ("80%" in auth_s.json()["items"][0]["text"]),
        "revokedSearch": (revoked_s.status_code, revoked_s.json().get("code")),
    }

    # 4. 投资项目授权、事务回滚、AGENT 顶层投射与聊天 SSE
    pol_res = client.post(
        "/api/resources",
        headers=adm_hdr,
        json={
            "type": "TOOL",
            "name": "投资项目策略对照",
            "ownerOrgId": "",
            "config": {"kind": "KNOWLEDGE_POLICY", "readOnly": True, "policyType": "INVESTMENT_PROJECT_V1"},
        },
    )
    assert pol_res.status_code == 200, f"[{label}] 创建知识策略资源失败: {pol_res.status_code} {pol_res.text}"
    pol = pol_res.json()
    pol_id = pol["id"]
    assert client.post(f"/api/resources/{pol_id}/publish", headers=adm_hdr).status_code == 200

    cand = client.get("/api/knowledge-policies/projects", params={"policyResourceId": pol_id}, headers=adm_hdr)
    assert cand.status_code == 200, f"[{label}] 项目候选失败: {cand.text}"

    # 越权创建 PRJ-GAMMA 知识库必须 403 PROJECT_PERMISSION_DENIED 且事务回滚不残留记录
    before_count = len(client.get("/api/resources", params={"type": "KNOWLEDGE"}, headers=adm_hdr).json())
    denied_kb = client.post(
        "/api/resources",
        headers=adm_hdr,
        json={
            "type": "KNOWLEDGE",
            "name": "越权伽马库",
            "ownerOrgId": "",
            "config": {
                "embeddingModelId": mdl_id,
                "policyType": "INVESTMENT_PROJECT_V1",
                "policyResourceId": pol_id,
                "projectId": "PRJ-GAMMA",
            },
        },
    )
    after_count = len(client.get("/api/resources", params={"type": "KNOWLEDGE"}, headers=adm_hdr).json())

    proj_kbs: dict[str, str] = {}
    for code, txt in (
        ("PRJ-ALPHA", "【阿尔法核心指标】阿尔法海上风电项目装机 400MW。"),
        ("PRJ-BETA", "【贝塔核心指标】贝塔抽水蓄能项目装机 1200MW。"),
    ):
        kr = client.post(
            "/api/resources",
            headers=adm_hdr,
            json={
                "type": "KNOWLEDGE",
                "name": f"{code}对照库",
                "ownerOrgId": "",
                "config": {
                    "embeddingModelId": mdl_id,
                    "policyType": "INVESTMENT_PROJECT_V1",
                    "policyResourceId": pol_id,
                    "projectId": code,
                },
            },
        )
        assert kr.status_code == 200, f"[{label}] 创建项目知识库失败: {kr.text}"
        kid = kr.json()["id"]
        assert client.post(f"/api/resources/{kid}/publish", headers=adm_hdr).status_code == 200
        proj_kbs[code] = kid
        uf = client.post(
            "/api/files",
            headers=adm_hdr,
            files={"file": (f"{code}.txt", txt.encode("utf-8"), "text/plain")},
        ).json()
        assert client.post(f"/api/knowledge-spaces/{kid}/documents", headers=adm_hdr, json={"fileId": uf["id"]}).status_code == 200
        _wait_jobs_done(client, kid, adm_hdr)

    schema_obj = {"type": "object", "properties": {"topic": {"type": "string"}}}
    ag_draft = client.post(
        "/api/resources",
        headers=adm_hdr,
        json={
            "type": "AGENT",
            "name": "投资对照智能体",
            "ownerOrgId": "",
            "bindings": [proj_kbs["PRJ-ALPHA"], proj_kbs["PRJ-BETA"]],
            "config": {
                "modelId": mdl_id,
                "systemPrompt": "你是投资助手，请调用知识检索工具。",
                "inputSchema": schema_obj,
            },
        },
    )
    assert ag_draft.status_code == 200, ag_draft.text
    ag_id = ag_draft.json()["id"]
    ag_pub = client.post(f"/api/resources/{ag_id}/publish", headers=adm_hdr)
    assert ag_pub.status_code == 200, ag_pub.text

    # 仅将 AGENT 与两个项目知识库授予员工（不把底层 MODEL 单独授给员工！）
    bdl_inv = client.post(
        "/api/resource-bundles",
        headers=adm_hdr,
        json={"name": "投资问答对照包", "description": "对照", "resourceIds": [ag_id, proj_kbs["PRJ-ALPHA"], proj_kbs["PRJ-BETA"]]},
    ).json()
    assert client.post(
        "/api/resource-bundle-grants",
        headers=adm_hdr,
        json={"bundleId": bdl_inv["id"], "subjectType": "USER", "subjectId": "u-parity-1", "actions": ["USE", "VIEW"]},
    ).status_code == 200

    sess = client.post("/api/sessions", headers=emp_hdr, json={"agentId": ag_id}).json()["id"]
    # 有权选择 PRJ-BETA
    sse_emp_hdr = {**emp_hdr, "Accept": "text/event-stream"}
    run_beta = client.post(
        f"/api/sessions/{sess}/runs",
        headers=sse_emp_hdr,
        json={
            "resourceId": ag_id,
            "input": json.dumps({"topic": "项目指标"}, ensure_ascii=False),
            "clientRequestId": "parity-req-1",
            "projectId": "PRJ-BETA",
        },
    )
    assert run_beta.status_code == 200, f"[{label}] 聊天失败: {run_beta.text}"
    frames = _parse_sse(run_beta.text)
    acc_frame = next(f for f in frames if f["type"] == "run.accepted")
    msgs = client.get(f"/api/sessions/{sess}/messages", headers=emp_hdr).json()
    assistant_reply = next(m["content"] for m in msgs if m["role"] == "assistant")

    # 同 clientRequestId 重放 vs 篡改 projectId 冲突 vs 无权 debug vs 无权项目
    replay_res = client.post(
        f"/api/sessions/{sess}/runs",
        headers=sse_emp_hdr,
        json={
            "resourceId": ag_id,
            "input": json.dumps({"topic": "项目指标"}, ensure_ascii=False),
            "clientRequestId": "parity-req-1",
            "projectId": "PRJ-BETA",
        },
    )
    conflict_res = client.post(
        f"/api/sessions/{sess}/runs",
        headers=emp_hdr,
        json={
            "resourceId": ag_id,
            "input": json.dumps({"topic": "项目指标"}, ensure_ascii=False),
            "clientRequestId": "parity-req-1",
            "projectId": "PRJ-ALPHA",
        },
    )
    debug_denied = client.post(
        f"/api/sessions/{sess}/runs",
        headers=emp_hdr,
        json={
            "resourceId": ag_id,
            "input": json.dumps({"topic": "项目指标"}, ensure_ascii=False),
            "clientRequestId": "parity-debug-denied",
            "debug": True,
        },
    )
    proj_denied = client.post(
        f"/api/sessions/{sess}/runs",
        headers=emp_hdr,
        json={
            "resourceId": ag_id,
            "input": json.dumps({"topic": "项目指标"}, ensure_ascii=False),
            "clientRequestId": "parity-gamma-denied",
            "projectId": "PRJ-GAMMA",
        },
    )

    # 动态撤权：在 GIMS 撤销 uh_parity 的 PRJ-BETA 权限
    state.gims_permissions["uh_parity"] = ["PRJ-ALPHA"]
    after_revoke_chat = client.post(
        f"/api/sessions/{sess}/runs",
        headers=emp_hdr,
        json={
            "resourceId": ag_id,
            "input": json.dumps({"topic": "项目指标"}, ensure_ascii=False),
            "clientRequestId": "parity-after-revoke",
            "projectId": "PRJ-BETA",
        },
    )
    after_revoke_search = client.post(
        f"/api/knowledge-spaces/{proj_kbs['PRJ-BETA']}/search",
        headers=emp_hdr,
        json={"query": "装机", "topK": 3},
    )

    # GIMS 故障 -> 503 PROJECT_AUTH_UNAVAILABLE
    state.gims_down = True
    outage_chat = client.post(
        f"/api/sessions/{sess}/runs",
        headers=emp_hdr,
        json={
            "resourceId": ag_id,
            "input": json.dumps({"topic": "项目指标"}, ensure_ascii=False),
            "clientRequestId": "parity-gims-outage",
            "projectId": "PRJ-ALPHA",
        },
    )
    state.gims_down = False

    summary["projectAuthAndChat"] = {
        "candidates": sorted(cand.json()["projectIds"]),
        "deniedCreate": (denied_kb.status_code, denied_kb.json().get("code"), before_count == after_count),
        "agentDraftProjection": (ag_draft.json().get("agentRole"), ag_draft.json().get("invocation")),
        "agentPubProjection": (ag_pub.json().get("agentRole"), ag_pub.json().get("invocation")),
        "sseStartEnd": (frames[0]["type"], frames[-1]["type"]),
        "acceptedProjectMatches": (
            acc_frame["payload"].get("projectId") == "PRJ-BETA",
            acc_frame["payload"].get("projectKnowledgeResourceId") == proj_kbs["PRJ-BETA"],
        ),
        "scopedRecall": ("1200MW" in assistant_reply and "400MW" not in assistant_reply),
        "replaySameRun": (_parse_sse(replay_res.text)[0]["runId"] == acc_frame["runId"]),
        "conflict": (conflict_res.status_code, conflict_res.json().get("code")),
        "debugDenied": (debug_denied.status_code, debug_denied.json().get("code")),
        "projDenied": (proj_denied.status_code, proj_denied.json().get("code")),
        "revokedChat": (after_revoke_chat.status_code, after_revoke_chat.json().get("code")),
        "revokedSearch": (after_revoke_search.status_code, after_revoke_search.json().get("code")),
        "outageChat": (outage_chat.status_code, outage_chat.json().get("code")),
    }

    # 预建 MIMS 附件目标知识库供第二阶段 disabled 模式三源附件采集对照使用
    kb_mims = client.post(
        "/api/resources",
        headers=adm_hdr,
        json={"type": "KNOWLEDGE", "name": "对照MIMS附件库", "ownerOrgId": "", "config": {"embeddingModelId": mdl_id}},
    ).json()
    assert client.post(f"/api/resources/{kb_mims['id']}/publish", headers=adm_hdr).status_code == 200

    # 5. 目录人员移除并刷新停用 -> 既有会话立即 403 USER_DISABLED；审计链完整性校验
    del state.users["u-parity-1"]
    ref = client.post("/api/identity/users/u-parity-1/refresh", headers=adm_hdr)
    me_disabled = client.get("/api/auth/me", headers=emp_hdr)
    audit_ok = client.get("/api/operations/audit-integrity", headers=adm_hdr)
    summary["disableAndAudit"] = {
        "refreshMissing": (ref.status_code, ref.json().get("code")),
        "sessionDisabled": (me_disabled.status_code, me_disabled.json().get("code")),
        "auditIntegrity": (audit_ok.status_code, audit_ok.json().get("valid")),
    }

    ids = {
        "embModelId": mdl_id,
        "visionModelId": vis_mdl["id"],
        "policyId": pol_id,
        "globalKbId": kb_plain_id,
        "alphaKbId": proj_kbs["PRJ-ALPHA"],
        "mimsKbId": kb_mims["id"],
    }
    return summary, ids


def _run_disabled_prod_suite(
    client: httpx.Client,
    state: ParityUpstreamState,
    maint_client_secret: str,
    ids: dict[str, str],
    label: str,
) -> dict:
    """在 identity-mode=disabled + prod profile 下对比应急登录、Cookie/注销及三源附件采集。"""
    state.reset_dynamic_flags()
    summary: dict[str, object] = {}

    sim_off = client.post("/api/auth/login", json={"userName": "star", "password": "star" + "agent"})
    no_https = client.post("/api/auth/maintenance-login", json={"userName": "star", "password": maint_client_secret})
    bad_pw = client.post(
        "/api/auth/maintenance-login",
        headers={"X-Forwarded-Proto": "https"},
        json={"userName": "star", "password": "f" * 64},
    )
    ok_maint = client.post(
        "/api/auth/maintenance-login",
        headers={"X-Forwarded-Proto": "https"},
        json={"userName": "star", "password": maint_client_secret},
    )
    assert ok_maint.status_code == 200, f"[{label}] 应急登录失败: {ok_maint.text}"
    raw_sc = ok_maint.headers.get("set-cookie", "").lower()
    token = ok_maint.cookies.get("NP_SESSION")
    client.cookies.clear()
    hdr = {"Cookie": f"NP_SESSION={token}"}

    # 三源附件采集：PROJECT + GLOBAL + MIMS
    mig1 = client.post(
        "/api/knowledge-attachment-migrations",
        headers=hdr,
        json={
            "kinds": ["PROJECT", "GLOBAL", "MIMS"],
            "projectCodes": ["PRJ-ALPHA"],
            "policyResourceId": ids["policyId"],
            "embeddingModelId": ids["embModelId"],
            "visionModelId": ids["visionModelId"],
        },
    )
    assert mig1.status_code == 200, f"[{label}] 附件采集失败: {mig1.text}"
    b1 = mig1.json()
    assert not b1.get("failures"), f"[{label}] 附件采集出现失败项: {b1}"
    target_by_kind = {it["kind"]: it["resourceId"] for it in b1["items"]}
    assert set(target_by_kind.keys()) == {"PROJECT", "GLOBAL", "MIMS"}, f"[{label}] 未覆盖全部三类来源: {b1}"
    for target_kb in target_by_kind.values():
        _wait_jobs_done(client, target_kb, hdr)

    s_alpha = client.post(f"/api/knowledge-spaces/{target_by_kind['PROJECT']}/search", headers=hdr, json={"query": "海上风电装机", "topK": 3})
    s_glob = client.post(f"/api/knowledge-spaces/{target_by_kind['GLOBAL']}/search", headers=hdr, json={"query": "汇率对冲比例", "topK": 3})
    s_mims = client.post(f"/api/knowledge-spaces/{target_by_kind['MIMS']}/search", headers=hdr, json={"query": "汽轮机探伤", "topK": 3})

    proj_file_id = next(it["fileId"] for it in b1["items"] if it["kind"] == "PROJECT")
    dl = client.get(f"/api/files/{proj_file_id}/download", headers=hdr)
    assert dl.status_code == 200, dl.text

    # 核对每个目标知识库在重复采集前后：文档数不变、版本号不变、索引任务数不增加（真正数据库级幂等）
    docs_before = {
        k: [(d["id"], d["sourceVersion"], d["jobId"]) for d in client.get(f"/api/knowledge-spaces/{rid}/documents", headers=hdr).json()]
        for k, rid in target_by_kind.items()
    }

    # 重复采集幂等
    mig2 = client.post(
        "/api/knowledge-attachment-migrations",
        headers=hdr,
        json={
            "kinds": ["PROJECT", "GLOBAL", "MIMS"],
            "projectCodes": ["PRJ-ALPHA"],
            "policyResourceId": ids["policyId"],
            "embeddingModelId": ids["embModelId"],
            "visionModelId": ids["visionModelId"],
        },
    )
    assert mig2.status_code == 200, mig2.text
    b2 = mig2.json()
    docs_after = {
        k: [(d["id"], d["sourceVersion"], d["jobId"]) for d in client.get(f"/api/knowledge-spaces/{rid}/documents", headers=hdr).json()]
        for k, rid in target_by_kind.items()
    }

    # 注销后会话立即失效
    lo = client.post("/api/auth/logout", headers=hdr)
    me_after = client.get("/api/auth/me", headers=hdr)

    summary["maintenanceLogin"] = {
        "simDisabled": (sim_off.status_code, sim_off.json().get("code")),
        "httpsRequired": (no_https.status_code, no_https.json().get("code")),
        "badCredentials": (bad_pw.status_code, bad_pw.json().get("code")),
        "cacheControl": ok_maint.headers.get("cache-control"),
        "cookieFlags": ("httponly" in raw_sc, "secure" in raw_sc, "samesite=lax" in raw_sc, "max-age=3600" in raw_sc),
        "logoutStatus": lo.status_code,
        "afterLogoutMe": (me_after.status_code, me_after.json().get("code")),
    }
    summary["attachmentMigration"] = {
        "counts": b1["counts"],
        "failures": b1["failures"],
        "searchHits": (
            "400MW" in s_alpha.json()["items"][0]["text"],
            any("70%" in it["text"] for it in s_glob.json()["items"]),
            "无裂纹" in s_mims.json()["items"][0]["text"],
        ),
        "downloadedBytesSha256": sha256(dl.content).hexdigest(),
        "repeatNoNewDocOrJob": (docs_before == docs_after and all(len(v) >= 1 for v in docs_after.values())),
        "repeatFailuresEmpty": (len(b2.get("failures") or []) == 0),
    }
    return summary


def main_verify() -> None:
    assert JAVA_BIN.exists(), f"未找到 Java 21: {JAVA_BIN}"
    assert JAVA_JAR.exists(), f"未找到 Java 基线 JAR: {JAVA_JAR}"
    jar_sha256 = sha256(JAVA_JAR.read_bytes()).hexdigest().upper()
    print(f"JAVA_BASELINE_JAR={JAVA_JAR} SIZE={JAVA_JAR.stat().st_size} SHA256={jar_sha256}")

    uh_token = "uh-parity-" + secrets.token_hex(8)
    llm_key = "sk-parity-" + secrets.token_hex(8)
    enc_key = base64.b64encode(secrets.token_bytes(32)).decode("ascii")
    maint_client_secret = sha256(b"parity-emergency-2026").hexdigest()
    maint_stored_digest = sha256(maint_client_secret.encode("ascii")).hexdigest()

    state = ParityUpstreamState(userhub_token=uh_token, gims_ak="ak-parity", llm_key=llm_key)
    upstream = start_parity_upstream(state)
    mock_port = upstream.server_address[1]

    try:
        with TemporaryDirectory(prefix="np-jp-parity-") as tmp:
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
                    conn.exec_driver_sql("CREATE DATABASE java_parity")
                    conn.exec_driver_sql("CREATE DATABASE python_parity")

                cipher = CredentialCipher(enc_key)
                enc_uh = cipher.encrypt("userhub.token", uh_token)
                enc_llm = cipher.encrypt("llm.apiKey", llm_key)
                for db_name in ("java_parity", "python_parity"):
                    eng = create_engine(
                        URL.create("postgresql+psycopg", username="fixture", password=pw, host="127.0.0.1", port=pg_port, database=db_name)
                    )
                    try:
                        with eng.connect().execution_options(isolation_level="AUTOCOMMIT") as conn:
                            conn.exec_driver_sql("CREATE SCHEMA newplatform")
                            for sql_name in (
                                "newplatform_ddl.sql",
                                "017_http_request_capability.sql",
                                "018_conversational_http_request.sql",
                                "newplatform_runtime_dml.sql",
                            ):
                                conn.exec_driver_sql((ROOT / "db" / sql_name).read_text(encoding="utf-8"))
                        with eng.begin() as db:
                            db.execute(
                                text(
                                    "INSERT INTO newplatform.platform_credential (name, encrypted_value, created_at, updated_at) "
                                    "VALUES ('userhub.token', :uh, now(), now()), ('llm.apiKey', :llm, now(), now())"
                                ),
                                {"uh": enc_uh, "llm": enc_llm},
                            )
                    finally:
                        eng.dispose()

                def _build_cfg(db_name: str, identity_mode: str, att_ids: dict[str, str] | None = None) -> Path:
                    payload = {
                        "spring": {
                            "datasource": {
                                "url": f"jdbc:postgresql://127.0.0.1:{pg_port}/{db_name}?currentSchema=newplatform",
                                "username": "fixture",
                                "password": pw,
                            }
                        },
                        "platform": {
                            "runtime-directory": str(root / f"rt-{db_name}-{identity_mode}"),
                            "identity-mode": identity_mode,
                            "credentials": {"encryption-key": enc_key},
                            "files": {"backend": "database"},
                            "userhub": {
                                "base-url": f"http://127.0.0.1:{mock_port}",
                                "authentication": "bearer",
                                "credential-ref": "DB:userhub.token",
                            },
                            "maintenance-login": {
                                "password-sha256": maint_stored_digest,
                            },
                            "investment-permission": {"enum-item": "0", "project-code-type": 1},
                            "mims": {"base-url": f"http://127.0.0.1:{mock_port}"},
                            "knowledge": {
                                "vector": {"type": "QDRANT", "url": f"http://127.0.0.1:{mock_port}"},
                            },
                        },
                        "agent": {
                            "external-api": {
                                "base-url": f"http://127.0.0.1:{mock_port}",
                                "ak": "ak-parity",
                                "sk": "sk-parity-secret",
                            }
                        },
                    }
                    if att_ids:
                        payload["platform"]["knowledge"]["attachment-automation"] = {
                            "enabled": True,
                            "policy-resource-id": att_ids["policyId"],
                            "global-resource-id": att_ids["globalKbId"],
                            "mims-resource-id": att_ids["mimsKbId"],
                            "project-resource-ids": {"PRJ-ALPHA": att_ids["alphaKbId"]},
                        }
                    p = root / f"cfg-{db_name}-{identity_mode}.yml"
                    p.write_text(json.dumps(payload, ensure_ascii=False), encoding="utf-8")
                    return p

                base_env = {k: os.environ[k] for k in ("PATH", "SystemRoot", "WINDIR", "TEMP", "TMP") if k in os.environ}

                # ---------------- 阶段 1：simulated 模式下 Java 21 vs Python 标准启动对照 ----------------
                java_sim_cfg = _build_cfg("java_parity", "simulated")
                java_port = free_port()
                java_cmd = [
                    str(JAVA_BIN),
                    "-jar",
                    str(JAVA_JAR),
                    "--spring.profiles.active=local",
                    "--spring.config.location=" + java_sim_cfg.as_uri(),
                    "--server.address=127.0.0.1",
                    "--server.port=" + str(java_port),
                ]
                with _managed_proc(java_cmd, root, root / "java-sim.log", base_env) as jp, httpx.Client(
                    base_url=f"http://127.0.0.1:{java_port}", timeout=30.0, trust_env=False
                ) as jc:
                    _wait_ready(jc, jp, root / "java-sim.log", "Java(simulated)")
                    try:
                        java_sim_summary, java_ids = _run_simulated_suite(jc, state, mock_port, "Java")
                    except Exception:
                        print("=== JAVA-SIM LOG TAIL ===")
                        print("\n".join((root / "java-sim.log").read_text(encoding="utf-8", errors="replace").splitlines()[-45:]))
                        raise

                py_sim_cfg = _build_cfg("python_parity", "simulated")
                py_port = free_port()
                py_env = {
                    **base_env,
                    "NEWPLATFORM_PROFILE": "local",
                    "NEWPLATFORM_CONFIG_FILE": str(py_sim_cfg),
                    "NEWPLATFORM_MODEL_ALLOWED_ORIGINS": f"http://127.0.0.1:{mock_port}",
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
                ]
                with _managed_proc(py_cmd, ROOT / "server-python", root / "py-sim.log", py_env) as pp, httpx.Client(
                    base_url=f"http://127.0.0.1:{py_port}", timeout=30.0, trust_env=False
                ) as pc:
                    _wait_ready(pc, pp, root / "py-sim.log", "Python(simulated)")
                    py_sim_summary, py_ids = _run_simulated_suite(pc, state, mock_port, "Python")

                for section in ("protocol", "directory", "knowledge", "projectAuthAndChat", "disableAndAudit"):
                    assert java_sim_summary[section] == py_sim_summary[section], (
                        f"阶段1 [{section}] Java 与 Python 行为不一致!\n"
                        f"  Java  : {java_sim_summary[section]}\n"
                        f"  Python: {py_sim_summary[section]}"
                    )
                    print(f"PASS: Java/Python parity [{section}] -> {py_sim_summary[section]}")

                # ---------------- 阶段 2：disabled + prod 模式下应急登录与三源附件采集对照 ----------------
                java_prod_cfg = _build_cfg("java_parity", "disabled", java_ids)
                java_port2 = free_port()
                java_cmd2 = [
                    str(JAVA_BIN),
                    "-jar",
                    str(JAVA_JAR),
                    "--spring.profiles.active=prod",
                    "--spring.config.location=" + java_prod_cfg.as_uri(),
                    "--server.address=127.0.0.1",
                    "--server.port=" + str(java_port2),
                ]
                with _managed_proc(java_cmd2, root, root / "java-prod.log", base_env) as jp2, httpx.Client(
                    base_url=f"http://127.0.0.1:{java_port2}", timeout=30.0, trust_env=False
                ) as jc2:
                    _wait_ready(jc2, jp2, root / "java-prod.log", "Java(prod)")
                    try:
                        java_prod_summary = _run_disabled_prod_suite(jc2, state, maint_client_secret, java_ids, "Java-Prod")
                    except Exception:
                        print("=== JAVA-PROD LOG TAIL ===")
                        print("\n".join((root / "java-prod.log").read_text(encoding="utf-8", errors="replace").splitlines()[-45:]))
                        raise

                py_prod_cfg = _build_cfg("python_parity", "disabled", py_ids)
                py_port2 = free_port()
                py_env2 = {
                    **base_env,
                    "NEWPLATFORM_PROFILE": "prod",
                    "NEWPLATFORM_CONFIG_FILE": str(py_prod_cfg),
                    "NEWPLATFORM_MODEL_ALLOWED_ORIGINS": f"http://127.0.0.1:{mock_port}",
                }
                py_cmd2 = [
                    sys.executable,
                    "-m",
                    "uvicorn",
                    "main:create_app",
                    "--factory",
                    "--host",
                    "127.0.0.1",
                    "--port",
                    str(py_port2),
                ]
                with _managed_proc(py_cmd2, ROOT / "server-python", root / "py-prod.log", py_env2) as pp2, httpx.Client(
                    base_url=f"http://127.0.0.1:{py_port2}", timeout=30.0, trust_env=False
                ) as pc2:
                    _wait_ready(pc2, pp2, root / "py-prod.log", "Python(prod)")
                    py_prod_summary = _run_disabled_prod_suite(pc2, state, maint_client_secret, py_ids, "Python-Prod")

                for section in ("maintenanceLogin", "attachmentMigration"):
                    assert java_prod_summary[section] == py_prod_summary[section], (
                        f"阶段2 [{section}] Java 与 Python 行为不一致!\n"
                        f"  Java  : {java_prod_summary[section]}\n"
                        f"  Python: {py_prod_summary[section]}"
                    )
                    print(f"PASS: Java/Python parity [{section}] -> {py_prod_summary[section]}")

                print("ALL_JAVA_PYTHON_PRODUCTION_PARITY_CHECKS_PASSED=7")
            finally:
                admin_eng.dispose()
                subprocess.run([str(PG_BIN / "pg_ctl"), "-D", str(pgdata), "-m", "fast", "stop"], stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, check=False)
    finally:
        upstream.shutdown()
        upstream.server_close()


if __name__ == "__main__":
    main_verify()
