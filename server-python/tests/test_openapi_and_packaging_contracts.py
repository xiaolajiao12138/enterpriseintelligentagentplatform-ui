"""模块二（4 & 5）回归测试：OpenAPI Operation ID 全局唯一性、外部票据 GET/POST 路由回归与 Vue 发布 ZIP 部署契约。"""

from __future__ import annotations

from datetime import datetime, timedelta, timezone
from pathlib import Path
import struct
import unittest
from unittest.mock import patch
import warnings
import zipfile

from fastapi.testclient import TestClient
from sqlalchemy import create_engine, text

import main

ROOT = Path(__file__).resolve().parents[2]


def _read_raw_zip_entry_names(zip_path: Path) -> list[str]:
    """直接从 ZIP 中央目录（Central Directory）读取原始字节文件名，不做平台分隔符转换。"""
    raw = zip_path.read_bytes()
    eocd_pos = raw.rfind(b"PK\x05\x06")
    if eocd_pos < 0:
        raise AssertionError("无效 ZIP：未找到 EOCD 签名")
    total_entries, _cd_size, cd_offset = struct.unpack_from("<HII", raw, eocd_pos + 10)
    names: list[str] = []
    pos = cd_offset
    for _ in range(total_entries):
        if raw[pos : pos + 4] != b"PK\x01\x02":
            raise AssertionError("无效 ZIP：中央目录头签名不匹配")
        name_len, extra_len, comment_len = struct.unpack_from("<HHH", raw, pos + 28)
        name_bytes = raw[pos + 46 : pos + 46 + name_len]
        names.append(name_bytes.decode("utf-8"))
        pos += 46 + name_len + extra_len + comment_len
    return names


