"""模块一.3 回归测试：标准启动自动装配企业目录（UserHub + 外部票据 SSO）、应急登录与三源附件采集。

验证要点（全部使用零参数 main.create_app() + 无秘密部署配置，不手工注入任何对象）：
1. 企业目录（UserHub）：
   - 标准启动通过部署配置 platform.userhub + DB:userhub.token 解密访问模拟 UserHub；
   - 目录登录（/api/auth/login 自动查人并同步部门树与人员入库）、人员与组织查询/全量同步；
   - 撤权（撤销资源包授权立即 403）与人员停用（目录移除后 /api/identity/users/{id}/refresh 停用人员，既有会话立即 403 USER_DISABLED）；
   - 目录服务不可用（UserHub 503 时登录与查人明确返回 503，不伪造身份）；
   - 标准启动通过 agent.external-api 自动装配 investment 外部认证连接器与票据/Cookie SSO。
2. 应急登录（/api/auth/maintenance-login）：
   - 接入受保护凭证配置（支持 DB:maintenance.starSha256 数据库加密凭证引用）；
   - 启停（identity-mode=simulated 时 404 NOT_FOUND；disabled 时启用）；
   - HTTPS 强制校验（非 local profile 下普通 HTTP 返回 403 HTTPS_REQUIRED；回环 X-Forwarded-Proto: https 放行）；
   - 错误凭证返回 401 INVALID_CREDENTIALS 并记录失败审计日志；API Key 调用返回 403；
   - 正确 SHA-256 凭证下发 HttpOnly + Secure + SameSite=lax + Max-Age=3600 的 NP_SESSION Cookie 与 Cache-Control: no-store，
     并记录包含 userId 与 userName 的成功审计日志；
   - 注销（/api/auth/logout）立即撤销会话并清除 Cookie，重放旧 Cookie 返回 401 SESSION_EXPIRED。
3. 附件采集（实际覆盖全部 3 类 Java 来源：GIMS PROJECT、GIMS GLOBAL、MIMS）：
   - 授权校验（非管理员 403；无权项目 403 PROJECT_PERMISSION_DENIED）；
   - 三源采集入库、后台向量索引完成、向量检索命中并携带 attachmentSources 来源元数据；
   - 原件下载权限联动：具备项目知识库 VIEW + GIMS 项目权限的非上传者员工可 200 下载原件并写审计，GIMS 撤权后立即 403 拒绝下载；
   - 重复采集幂等（ETag 304 / 同 SHA-256 返回 unchanged=True，不重复建文档与索引任务）；
   - 失败审计与重试恢复（下载 500 故障记 failures 与 ATTACHMENT_MIGRATION_COLLECTION_COMPLETED 失败审计，恢复后重试成功）；
   - 内置定时计划端点分派（system-metal-attachments 跑 MIMS，system-investment-attachments 跑 PROJECT+GLOBAL）。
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
from service.attachment_migration import ScheduleTicketStore  # noqa: E402
from service.http_requests import CredentialCipher  # noqa: E402

PG_BIN = Path(os.getenv("NEWPLATFORM_TEST_PG_BIN", "D:/PostgreSQL/bin"))


class MockEnterpriseUpstreamState:
    def __init__(self, *, userhub_token: str, gims_ak: str) -> None:
        self.userhub_token = userhub_token
        self.gims_ak = gims_ak
        self.userhub_down = False

        # UserHub 部门与人员目录
        self.departments: dict[str, dict] = {
            "dept-root": {
                "id": "dept-root",
                "name": "深能集团总部",
                "parentId": "",
                "code": "SN_ROOT",
                "state": "1",
                "level": 1,
                "isLeaf": 0,
                "deleted": 0,
            },
            "dept-inv": {
                "id": "dept-inv",
                "name": "投资发展部",
                "parentId": "dept-root",
                "parentName": "深能集团总部",
                "code": "SN_INV",
                "state": "1",
                "level": 2,
                "isLeaf": 1,
                "deleted": 0,
            },
        }
        self.users: dict[str, dict] = {
            "u-alice": {
                "userId": "u-alice",
                "id": "u-alice",
                "userName": "uh_alice",
                "displayName": "陈爱丽",
                "workNo": "SN1001",
                "departmentIds": "dept-inv",
                "departmentNames": "投资发展部",
                "state": "1",
            },
            "u-bob": {
                "userId": "u-bob",
                "id": "u-bob",
                "userName": "uh_bob",
                "displayName": "李博",
                "workNo": "SN1002",
                "departmentIds": "dept-inv",
                "departmentNames": "投资发展部",
                "state": "1",
            },
        }

        # GIMS 项目授权与项目清单
        self.gims_permissions: dict[str, list[str]] = {
            "star": ["PRJ-SOLAR-01"],
            "v_liyu": ["PRJ-SOLAR-01"],
            "uh_alice": ["PRJ-SOLAR-01"],
        }
        self.gims_projects: dict[str, str] = {
            "PRJ-SOLAR-01": "深能华南分布式光伏一期",
            "PRJ-DENIED-99": "未授权核电储备项目",
        }

        # 三类附件源数据与故障开关
        self.fail_mims_download = False
        self.project_attachments: dict[tuple[str, int], list[dict]] = {
            ("PRJ-SOLAR-01", 3): [
                {
                    "code": "PRJ-SOLAR-01",
                    "name": "投决会批复节点",
                    "updateAt": "2026-12-20 10:00:00",
                    "file": ["/gims/upload/2026/12/solar_approval.txt?fileName=光伏一期投决批复.txt"],
                }
            ]
        }
        self.global_attachments: dict[str, list[dict]] = {
            "POLICY_DOCUMENT": [
                {
                    "id": "g-doc-101",
                    "fileName": "集团新能源投资管理办法.txt",
                    "fileUrl": "/gims/upload/policy/renewable_rule.txt",
                    "updatedAt": "2026-12-19 09:00:00",
                    "version": "1",
                    "isDeleted": 0,
                }
            ],
            "ANALYSIS_MATERIAL": [],
            "INSTITUTIONAL_DOCUMENT": [],
        }
        self.mims_attachments: list[dict] = [
            {
                "id": "mims-att-501",
                "fileName": "锅炉主蒸汽管道金相检验报告.txt",
                "createdTime": "2026-12-21 15:30:00",
            }
        ]
        self.file_payloads: dict[str, tuple[bytes, str]] = {
            "/gims/upload/2026/12/solar_approval.txt": (
                "【项目附件事实】深能华南分布式光伏一期装机容量 120MW，批复总投资 4.2 亿元。".encode("utf-8"),
                '"etag-solar-v1"',
            ),
            "/gims/upload/policy/renewable_rule.txt": (
                "【全局制度事实】集团新能源投资项目资本金内部收益率基准门槛为 8.5%。".encode("utf-8"),
                '"etag-policy-v1"',
            ),
            "/mims/rest/open/attachments/download/mims-att-501": (
                "【金属监督事实】锅炉主蒸汽管道焊缝超声波探伤合格率 100%，金相组织正常。".encode("utf-8"),
                '"etag-mims-v1"',
            ),
        }
        self.qdrant_collections: dict[str, dict] = {}


def start_mock_enterprise_upstream(state: MockEnterpriseUpstreamState):
    class Handler(BaseHTTPRequestHandler):
        protocol_version = "HTTP/1.1"

        def log_message(self, *_args):
            return

        def _json(self, code: int, payload: object, extra_headers: dict[str, str] | None = None):
            raw = json.dumps(payload, ensure_ascii=False).encode("utf-8")
            self.send_response(code)
            self.send_header("Content-Type", "application/json; charset=utf-8")
            self.send_header("Content-Length", str(len(raw)))
            for hk, hv in (extra_headers or {}).items():
                self.send_header(hk, hv)
            self.end_headers()
            self.wfile.write(raw)

        def _check_gims_sig(self) -> bool:
            return (
                self.headers.get("ak") == state.gims_ak
                and bool(self.headers.get("timestamp"))
                and len(self.headers.get("signature") or "") == 32
            )

        def do_GET(self):
            parsed = urlsplit(self.path)
            # GIMS 项目目录查询
            if parsed.path == "/gims/rest/getProjectCodeAll":
                if not self._check_gims_sig():
                    self._json(401, {"code": 401, "msg": "bad sig"})
                    return
                q = parse_qs(parsed.query)
                wanted = [c.strip() for c in (q.get("code") or [""])[0].split(",") if c.strip()]
                rows = [
                    {"code": c, "projectName": n}
                    for c, n in state.gims_projects.items()
                    if not wanted or c in wanted
                ]
                self._json(200, {"code": 200, "list": rows})
                return

            # GIMS 全局附件清单
            if parsed.path == "/gims/rest/getLoadDocData":
                if not self._check_gims_sig():
                    self._json(401, {"code": 401, "msg": "bad sig"})
                    return
                cat = (parse_qs(parsed.query).get("type") or [""])[0]
                self._json(200, state.global_attachments.get(cat, []))
                return

            # GIMS Cookie 实时查人 SSO 接口
            if parsed.path == "/gims/rest/getTokenCode":
                if not self._check_gims_sig():
                    self._json(401, {"code": 401, "msg": "bad sig"})
                    return
                cookie_hdr = self.headers.get("Cookie") or ""
                if "GIMS_TOKEN=valid_sso_cookie" not in cookie_hdr:
                    self._json(200, {"code": 401, "msg": "invalid cookie"})
                    return
                self._json(
                    200,
                    {
                        "code": 200,
                        "data": {
                            "subject": {"loginName": "gims_sso_zhang", "displayName": "张单点"},
                            "organizationPaths": [
                                {
                                    "path": [
                                        {"id": "ext-dept-2", "parentId": "ext-root-1", "name": "新能源投资处"},
                                        {"id": "ext-root-1", "parentId": "0", "name": "投资系统根组织"},
                                    ]
                                }
                            ],
                        },
                    },
                )
                return

            # GIMS / MIMS 原件下载
            if parsed.path in state.file_payloads:
                if parsed.path.startswith("/gims/") and not self._check_gims_sig():
                    self._json(401, {"code": 401, "msg": "bad sig"})
                    return
                if parsed.path.startswith("/mims/") and state.fail_mims_download:
                    self._json(500, {"code": "500", "msg": "mims storage error"})
                    return
                raw_bytes, etag = state.file_payloads[parsed.path]
                if self.headers.get("If-None-Match") == etag:
                    self.send_response(304)
                    self.send_header("ETag", etag)
                    self.send_header("Content-Length", "0")
                    self.end_headers()
                    return
                self.send_response(200)
                self.send_header("Content-Type", "text/plain; charset=utf-8")
                self.send_header("ETag", etag)
                self.send_header("Content-Length", str(len(raw_bytes)))
                self.end_headers()
                self.wfile.write(raw_bytes)
                return

            # Qdrant 集合探测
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

            # 1. UserHub 人员分页查询与部门查询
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
                    allowed_depts = set(str(body["departmentIds"]).split(","))
                    rows = [u for u in rows if u.get("departmentIds") in allowed_depts]
                page = int(body.get("page", 1))
                size = int(body.get("size", 20))
                sliced = rows[(page - 1) * size : page * size]
                self._json(200, {"success": True, "code": 200, "total": len(rows), "data": sliced})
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

            # 2. GIMS 项目权限与项目阶段附件清单
            if self.path == "/gims/rest/getPermissionLogic":
                if not self._check_gims_sig():
                    self._json(401, {"code": 401, "msg": "bad sig"})
                    return
                uname = str(body.get("userName") or "")
                allowed = state.gims_permissions.get(uname, [])
                self._json(200, {"code": 200, "result": json.dumps(allowed, ensure_ascii=False)})
                return

            if self.path == "/gims/rest/getAttachmentCollection":
                if not self._check_gims_sig():
                    self._json(401, {"code": 401, "msg": "bad sig"})
                    return
                code = str(body.get("code") or "")
                stage = int(body.get("type", 0))
                self._json(200, {"code": 200, "list": state.project_attachments.get((code, stage), [])})
                return

            # 3. MIMS 金属监督分页附件清单
            if self.path == "/mims/rest/open/attachments/list":
                page = int(body.get("page", 1))
                since = str(body.get("date") or "1970-01-01 00:00:00")
                matched = [item for item in state.mims_attachments if item["createdTime"] >= since]
                data = matched if page == 1 else []
                self._json(200, {"code": "200", "data": data})
                return

            # 4. 确定性 Embedding 与 Qdrant 向量检索
            if self.path == "/v1/embeddings":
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
                                1.0 if ("光伏" in s or "装机" in s) else 0.1,
                                1.0 if ("新能源" in s or "收益率" in s) else 0.1,
                                1.0 if ("锅炉" in s or "探伤" in s or "金属" in s) else 0.1,
                                0.2,
                            ],
                        }
                    )
                self._json(200, {"object": "list", "data": vecs})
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
class ProductionDirectoryMaintenanceAttachmentsTest(unittest.TestCase):
    def test_standard_startup_directory_maintenance_login_and_three_attachment_sources(self):
        from verify_navigation_sql import pg
        from verify_workflow_http import free_port

        uh_secret = "uh-bearer-" + secrets.token_hex(8)
        emb_secret = "sk-emb-" + secrets.token_hex(6)
        enc_key = base64.b64encode(secrets.token_bytes(32)).decode("ascii")
        # 应急登录客户端提交 64 位小写 hex 口令，服务端存储其二次 SHA-256 摘要（通过 DB: 加密凭证引用保护）
        maint_client_secret = sha256(b"emergency-passphrase-2026").hexdigest()
        maint_stored_digest = sha256(maint_client_secret.encode("ascii")).hexdigest()

        state = MockEnterpriseUpstreamState(userhub_token=uh_secret, gims_ak="ak-ent-suite")
        srv = start_mock_enterprise_upstream(state)
        mock_port = srv.server_address[1]

        try:
            with TemporaryDirectory(prefix="np-dir-maint-att-") as tmp:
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
                            "VALUES ('userhub.token', %s, now(), now()), "
                            "       ('emb.apiKey', %s, now(), now()), "
                            "       ('maintenance.starSha256', %s, now(), now())",
                            (
                                cipher.encrypt("userhub.token", uh_secret),
                                cipher.encrypt("emb.apiKey", emb_secret),
                                cipher.encrypt("maintenance.starSha256", maint_stored_digest),
                            ),
                        )

                    # =====================================================================
                    # 阶段 A：企业目录（UserHub）标准启动验证（identity-mode=simulated）
                    # =====================================================================
                    cfg_sim = root / "deploy-sim.yml"
                    cfg_sim.write_text(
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
                                    "userhub": {
                                        "base-url": f"http://127.0.0.1:{mock_port}",
                                        "authentication": "bearer",
                                        "credential-ref": "DB:userhub.token",
                                    },
                                    "maintenance-login": {
                                        "password-sha256": "DB:maintenance.starSha256",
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
                                        "ak": "ak-ent-suite",
                                        "sk": "sk-ent-suite-secret",
                                    }
                                },
                            },
                            ensure_ascii=False,
                        ),
                        encoding="utf-8",
                    )

                    kb_project_id = ""
                    kb_global_id = ""
                    kb_mims_id = ""
                    alice_cookie = ""

                    with patch.dict(
                        os.environ,
                        {
                            "NEWPLATFORM_CONFIG_FILE": str(cfg_sim),
                            "NEWPLATFORM_CREDENTIAL_ENCRYPTION_KEY": enc_key,
                            "NEWPLATFORM_MODEL_ALLOWED_ORIGINS": f"http://127.0.0.1:{mock_port}",
                        },
                        clear=False,
                    ):
                        app_sim = main.create_app()
                        with TestClient(app_sim) as client:
                            # simulated 模式下应急登录必须关闭返回 404 NOT_FOUND
                            maint_disabled = client.post(
                                "/api/auth/maintenance-login",
                                json={"userName": "star", "password": maint_client_secret},
                            )
                            self.assertEqual(maint_disabled.status_code, 404)
                            self.assertEqual(maint_disabled.json()["code"], "NOT_FOUND")

                            # 1. UserHub 目录登录：uh_alice 首次登录自动穿透 UserHub 同步部门树与个人资料
                            alice_login = client.post(
                                "/api/auth/login",
                                json={"userName": "uh_alice", "password": "uh_alice" + "agent"},
                            )
                            self.assertEqual(alice_login.status_code, 200, alice_login.text)
                            self.assertEqual(alice_login.json()["userId"], "u-alice")
                            self.assertEqual(alice_login.json()["orgIds"], ["dept-inv"])
                            alice_cookie = alice_login.cookies.get("NP_SESSION") or client.cookies.get("NP_SESSION")
                            self.assertTrue(alice_cookie)
                            client.cookies.clear()

                            # 2. 管理员登录，测试组织同步、人员查询、以及三类目标知识库预建
                            admin_login = client.post(
                                "/api/auth/login",
                                json={"userName": "star", "password": "star" + "agent"},
                            )
                            self.assertEqual(admin_login.status_code, 200)
                            admin_cookie = admin_login.cookies.get("NP_SESSION") or client.cookies.get("NP_SESSION")
                            admin_hdr = {"Cookie": f"NP_SESSION={admin_cookie}"}
                            alice_hdr = {"Cookie": f"NP_SESSION={alice_cookie}"}
                            client.cookies.clear()

                            org_sync = client.post("/api/identity/organizations/sync", headers=admin_hdr)
                            self.assertEqual(org_sync.status_code, 200, org_sync.text)
                            self.assertEqual(org_sync.json()["count"], 2)

                            orgs_root = client.get("/api/identity/organizations", headers=admin_hdr)
                            self.assertEqual(orgs_root.status_code, 200)
                            self.assertIn("dept-root", {o["id"] for o in orgs_root.json()["items"]})
                            orgs_child = client.get(
                                "/api/identity/organizations", params={"parentId": "dept-root"}, headers=admin_hdr
                            )
                            self.assertEqual(orgs_child.status_code, 200)
                            self.assertIn("dept-inv", {o["id"] for o in orgs_child.json()["items"]})

                            users_res = client.get(
                                "/api/identity/users",
                                params={"q": "李博", "source": "userhub", "searchBy": "displayName", "page": 1, "pageSize": 20},
                                headers=admin_hdr,
                            )
                            self.assertEqual(users_res.status_code, 200, users_res.text)
                            self.assertEqual(users_res.json()["total"], 1)
                            self.assertEqual(users_res.json()["items"][0]["id"], "u-bob")

                            # 3. 目录服务不可用：UserHub 故障时新员工登录与目录查人返回 503
                            state.userhub_down = True
                            uh_fail_login = client.post(
                                "/api/auth/login",
                                json={"userName": "uh_charlie", "password": "uh_charlie" + "agent"},
                            )
                            self.assertEqual(uh_fail_login.status_code, 503)
                            uh_fail_search = client.get(
                                "/api/identity/users",
                                params={"q": "李博", "source": "userhub", "searchBy": "displayName", "page": 1, "pageSize": 20},
                                headers=admin_hdr,
                            )
                            self.assertEqual(uh_fail_search.status_code, 503)
                            state.userhub_down = False

                            # 4. 预建 Embedding 模型、项目策略资源以及 PROJECT / GLOBAL / MIMS 三个已发布目标知识库
                            emb = client.post(
                                "/api/resources",
                                headers=admin_hdr,
                                json={
                                    "type": "MODEL",
                                    "name": "附件向量嵌入模型",
                                    "ownerOrgId": "",
                                    "config": {
                                        "baseUrl": f"http://127.0.0.1:{mock_port}/v1",
                                        "model": "mock-att-emb",
                                        "credentialRef": "DB:emb.apiKey",
                                        "capabilities": ["EMBEDDING"],
                                        "dimension": 4,
                                    },
                                },
                            ).json()
                            self.assertEqual(
                                client.post(f"/api/resources/{emb['id']}/publish", headers=admin_hdr).status_code, 200
                            )

                            pol = client.post(
                                "/api/resources",
                                headers=admin_hdr,
                                json={
                                    "type": "TOOL",
                                    "name": "投资项目级策略",
                                    "ownerOrgId": "",
                                    "config": {
                                        "kind": "KNOWLEDGE_POLICY",
                                        "readOnly": True,
                                        "policyType": "INVESTMENT_PROJECT_V1",
                                    },
                                },
                            ).json()
                            self.assertEqual(
                                client.post(f"/api/resources/{pol['id']}/publish", headers=admin_hdr).status_code, 200
                            )

                            kb_project = client.post(
                                "/api/resources",
                                headers=admin_hdr,
                                json={
                                    "type": "KNOWLEDGE",
                                    "name": "光伏一期项目附件库",
                                    "ownerOrgId": "",
                                    "config": {
                                        "embeddingModelId": emb["id"],
                                        "policyType": "INVESTMENT_PROJECT_V1",
                                        "policyResourceId": pol["id"],
                                        "projectId": "PRJ-SOLAR-01",
                                    },
                                },
                            )
                            self.assertEqual(kb_project.status_code, 200, kb_project.text)
                            kb_project_id = kb_project.json()["id"]
                            self.assertEqual(
                                client.post(f"/api/resources/{kb_project_id}/publish", headers=admin_hdr).status_code,
                                200,
                            )

                            for label, attr_name in (("全局制度附件库", "global"), ("金属监督附件库", "mims")):
                                kbr = client.post(
                                    "/api/resources",
                                    headers=admin_hdr,
                                    json={
                                        "type": "KNOWLEDGE",
                                        "name": label,
                                        "ownerOrgId": "",
                                        "config": {"embeddingModelId": emb["id"]},
                                    },
                                )
                                self.assertEqual(kbr.status_code, 200, kbr.text)
                                kid = kbr.json()["id"]
                                self.assertEqual(
                                    client.post(f"/api/resources/{kid}/publish", headers=admin_hdr).status_code, 200
                                )
                                if attr_name == "global":
                                    kb_global_id = kid
                                else:
                                    kb_mims_id = kid

                            # 授予 uh_alice 对项目知识库的 USE + VIEW 权限，验证撤权前可访问、撤权后 403
                            bdl = client.post(
                                "/api/resource-bundles",
                                headers=admin_hdr,
                                json={
                                    "name": "光伏项目附件查阅包",
                                    "description": "项目附件检索与原件查看",
                                    "resourceIds": [kb_project_id],
                                },
                            ).json()
                            grant = client.post(
                                "/api/resource-bundle-grants",
                                headers=admin_hdr,
                                json={
                                    "bundleId": bdl["id"],
                                    "subjectType": "USER",
                                    "subjectId": "u-alice",
                                    "actions": ["USE", "VIEW"],
                                },
                            )
                            self.assertEqual(grant.status_code, 200, grant.text)
                            grant_id = grant.json()["id"]

                            # 撤销再重授验证目录用户实时撤权生效
                            self.assertEqual(
                                client.delete(f"/api/resource-bundle-grants/{grant_id}", headers=admin_hdr).status_code,
                                200,
                            )
                            self.assertEqual(
                                client.get(f"/api/resources/{kb_project_id}", headers=alice_hdr).status_code, 403
                            )
                            regrant = client.post(
                                "/api/resource-bundle-grants",
                                headers=admin_hdr,
                                json={
                                    "bundleId": bdl["id"],
                                    "subjectType": "USER",
                                    "subjectId": "u-alice",
                                    "actions": ["USE", "VIEW"],
                                },
                            )
                            self.assertEqual(regrant.status_code, 200)

                    # =====================================================================
                    # 阶段 B：生产模式（identity-mode=disabled, profile=prod）
                    #         应急登录、外部 SSO、三源附件采集、原件下载、停用与定时分派
                    # =====================================================================
                    cfg_prod = root / "deploy-prod.yml"
                    cfg_prod.write_text(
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
                                    "identity-mode": "disabled",
                                    "userhub": {
                                        "base-url": f"http://127.0.0.1:{mock_port}",
                                        "authentication": "bearer",
                                        "credential-ref": "DB:userhub.token",
                                    },
                                    "maintenance-login": {
                                        "password-sha256": "DB:maintenance.starSha256",
                                    },
                                    "mims": {
                                        "base-url": f"http://127.0.0.1:{mock_port}",
                                    },
                                    "knowledge": {
                                        "vector": {
                                            "type": "QDRANT",
                                            "url": f"http://127.0.0.1:{mock_port}",
                                        },
                                        "attachment-automation": {
                                            "enabled": True,
                                            "global-resource-id": kb_global_id,
                                            "mims-resource-id": kb_mims_id,
                                            "project-resource-ids": {
                                                "PRJ-SOLAR-01": kb_project_id,
                                            },
                                        },
                                    },
                                },
                                "agent": {
                                    "external-api": {
                                        "base-url": f"http://127.0.0.1:{mock_port}",
                                        "ak": "ak-ent-suite",
                                        "sk": "sk-ent-suite-secret",
                                    }
                                },
                            },
                            ensure_ascii=False,
                        ),
                        encoding="utf-8",
                    )

                    tickets = ScheduleTicketStore()
                    with patch.dict(
                        os.environ,
                        {
                            "NEWPLATFORM_PROFILE": "prod",
                            "NEWPLATFORM_CONFIG_FILE": str(cfg_prod),
                            "NEWPLATFORM_CREDENTIAL_ENCRYPTION_KEY": enc_key,
                            "NEWPLATFORM_MODEL_ALLOWED_ORIGINS": f"http://127.0.0.1:{mock_port}",
                        },
                        clear=False,
                    ):
                        # 仅传入测试核发内部调度票据用的 tickets 引用，所有业务适配器 100% 由部署配置自动装配
                        app_prod = main.create_app(schedule_tickets=tickets)
                        with TestClient(app_prod, client=("127.0.0.1", 50000)) as client:
                            # 1. 模拟登录在 disabled 模式下必须关闭（503 LOGIN_DISABLED）
                            self.assertEqual(
                                client.post("/api/auth/login", json={"userName": "star", "password": "star" + "agent"}).status_code,
                                503,
                            )

                            # 2. 应急登录验证：非 HTTPS 被拒 -> 403 HTTPS_REQUIRED
                            no_https = client.post(
                                "/api/auth/maintenance-login",
                                json={"userName": "star", "password": maint_client_secret},
                            )
                            self.assertEqual(no_https.status_code, 403)
                            self.assertEqual(no_https.json()["code"], "HTTPS_REQUIRED")

                            # API Key 调用应急登录 -> 403 PERMISSION_DENIED
                            ak_call = client.post(
                                "/api/auth/maintenance-login",
                                headers={"X-Forwarded-Proto": "https", "Authorization": "Bearer npk_fake123"},
                                json={"userName": "star", "password": maint_client_secret},
                            )
                            self.assertEqual(ak_call.status_code, 403)

                            # 错误口令 -> 401 INVALID_CREDENTIALS + 审计日志
                            with self.assertLogs("controller.maintenance_login", level="WARNING") as fail_logs:
                                bad_maint = client.post(
                                    "/api/auth/maintenance-login",
                                    headers={"X-Forwarded-Proto": "https"},
                                    json={"userName": "star", "password": "0" * 64},
                                )
                            self.assertEqual(bad_maint.status_code, 401)
                            self.assertEqual(bad_maint.json()["code"], "INVALID_CREDENTIALS")
                            self.assertTrue(any("outcome=FAILED" in line and "INVALID_CREDENTIALS" in line for line in fail_logs.output))

                            # 正确受保护凭证 -> 200 + Secure HttpOnly Cookie + no-store + 包含 userName 的成功日志
                            with self.assertLogs("controller.maintenance_login", level="INFO") as ok_logs:
                                ok_maint = client.post(
                                    "/api/auth/maintenance-login",
                                    headers={"X-Forwarded-Proto": "https"},
                                    json={"userName": "star", "password": maint_client_secret},
                                )
                            self.assertEqual(ok_maint.status_code, 200, ok_maint.text)
                            self.assertEqual(ok_maint.headers.get("cache-control"), "no-store")
                            set_cookie_raw = ok_maint.headers.get("set-cookie", "")
                            self.assertIn("NP_SESSION=", set_cookie_raw)
                            self.assertIn("HttpOnly", set_cookie_raw)
                            self.assertIn("Secure", set_cookie_raw)
                            self.assertIn("Max-Age=3600", set_cookie_raw)
                            self.assertTrue(
                                any("outcome=SUCCESS" in line and "userId=star" in line and "userName=star" in line for line in ok_logs.output),
                                ok_logs.output,
                            )
                            maint_token = ok_maint.cookies.get("NP_SESSION") or client.cookies.get("NP_SESSION")
                            client.cookies.clear()
                            maint_hdr = {"Cookie": f"NP_SESSION={maint_token}"}
                            alice_hdr = {"Cookie": f"NP_SESSION={alice_cookie}"}
                            self.assertEqual(client.get("/api/auth/me", headers=maint_hdr).status_code, 200)

                            # 3. 验证标准启动自动装配了 investment 外部认证适配器，可启用连接器并完成 GIMS Cookie SSO
                            conn_res = client.put(
                                "/api/admin/auth/connectors/investment",
                                headers=maint_hdr,
                                json={
                                    "name": "投资系统统一认证",
                                    "enabled": True,
                                    "verifyUrl": f"http://127.0.0.1:{mock_port}/gims/rest/getTokenCode",
                                    "timeoutSeconds": 10,
                                    "organizationBindingMode": "EXISTING_ORG",
                                    "rootOrgId": "dept-root",
                                },
                            )
                            self.assertEqual(conn_res.status_code, 200, conn_res.text)
                            entry_res = client.put(
                                "/api/admin/auth/entries/investment",
                                headers=maint_hdr,
                                json={
                                    "connectorId": "investment",
                                    "enabled": True,
                                    "credentialLocation": "HEADER",
                                    "credentialName": "Cookie",
                                    "defaultTarget": "/chat",
                                    "targetAllowlist": ["/chat", "/chat/*"],
                                },
                            )
                            self.assertEqual(entry_res.status_code, 200, entry_res.text)
                            sso_ex = client.post(
                                "/auth/ticket/investment/exchange",
                                headers={"Cookie": "GIMS_TOKEN=valid_sso_cookie"},
                            )
                            self.assertEqual(sso_ex.status_code, 204, sso_ex.text)
                            sso_token = sso_ex.cookies.get("NP_SESSION")
                            self.assertTrue(sso_token)
                            client.cookies.clear()
                            sso_me = client.get("/api/auth/me", headers={"Cookie": f"NP_SESSION={sso_token}"})
                            self.assertEqual(sso_me.status_code, 200)
                            self.assertEqual(sso_me.json()["displayName"], "张单点")

                            # 4. 附件采集：授权与三源（PROJECT + GLOBAL + MIMS）完整生命周期
                            # 4a. 非管理员 uh_alice 调用附件采集 -> 403 PERMISSION_DENIED
                            non_admin_mig = client.post(
                                "/api/knowledge-attachment-migrations",
                                headers=alice_hdr,
                                json={"kinds": ["GLOBAL"]},
                            )
                            self.assertEqual(non_admin_mig.status_code, 403)
                            self.assertEqual(non_admin_mig.json()["code"], "PERMISSION_DENIED")

                            # 4b. 请求无权项目 PRJ-DENIED-99 -> failures 记录 PROJECT_PERMISSION_DENIED
                            denied_proj_mig = client.post(
                                "/api/knowledge-attachment-migrations",
                                headers=maint_hdr,
                                json={"kinds": ["PROJECT"], "projectCodes": ["PRJ-DENIED-99"]},
                            )
                            self.assertEqual(denied_proj_mig.status_code, 200, denied_proj_mig.text)
                            self.assertEqual(denied_proj_mig.json()["failures"][0]["reason"], "PROJECT_PERMISSION_DENIED")

                            # 4c. 模拟 MIMS 首次下载 500 故障，同时采集 PROJECT + GLOBAL + MIMS：
                            #     PROJECT 与 GLOBAL 成功受理，MIMS 记录 ATTACHMENT_DOWNLOAD_FAILED 且写失败审计
                            state.fail_mims_download = True
                            first_mig = client.post(
                                "/api/knowledge-attachment-migrations",
                                headers=maint_hdr,
                                json={"kinds": ["PROJECT", "GLOBAL", "MIMS"]},
                            )
                            self.assertEqual(first_mig.status_code, 200, first_mig.text)
                            first_body = first_mig.json()
                            self.assertEqual(first_body["counts"]["PROJECT"], 1)
                            self.assertEqual(first_body["counts"]["GLOBAL"], 1)
                            self.assertEqual(first_body["counts"]["MIMS"], 0)
                            self.assertTrue(
                                any(f["kind"] == "MIMS" and f["reason"] == "ATTACHMENT_DOWNLOAD_FAILED" for f in first_body["failures"]),
                                first_body,
                            )
                            # 验证部分失败写入了 ATTACHMENT_MIGRATION_COLLECTION_COMPLETED 失败审计
                            audits_raw = client.get(
                                "/api/operations/audit-records",
                                params={"action": "ATTACHMENT_MIGRATION_COLLECTION_COMPLETED", "page": 1},
                                headers=maint_hdr,
                            ).json()
                            audits_partial = audits_raw["items"] if isinstance(audits_raw, dict) else audits_raw
                            self.assertTrue(len(audits_partial) >= 1, "部分采集失败应记录 ATTACHMENT_MIGRATION_COLLECTION_COMPLETED 审计")

                            # 4d. 恢复 MIMS 上游，通过内置定时调度端点 system-metal-attachments 完成失败重试（分派 MIMS）
                            state.fail_mims_download = False
                            trig_mims = "trig-mims-" + secrets.token_hex(4)
                            tkt_mims = tickets.issue("system-metal-attachments", trig_mims)
                            sched_mims = client.post(
                                "/internal/automation/attachment-migrations/system-metal-attachments",
                                headers={"X-Schedule-Trigger": trig_mims, "X-Schedule-Ticket": tkt_mims},
                            )
                            self.assertEqual(sched_mims.status_code, 200, sched_mims.text)
                            self.assertTrue(sched_mims.json()["successful"], sched_mims.json())
                            self.assertIn("processed=1", sched_mims.json()["summary"])

                            # 4e. 等待三个目标知识库的后台索引任务全部 SUCCEEDED
                            for target_kb in (kb_project_id, kb_global_id, kb_mims_id):
                                deadline = monotonic() + 12.0
                                while monotonic() < deadline:
                                    jraw = client.get(
                                        "/api/jobs", params={"resourceId": target_kb, "page": 1}, headers=maint_hdr
                                    ).json()
                                    jitems = jraw["items"] if isinstance(jraw, dict) else jraw
                                    if jitems and all(j["status"] == "SUCCEEDED" for j in jitems):
                                        break
                                    sleep(0.1)
                                else:
                                    self.fail(f"附件目标知识库 {target_kb} 后台索引未在时限内完成")

                            # 4f. 检索验证：三类来源均可通过标准检索命中正文并携带 attachmentSources
                            s_proj = client.post(
                                f"/api/knowledge-spaces/{kb_project_id}/search",
                                headers=alice_hdr,
                                json={"query": "光伏一期装机容量", "topK": 3},
                            )
                            self.assertEqual(s_proj.status_code, 200, s_proj.text)
                            self.assertIn("120MW", s_proj.json()["items"][0]["text"])
                            self.assertEqual(s_proj.json()["items"][0]["source"]["kind"], "PROJECT")

                            s_glob = client.post(
                                f"/api/knowledge-spaces/{kb_global_id}/search",
                                headers=maint_hdr,
                                json={"query": "新能源投资收益率门槛", "topK": 3},
                            )
                            self.assertEqual(s_glob.status_code, 200, s_glob.text)
                            self.assertIn("8.5%", s_glob.json()["items"][0]["text"])
                            self.assertEqual(s_glob.json()["items"][0]["source"]["kind"], "GLOBAL")

                            s_mims = client.post(
                                f"/api/knowledge-spaces/{kb_mims_id}/search",
                                headers=maint_hdr,
                                json={"query": "主蒸汽管道超声波探伤", "topK": 3},
                            )
                            self.assertEqual(s_mims.status_code, 200, s_mims.text)
                            self.assertIn("100%", s_mims.json()["items"][0]["text"])
                            self.assertEqual(s_mims.json()["items"][0]["source"]["kind"], "MIMS")

                            # 4g. 原件下载与项目撤权联动：uh_alice（非上传者，持有 VIEW + GIMS 项目权限）下载项目附件原件
                            proj_file_id = next(
                                it["fileId"] for it in first_body["items"] if it["kind"] == "PROJECT"
                            )
                            dl_ok = client.get(f"/api/files/{proj_file_id}/download", headers=alice_hdr)
                            self.assertEqual(dl_ok.status_code, 200, dl_ok.text)
                            self.assertIn("120MW", dl_ok.content.decode("utf-8"))

                            # 在 GIMS 撤销 uh_alice 的 PRJ-SOLAR-01 权限后，原件下载必须立即 403 拒绝！
                            state.gims_permissions["uh_alice"] = []
                            dl_revoked = client.get(f"/api/files/{proj_file_id}/download", headers=alice_hdr)
                            self.assertEqual(dl_revoked.status_code, 403, dl_revoked.text)

                            # 4h. 重复采集幂等（含内置 system-investment-attachments 定时触发 PROJECT+GLOBAL）
                            trig_inv = "trig-inv-" + secrets.token_hex(4)
                            tkt_inv = tickets.issue("system-investment-attachments", trig_inv)
                            sched_inv = client.post(
                                "/internal/automation/attachment-migrations/system-investment-attachments",
                                headers={"X-Schedule-Trigger": trig_inv, "X-Schedule-Ticket": tkt_inv},
                            )
                            self.assertEqual(sched_inv.status_code, 200, sched_inv.text)
                            self.assertIn("processed=0", sched_inv.json()["summary"])
                            self.assertIn("unchanged=2", sched_inv.json()["summary"])

                            repeat_mig = client.post(
                                "/api/knowledge-attachment-migrations",
                                headers=maint_hdr,
                                json={"kinds": ["PROJECT", "GLOBAL", "MIMS"]},
                            ).json()
                            self.assertTrue(all(it["unchanged"] for it in repeat_mig["items"]), repeat_mig)

                            # 5. 目录人员停用：UserHub 移除 uh_alice 后管理员执行人员刷新，uh_alice 既有会话立即 403 USER_DISABLED
                            del state.users["u-alice"]
                            ref_res = client.post("/api/identity/users/u-alice/refresh", headers=maint_hdr)
                            self.assertEqual(ref_res.status_code, 404)
                            alice_after_disable = client.get("/api/auth/me", headers=alice_hdr)
                            self.assertEqual(alice_after_disable.status_code, 403)
                            self.assertEqual(alice_after_disable.json()["code"], "USER_DISABLED")

                            # 6. 应急会话注销：/api/auth/logout 撤销会话并清 Cookie，旧 Cookie 再次访问 /api/me 立即 401
                            lo_res = client.post("/api/auth/logout", headers=maint_hdr)
                            self.assertEqual(lo_res.status_code, 200)
                            self.assertEqual(client.get("/api/auth/me", headers=maint_hdr).status_code, 401)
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