class OpenApiAndPackagingContractsTest(unittest.TestCase):
    def test_openapi_operation_ids_are_globally_unique_and_external_ticket_get_post_regress(self):
        engine = create_engine("sqlite://")
        with patch("main.local_database", return_value=(engine, "newplatform", "disabled")):
            app = main.create_app(text_model=None, index_worker=None, search_index=None)

        with warnings.catch_warnings(record=True) as caught_warnings:
            warnings.simplefilter("always")
            spec = app.openapi()

        dup_warnings = [w for w in caught_warnings if "Duplicate Operation ID" in str(w.message)]
        self.assertEqual(dup_warnings, [], f"OpenAPI 生成出现重复 Operation ID 警告: {dup_warnings}")

        seen_ids: dict[str, tuple[str, str]] = {}
        duplicates: list[tuple[str, str, str, tuple[str, str]]] = []
        http_methods = {"get", "post", "put", "delete", "patch", "options", "head"}
        for path, ops in (spec.get("paths") or {}).items():
            for method, meta in (ops or {}).items():
                if method.lower() not in http_methods or not isinstance(meta, dict):
                    continue
                op_id = meta.get("operationId")
                self.assertTrue(isinstance(op_id, str) and op_id.strip(), f"{method.upper()} {path} 缺少 operationId")
                if op_id in seen_ids:
                    duplicates.append((op_id, method.upper(), path, seen_ids[op_id]))
                else:
                    seen_ids[op_id] = (method.upper(), path)

        self.assertEqual(duplicates, [], f"发现重复的 OpenAPI operationId: {duplicates}")
        ticket_ops = spec["paths"]["/auth/ticket/{entry}"]
        self.assertEqual(ticket_ops["get"]["operationId"], "getExternalLoginTicket")
        self.assertEqual(ticket_ops["post"]["operationId"], "postExternalLoginTicket")
        self.assertNotEqual(ticket_ops["get"]["operationId"], ticket_ops["post"]["operationId"])

    def test_external_ticket_get_and_post_routes_request_and_response_contracts(self):
        """在真实隔离 PostgreSQL 上回归外部票据 GET（QUERY）与 POST（JSON/FORM）原路由、状态码、Cookie 与方法校验。"""
        import os
        import secrets
        import subprocess
        import sys
        from tempfile import TemporaryDirectory

        pg_bin = Path(os.getenv("NEWPLATFORM_TEST_PG_BIN", "D:/PostgreSQL/bin"))
        if not ((pg_bin / "initdb.exe").exists() or (pg_bin / "initdb").exists()):
            self.skipTest("需要本地 PostgreSQL 二进制")

        if str(ROOT / "scripts/verification") not in sys.path:
            sys.path.insert(0, str(ROOT / "scripts/verification"))
        from sqlalchemy.engine import URL
        from verify_navigation_sql import pg
        from verify_workflow_http import free_port

        with TemporaryDirectory(prefix="np-openapi-ticket-") as tmp:
            root = Path(tmp).resolve()
            if sys.platform == "win32":
                subprocess.run(["icacls", str(root), "/grant", "Everyone:(OI)(CI)F", "/Q"], check=True, capture_output=True)
            data = root / "pgdata"
            pw = secrets.token_urlsafe(16)
            pwfile = root / "pw"
            pwfile.write_text(pw + "\n", encoding="ascii")
            try:
                pg(pg_bin, "initdb", "-D", data, "--username=fixture", "--auth=scram-sha-256", "--encoding=UTF8", "--no-locale", "--pwfile=" + str(pwfile))
            finally:
                pwfile.unlink(missing_ok=True)
            pg_port = free_port()
            subprocess.run(
                [str(pg_bin / "pg_ctl"), "-D", str(data), "-l", str(root / "pg.log"), "-o", f"-h 127.0.0.1 -p {pg_port} -c unix_socket_directories=", "start"],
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
                    for name in ("newplatform_ddl.sql", "newplatform_runtime_dml.sql"):
                        conn.exec_driver_sql((ROOT / "db" / name).read_text(encoding="utf-8"))

                with eng.begin() as db:
                    db.execute(
                        text(
                            "INSERT INTO newplatform.iam_org (id, name, org_type, directory_source, enabled, directory_present, synced_at, created_at, updated_at) "
                            "VALUES ('root-sso', '单点测试根组织', 'COMPANY', 'USERHUB', TRUE, TRUE, now(), now(), now())"
                        )
                    )
                    db.execute(
                        text(
                            "INSERT INTO newplatform.auth_connector (id, code, name, verify_url, timeout_seconds, organization_binding_mode, root_org_id, enabled, created_at, updated_at) "
                            "VALUES ('investment', 'investment', '投资认证', 'https://sso.example/verify', 10, 'EXISTING_ORG', 'root-sso', TRUE, now(), now())"
                        )
                    )
                    db.execute(
                        text(
                            "INSERT INTO newplatform.auth_entry (id, connector_id, enabled, credential_location, credential_name, default_target, target_allowlist_json, created_at, updated_at) "
                            "VALUES ('entry-get', 'investment', TRUE, 'QUERY', 'ticket', '/chat', '[\"/chat\"]', now(), now()), "
                            "       ('entry-post', 'investment', TRUE, 'JSON', 'ticket', '/chat', '[\"/chat\"]', now(), now())"
                        )
                    )

                def _mock_adapter(_cfg, _req_id, tkt):
                    now = datetime.now(timezone.utc)
                    return {
                        "schemaVersion": "1",
                        "valid": True,
                        "subject": {
                            "id": "u-" + tkt,
                            "loginName": "login_" + tkt,
                            "displayName": "员工_" + tkt,
                            "enabled": True,
                        },
                        "verifiedAt": now.isoformat(),
                        "expiresAt": (now + timedelta(minutes=5)).isoformat(),
                        "organizationPaths": [
                            {
                                "primary": True,
                                "currentOrgId": "ext-1",
                                "path": [{"id": "ext-1", "parentId": "0", "name": "外部根", "enabled": True}],
                            }
                        ],
                    }

                with patch("main.local_database", return_value=(eng, "newplatform", "disabled")):
                    app = main.create_app(
                        external_adapters={"investment": _mock_adapter},
                        text_model=None,
                        index_worker=None,
                        search_index=None,
                    )
                    with TestClient(app) as client:
                        # 1) GET /auth/ticket/entry-get?ticket=t1 -> 303 重定向 + NP_SESSION Cookie
                        r_get = client.get("/auth/ticket/entry-get?ticket=t1", follow_redirects=False)
                        self.assertEqual(r_get.status_code, 303, r_get.text)
                        self.assertEqual(r_get.headers["location"], "/chat")
                        self.assertIn("NP_SESSION=", r_get.headers.get("set-cookie", ""))
                        self.assertEqual(r_get.headers.get("cache-control"), "no-store")
                        client.cookies.clear()

                        # 2) 对 JSON 票据入口发 GET -> 405 AUTH_METHOD_INVALID
                        r_wrong_method = client.get("/auth/ticket/entry-post", follow_redirects=False)
                        self.assertEqual(r_wrong_method.status_code, 405)
                        self.assertEqual(r_wrong_method.json()["code"], "AUTH_METHOD_INVALID")

                        # 3) POST /auth/ticket/entry-post (JSON body) -> 303 重定向 + NP_SESSION Cookie
                        r_post = client.post("/auth/ticket/entry-post", json={"ticket": "t2"}, follow_redirects=False)
                        self.assertEqual(r_post.status_code, 303, r_post.text)
                        self.assertEqual(r_post.headers["location"], "/chat")
                        self.assertIn("NP_SESSION=", r_post.headers.get("set-cookie", ""))
                        client.cookies.clear()

                        # 4) OpenAPI JSON HTTP 访问
                        r_openapi = client.get("/openapi.json")
                        self.assertEqual(r_openapi.status_code, 200)
            finally:
                eng.dispose()
                subprocess.run([str(pg_bin / "pg_ctl"), "-D", str(data), "-m", "fast", "stop"], stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, check=False)

    def test_vue_release_dist_zip_uses_posix_forward_slashes_and_dist_root_directory(self):
        """验证正式构建生成的 web/dist.zip 符合跨平台部署契约（顶层 dist/、无 Windows 反斜杠、含 index.html 与 assets/）。"""
        zip_path = ROOT / "web" / "dist.zip"
        self.assertTrue(zip_path.exists(), f"未找到前端发布归档: {zip_path}")
        raw_names = _read_raw_zip_entry_names(zip_path)
        self.assertGreater(len(raw_names), 10, "dist.zip 条目数异常过少")
        backslash_entries = [name for name in raw_names if "\\" in name]
        self.assertEqual(
            backslash_entries,
            [],
            f"dist.zip 含有 Windows 反斜杠路径（在 Linux 解压会破坏目录结构）: {backslash_entries[:5]}",
        )
        non_dist_entries = [name for name in raw_names if not name.startswith("dist/")]
        self.assertEqual(non_dist_entries, [], f"dist.zip 存在非 dist/ 顶层条目: {non_dist_entries[:5]}")
        self.assertIn("dist/index.html", raw_names)
        self.assertTrue(any(name.startswith("dist/assets/") and name.endswith(".js") for name in raw_names))
        self.assertTrue(any(name.startswith("dist/assets/") and name.endswith(".css") for name in raw_names))
        with zipfile.ZipFile(zip_path, "r") as zf:
            self.assertIsNone(zf.testzip(), "dist.zip CRC32 完整性校验失败")

    def test_agent_invocation_projection_and_global_protocol_error_envelope(self):
        """对齐 ResourceService.java AGENT 顶层 invocation/agentRole 投射与 ApiErrorHandler.java 协议错误体。"""
        import os
        import secrets
        import subprocess
        import sys
        from tempfile import TemporaryDirectory

        pg_bin = Path(os.getenv("NEWPLATFORM_TEST_PG_BIN", "D:/PostgreSQL/bin"))
        if not ((pg_bin / "initdb.exe").exists() or (pg_bin / "initdb").exists()):
            self.skipTest("需要本地 PostgreSQL 二进制")

        if str(ROOT / "scripts/verification") not in sys.path:
            sys.path.insert(0, str(ROOT / "scripts/verification"))
        from sqlalchemy.engine import URL
        from verify_navigation_sql import pg
        from verify_workflow_http import free_port

        with TemporaryDirectory(prefix="np-agent-proj-") as tmp:
            root = Path(tmp).resolve()
            if sys.platform == "win32":
                subprocess.run(["icacls", str(root), "/grant", "Everyone:(OI)(CI)F", "/Q"], check=True, capture_output=True)
            data = root / "pgdata"
            pw = secrets.token_urlsafe(16)
            pwfile = root / "pw"
            pwfile.write_text(pw + "\n", encoding="ascii")
            try:
                pg(pg_bin, "initdb", "-D", data, "--username=fixture", "--auth=scram-sha-256", "--encoding=UTF8", "--no-locale", "--pwfile=" + str(pwfile))
            finally:
                pwfile.unlink(missing_ok=True)
            pg_port = free_port()
            subprocess.run(
                [str(pg_bin / "pg_ctl"), "-D", str(data), "-l", str(root / "pg.log"), "-o", f"-h 127.0.0.1 -p {pg_port} -c unix_socket_directories=", "start"],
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
                    for name in ("newplatform_ddl.sql", "newplatform_runtime_dml.sql"):
                        conn.exec_driver_sql((ROOT / "db" / name).read_text(encoding="utf-8"))

                with patch("main.local_database", return_value=(eng, "newplatform", "simulated")):
                    app = main.create_app(text_model=None, index_worker=None, search_index=None)
                    with TestClient(app) as client:
                        # 1) 未登录访问未知 /api/* 路径先返回 401 UNAUTHENTICATED（对齐 Java AuthenticationFilter），
                        #    公开路径非法方法返回 405 METHOD_NOT_ALLOWED，登录后访问未知路径返回 404 NOT_FOUND
                        r401 = client.get("/api/non-existent-contract-probe")
                        self.assertEqual(r401.status_code, 401)
                        self.assertEqual(r401.json().get("code"), "UNAUTHENTICATED", r401.text)
                        self.assertTrue(r401.json().get("traceId"))

                        r405 = client.delete("/api/health")
                        self.assertEqual(r405.status_code, 405)
                        self.assertEqual(r405.json().get("code"), "METHOD_NOT_ALLOWED", r405.text)
                        self.assertTrue(r405.json().get("traceId"))

                        # 2) AGENT 草稿与发布后顶层 agentRole / invocation 投射 + 登录后 404 标准包络
                        self.assertEqual(
                            client.post("/api/auth/login", json={"userName": "star", "password": "star" + "agent"}).status_code,
                            200,
                        )
                        r404 = client.get("/api/non-existent-contract-probe")
                        self.assertEqual(r404.status_code, 404)
                        self.assertEqual(r404.json().get("code"), "NOT_FOUND", r404.text)
                        self.assertTrue(r404.json().get("traceId"))
                        mdl = client.post(
                            "/api/resources",
                            json={
                                "type": "MODEL",
                                "name": "投射验证模型",
                                "ownerOrgId": "",
                                "config": {"baseUrl": "http://127.0.0.1:9/v1", "model": "m", "capabilities": ["CHAT"]},
                            },
                        ).json()
                        self.assertEqual(client.post(f"/api/resources/{mdl['id']}/publish").status_code, 200)

                        input_schema = {
                            "type": "object",
                            "required": ["projectName"],
                            "properties": {"projectName": {"type": "string"}},
                        }
                        ag_draft = client.post(
                            "/api/resources",
                            json={
                                "type": "AGENT",
                                "name": "结构化入参智能体",
                                "ownerOrgId": "",
                                "config": {
                                    "modelId": mdl["id"],
                                    "systemPrompt": "你好",
                                    "inputSchema": input_schema,
                                },
                            },
                        )
                        self.assertEqual(ag_draft.status_code, 200, ag_draft.text)
                        draft_json = ag_draft.json()
                        self.assertEqual(draft_json.get("agentRole"), "MAIN")
                        self.assertEqual(draft_json.get("invocation"), {"inputSchema": {}, "publishedVersion": 0})

                        ag_pub = client.post(f"/api/resources/{draft_json['id']}/publish")
                        self.assertEqual(ag_pub.status_code, 200, ag_pub.text)
                        pub_json = ag_pub.json()
                        self.assertEqual(pub_json.get("agentRole"), "MAIN")
                        self.assertEqual(
                            pub_json.get("invocation"),
                            {"inputSchema": input_schema, "publishedVersion": 1},
                        )
            finally:
                eng.dispose()
                subprocess.run([str(pg_bin / "pg_ctl"), "-D", str(data), "-m", "fast", "stop"], stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, check=False)


if __name__ == "__main__":
    unittest.main()
