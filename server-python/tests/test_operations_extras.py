"""运营用量/审计/个人配额汇总/硬配额管理 5 条接口单元测试。

覆盖：
- GET  /api/operations/usage
- GET  /api/operations/audits
- GET  /api/me/usage
- GET  /api/operations/quotas
- POST /api/operations/quotas
"""

from __future__ import annotations

from datetime import datetime, timedelta, timezone
import json
import unittest
from unittest.mock import patch

from fastapi import APIRouter, FastAPI, Request
from fastapi.responses import JSONResponse
from fastapi.testclient import TestClient
from sqlalchemy import create_engine, event, text
from sqlalchemy.pool import StaticPool

from controller.operations_extras import mount_operations_extras
from service.local_session import SessionError


def _create_memory_ops_engine():
    engine = create_engine(
        "sqlite://",
        connect_args={"check_same_thread": False},
        poolclass=StaticPool,
    )

    @event.listens_for(engine, "connect")
    def _on_connect(dbapi_conn, _record):
        dbapi_conn.execute("ATTACH DATABASE ':memory:' AS newplatform")
        dbapi_conn.create_function(
            "CONCAT_WS",
            -1,
            lambda sep, *vals: sep.join(str(v) for v in vals if v is not None),
        )

    with engine.begin() as db:
        db.execute(
            text(
                """
                CREATE TABLE newplatform.iam_org (
                  id TEXT PRIMARY KEY,
                  parent_id TEXT,
                  enabled BOOLEAN DEFAULT 1,
                  status_cd TEXT DEFAULT 'VALID'
                )
                """
            )
        )
        db.execute(
            text(
                """
                CREATE TABLE newplatform.iam_user_org (
                  user_id TEXT NOT NULL,
                  org_id TEXT NOT NULL,
                  ordinal INTEGER DEFAULT 0,
                  status_cd TEXT DEFAULT 'VALID',
                  PRIMARY KEY (user_id, org_id)
                )
                """
            )
        )
        db.execute(
            text(
                """
                CREATE TABLE newplatform.meter_model_call (
                  id TEXT PRIMARY KEY,
                  call_id TEXT,
                  principal_id TEXT NOT NULL,
                  run_id TEXT,
                  execution_ref TEXT,
                  api_key_id TEXT,
                  request_id TEXT,
                  model_resource_id TEXT,
                  model_revision_id TEXT,
                  model_version INTEGER,
                  model_name TEXT,
                  provider_model TEXT,
                  capability TEXT,
                  price_version TEXT,
                  accounting_status TEXT NOT NULL,
                  outcome TEXT,
                  started_at TIMESTAMP,
                  finished_at TIMESTAMP,
                  duration_ms INTEGER,
                  input_tokens INTEGER,
                  output_tokens INTEGER,
                  total_tokens INTEGER,
                  reserved_tokens INTEGER DEFAULT 0,
                  input_upper_bound INTEGER,
                  output_upper_bound INTEGER,
                  token_bound_verified BOOLEAN DEFAULT 0,
                  token_enforcement TEXT,
                  raw_usage TEXT,
                  error_code TEXT,
                  row_version INTEGER DEFAULT 1,
                  status_cd TEXT DEFAULT 'VALID',
                  created_at TIMESTAMP,
                  updated_at TIMESTAMP
                )
                """
            )
        )
        db.execute(
            text(
                """
                CREATE TABLE newplatform.meter_call_org (
                  call_id TEXT NOT NULL,
                  org_id TEXT NOT NULL,
                  ordinal INTEGER DEFAULT 0,
                  status_cd TEXT DEFAULT 'VALID',
                  PRIMARY KEY (call_id, org_id)
                )
                """
            )
        )
        db.execute(
            text(
                """
                CREATE TABLE newplatform.meter_quota_rule (
                  id TEXT PRIMARY KEY,
                  created_by TEXT,
                  subject_type TEXT NOT NULL,
                  subject_principal_id TEXT,
                  subject_org_id TEXT,
                  org_scope TEXT NOT NULL,
                  period_code TEXT NOT NULL,
                  model_resource_id TEXT,
                  capability TEXT,
                  max_calls INTEGER,
                  max_concurrent INTEGER,
                  max_tokens INTEGER,
                  enabled BOOLEAN NOT NULL,
                  enforcement TEXT NOT NULL,
                  row_version INTEGER DEFAULT 1,
                  status_cd TEXT DEFAULT 'VALID',
                  created_at TIMESTAMP,
                  updated_at TIMESTAMP
                )
                """
            )
        )
        db.execute(
            text(
                """
                CREATE TABLE newplatform.ops_audit_event (
                  id TEXT PRIMARY KEY,
                  actor_ref TEXT,
                  run_id TEXT,
                  execution_ref TEXT,
                  resource_ref TEXT,
                  api_key_id TEXT,
                  request_id TEXT,
                  module TEXT,
                  action_code TEXT,
                  occurred_at TIMESTAMP,
                  duration_ms INTEGER,
                  error_code TEXT,
                  error_type TEXT,
                  tool_name TEXT,
                  details TEXT,
                  chain_sequence INTEGER,
                  previous_hash TEXT,
                  event_hash TEXT,
                  hash_format_version INTEGER,
                  status_cd TEXT DEFAULT 'VALID',
                  row_version INTEGER DEFAULT 1,
                  created_at TIMESTAMP,
                  updated_at TIMESTAMP
                )
                """
            )
        )
        db.execute(
            text(
                """
                CREATE TABLE newplatform.ops_audit_org (
                  audit_id TEXT NOT NULL,
                  org_id TEXT NOT NULL,
                  ordinal INTEGER DEFAULT 0,
                  status_cd TEXT DEFAULT 'VALID',
                  PRIMARY KEY (audit_id, org_id)
                )
                """
            )
        )
    return engine


def _actor(user_id: str, *, admin: bool = False, api_key: bool = False, orgs: list[str] | None = None) -> dict:
    return {
        "userId": f"api-key:{user_id}" if api_key else user_id,
        "displayName": f"用户-{user_id}",
        "platformAdmin": admin,
        "orgIds": list(orgs or []),
        "apiKeyId": "k1" if api_key else "",
        "requestId": f"req-{user_id}",
    }


def _build_app(engine, actors: dict[str, dict]) -> FastAPI:
    app = FastAPI()

    @app.middleware("http")
    async def _ids(request: Request, call_next):
        request.state.trace_id = "trace-ops"
        request.state.request_id = "req-ops"
        return await call_next(request)

    def access(request: Request):
        uid = request.headers.get("X-Test-User")
        if not uid or uid not in actors:
            raise SessionError(401, "UNAUTHENTICATED", "请先登录")
        return actors[uid]

    def error(request: Request, exc: SessionError, protected: bool = False):
        body = {"code": exc.code, "message": exc.message, "traceId": request.state.trace_id}
        if protected:
            body["requestId"] = request.state.request_id
        return JSONResponse(body, status_code=exc.status)

    router = APIRouter(prefix="/api")
    mount_operations_extras(router, engine, access, error)
    app.include_router(router)
    return app


class OperationsExtrasContractTest(unittest.TestCase):
    def setUp(self):
        self.engine = _create_memory_ops_engine()
        self.actors = {
            "admin": _actor("admin", admin=True, orgs=["org-root"]),
            "u1": _actor("u1", orgs=["org-child"]),
            "u2": _actor("u2", orgs=["org-other"]),
            "key1": _actor("key1", api_key=True),
        }
        now = datetime.now(timezone.utc)
        yesterday = now - timedelta(days=2)

        with self.engine.begin() as db:
            # 组织树：org-root -> org-child；独立分支 org-other
            db.execute(
                text(
                    """
                    INSERT INTO newplatform.iam_org(id, parent_id, enabled, status_cd) VALUES
                      ('org-root', NULL, 1, 'VALID'),
                      ('org-child', 'org-root', 1, 'VALID'),
                      ('org-other', NULL, 1, 'VALID')
                    """
                )
            )
            db.execute(
                text(
                    """
                    INSERT INTO newplatform.iam_user_org(user_id, org_id, ordinal, status_cd) VALUES
                      ('admin', 'org-root', 0, 'VALID'),
                      ('u1', 'org-child', 0, 'VALID'),
                      ('u2', 'org-other', 0, 'VALID')
                    """
                )
            )
            # 模型调用账本：
            # c1: u1 今日已结算 120 tokens (org-child)
            # c2: u1 昨日 RESERVED 并发 (跨周期仍计入 concurrent=1，但 tokens 不计入今日 DAY)
            # c3: u1 今日 UNKNOWN 未知用量 (reserved_tokens=500, unknownCalls=1)
            # c4: u2 今日已结算 300 tokens (org-other)
            # c5: admin 今日已结算 60 tokens (org-root)
            db.execute(
                text(
                    """
                    INSERT INTO newplatform.meter_model_call(
                      id, call_id, principal_id, run_id, model_resource_id, model_name, provider_model,
                      capability, price_version, accounting_status, outcome, started_at, finished_at,
                      duration_ms, input_tokens, output_tokens, total_tokens, reserved_tokens,
                      token_bound_verified, token_enforcement, error_code, status_cd
                    ) VALUES
                      ('c1', 'c1', 'u1', 'run-1', 'model-a', '模型A', 'qwen-max', 'CHAT', 'v1', 'SETTLED', 'SUCCEEDED', :t1, :t1, 150, 80, 40, 120, 0, 1, 'VERIFIED_UPPER_BOUND', '', 'VALID'),
                      ('c2', 'c2', 'u1', 'run-2', 'model-a', '模型A', 'qwen-max', 'CHAT', 'v1', 'RESERVED', NULL, :old, NULL, NULL, NULL, NULL, NULL, 200, 0, 'ESTIMATED', NULL, 'VALID'),
                      ('c3', 'c3', 'u1', 'run-3', 'model-b', '模型B', 'deepseek', 'CHAT', 'UNCONFIGURED', 'UNKNOWN', 'FAILED', :t2, :t2, 90, NULL, NULL, NULL, 500, 0, 'ESTIMATED', 'TIMEOUT', 'VALID'),
                      ('c4', 'c4', 'u2', 'run-4', 'model-a', '模型A', 'qwen-max', 'CHAT', 'v1', 'SETTLED', 'SUCCEEDED', :t3, :t3, 100, 200, 100, 300, 0, 1, 'VERIFIED_UPPER_BOUND', '', 'VALID'),
                      ('c5', 'c5', 'admin', 'run-5', 'model-a', '模型A', 'qwen-max', 'CHAT', 'v1', 'SETTLED', 'SUCCEEDED', :t4, :t4, 80, 40, 20, 60, 0, 1, 'VERIFIED_UPPER_BOUND', '', 'VALID')
                    """
                ),
                {
                    "t1": now - timedelta(seconds=30),
                    "old": yesterday,
                    "t2": now - timedelta(seconds=20),
                    "t3": now - timedelta(seconds=10),
                    "t4": now - timedelta(seconds=5),
                },
            )
            db.execute(
                text(
                    """
                    INSERT INTO newplatform.meter_call_org(call_id, org_id, ordinal, status_cd) VALUES
                      ('c1', 'org-child', 0, 'VALID'),
                      ('c2', 'org-child', 0, 'VALID'),
                      ('c3', 'org-child', 0, 'VALID'),
                      ('c4', 'org-other', 0, 'VALID'),
                      ('c5', 'org-root', 0, 'VALID')
                    """
                )
            )
            # 审计事件（含敏感字段测试白名单过滤）
            db.execute(
                text(
                    """
                    INSERT INTO newplatform.ops_audit_event(
                      id, actor_ref, run_id, resource_ref, module, action_code, occurred_at,
                      duration_ms, error_code, tool_name, details, chain_sequence, previous_hash, event_hash, hash_format_version, status_cd
                    ) VALUES
                      ('a1', 'u1', 'run-1', 'model-a', 'RUNTIME', 'TOOL_INVOKED', :t1, 35, NULL, 'calc', :d1, 1, '000', 'aaa', 1, 'VALID'),
                      ('a2', 'u2', 'run-4', 'model-a', 'RESOURCE', 'RESOURCE_PUBLISHED', :t2, NULL, 'ERR_X', NULL, :d2, 2, 'aaa', 'bbb', 1, 'VALID')
                    """
                ),
                {
                    "t1": now - timedelta(seconds=25),
                    "t2": now - timedelta(seconds=15),
                    "d1": json.dumps({"prompt": "机密正文不应出现", "secret": "sk-123", "publishedVersion": 2}),
                    "d2": json.dumps({"content": "隐藏正文", "subjectType": "USER", "subjectId": "u2"}),
                },
            )
            db.execute(
                text(
                    """
                    INSERT INTO newplatform.ops_audit_org(audit_id, org_id, ordinal, status_cd) VALUES
                      ('a1', 'org-child', 0, 'VALID'),
                      ('a2', 'org-other', 0, 'VALID')
                    """
                )
            )
            # 预设配额：
            # q-user-u1: USER u1 DAY enabled=True
            # q-org-root: ORG org-root SUBTREE DAY enabled=True (应匹配 org-child 的 u1，聚合 org-root + org-child)
            # q-org-other: ORG org-other SELF DAY enabled=True (不应匹配 u1)
            # q-global-disabled: GLOBAL TOTAL enabled=False (GET /operations/quotas 可见，/me/usage 仅看启用故排除)
            db.execute(
                text(
                    """
                    INSERT INTO newplatform.meter_quota_rule(
                      id, created_by, subject_type, subject_principal_id, subject_org_id, org_scope,
                      period_code, model_resource_id, capability, max_calls, max_concurrent, max_tokens,
                      enabled, enforcement, status_cd
                    ) VALUES
                      ('q-user-u1', 'admin', 'USER', 'u1', NULL, 'SELF', 'DAY', NULL, 'CHAT', 100, 5, 10000, 1, 'BLOCK', 'VALID'),
                      ('q-org-root', 'admin', 'ORG', NULL, 'org-root', 'SUBTREE', 'DAY', 'model-a', NULL, 500, 10, 50000, 1, 'WARN', 'VALID'),
                      ('q-org-other', 'admin', 'ORG', NULL, 'org-other', 'SELF', 'DAY', NULL, NULL, 50, 2, 5000, 1, 'BLOCK', 'VALID'),
                      ('q-global-disabled', 'admin', 'GLOBAL', NULL, NULL, 'SELF', 'TOTAL', NULL, NULL, 9999, NULL, NULL, 0, 'BLOCK', 'VALID')
                    """
                )
            )
        self.client = TestClient(_build_app(self.engine, self.actors))

    def test_operations_usage_scope_pagination_and_api_key_denied(self):
        # API Key 拒绝
        self.assertEqual(
            self.client.get("/api/operations/usage", headers={"X-Test-User": "key1"}).status_code,
            403,
        )
        # 普通用户仅看本人 3 条
        u1_items = self.client.get("/api/operations/usage", headers={"X-Test-User": "u1"}).json()
        self.assertEqual(len(u1_items), 3)
        self.assertTrue(all(item["userId"] == "u1" for item in u1_items))
        self.assertEqual(u1_items[0]["orgIds"], ["org-child"])

        # 管理员看全平台 5 条，且支持 q 筛选与分页
        admin_page = self.client.get(
            "/api/operations/usage?page=1&pageSize=2&q=model-a", headers={"X-Test-User": "admin"}
        ).json()
        self.assertEqual(admin_page["total"], 4)
        self.assertEqual(len(admin_page["items"]), 2)
        self.assertEqual(admin_page["totalPages"], 2)

        # 非法页码 400
        bad = self.client.get("/api/operations/usage?page=0", headers={"X-Test-User": "admin"})
        self.assertEqual(bad.status_code, 400)
        self.assertEqual(bad.json()["code"], "VALIDATION_FAILED")

    def test_operations_audits_whitelist_and_scope(self):
        u1_audits = self.client.get("/api/operations/audits", headers={"X-Test-User": "u1"}).json()
        self.assertEqual(len(u1_audits), 1)
        item = u1_audits[0]
        self.assertEqual(item["id"], "a1")
        self.assertEqual(item["orgIds"], ["org-child"])
        self.assertEqual(item["chain"]["sequence"], 1)
        # 验证敏感键被白名单剥离，合法白名单字段与实体列保留
        self.assertNotIn("prompt", item["details"])
        self.assertNotIn("secret", item["details"])
        self.assertEqual(item["details"]["publishedVersion"], 2)
        self.assertEqual(item["details"]["durationMs"], 35)
        self.assertEqual(item["details"]["toolName"], "calc")

        # 管理员看全部 2 条且支持分页
        admin_page = self.client.get(
            "/api/operations/audits?page=1&pageSize=1&q=RESOURCE_PUBLISHED", headers={"X-Test-User": "admin"}
        ).json()
        self.assertEqual(admin_page["total"], 1)
        self.assertEqual(admin_page["items"][0]["id"], "a2")
        self.assertNotIn("content", admin_page["items"][0]["details"])

    def test_me_usage_no_admin_escalation_and_quota_aggregation(self):
        with patch("service.operations_extras.lock"):
            # 管理员访问 /api/me/usage 仅返回管理员本人明细（c5），不扩权看 u1/u2
            admin_me = self.client.get("/api/me/usage", headers={"X-Test-User": "admin"}).json()
            self.assertEqual(admin_me["userId"], "admin")
            self.assertEqual(admin_me["timezone"], "UTC")
            self.assertEqual([u["id"] for u in admin_me["usage"]], ["c5"])
            self.assertNotIn("usagePagination", admin_me)

            # 普通用户 u1 应匹配 q-user-u1 与祖先 SUBTREE 配额 q-org-root（不含停用的 q-global-disabled 和他组织 q-org-other）
            u1_me = self.client.get("/api/me/usage?page=1&pageSize=2", headers={"X-Test-User": "u1"}).json()
            self.assertEqual(u1_me["userId"], "u1")
            self.assertEqual(len(u1_me["usage"]), 2)
            self.assertEqual(u1_me["usagePagination"]["total"], 3)
            self.assertEqual(u1_me["usagePagination"]["totalPages"], 2)

            by_id = {q["id"]: q for q in u1_me["quotas"]}
            self.assertEqual(set(by_id.keys()), {"q-user-u1", "q-org-root"})

            # 校验 q-user-u1（USER u1, DAY, CHAT）：今日 c1(120 settled) + c3(500 unknown) -> calls=2, tokens=620, unknownCalls=1；跨周期 c2 RESERVED -> concurrent=1
            self.assertFalse(by_id["q-user-u1"]["shared"])
            self.assertEqual(by_id["q-user-u1"]["consumed"], {"calls": 2, "concurrent": 1, "tokens": 620, "unknownCalls": 1})

            # 校验 q-org-root（ORG org-root SUBTREE, DAY, model-a）：
            # 含 org-root 的 c5(60) + org-child 的 c1(120)，以及跨周期 org-child 的 c2 RESERVED (concurrent=1)；不含 org-other 的 c4 与 model-b 的 c3
            self.assertTrue(by_id["q-org-root"]["shared"])
            self.assertEqual(by_id["q-org-root"]["consumed"], {"calls": 2, "concurrent": 1, "tokens": 180, "unknownCalls": 0})
            self.assertTrue(by_id["q-org-root"]["periodStart"].endswith("Z"))
            self.assertTrue(by_id["q-org-root"]["periodEnd"].endswith("Z"))

    def test_quotas_list_and_admin_save_validation(self):
        with patch("service.operations_extras.lock"), patch("service.operations_extras.audit") as mock_audit:
            # 普通用户查 /api/operations/quotas 可见适用自己的全部配额（含停用 GLOBAL，不含 org-other）
            u1_quotas = self.client.get("/api/operations/quotas", headers={"X-Test-User": "u1"}).json()
            self.assertEqual({q["id"] for q in u1_quotas}, {"q-user-u1", "q-org-root", "q-global-disabled"})

            # 管理员查全部 4 条且支持分页
            admin_quotas = self.client.get("/api/operations/quotas?page=1&pageSize=2", headers={"X-Test-User": "admin"}).json()
            self.assertEqual(admin_quotas["total"], 4)
            self.assertEqual(len(admin_quotas["items"]), 2)

            # 非管理员不能保存配额 -> 403
            deny = self.client.post(
                "/api/operations/quotas",
                json={"subjectType": "GLOBAL", "period": "DAY", "maxCalls": 10},
                headers={"X-Test-User": "u1"},
            )
            self.assertEqual(deny.status_code, 403)
            self.assertEqual(deny.json()["code"], "PERMISSION_DENIED")

            # 参数校验失败 -> 400
            for bad_payload in (
                {"subjectType": "TEAM", "period": "DAY"},
                {"subjectType": "GLOBAL", "period": "YEAR"},
                {"subjectType": "GLOBAL", "period": "DAY", "enforcement": "SOFT"},
                {"subjectType": "GLOBAL", "period": "DAY", "orgScope": "ALL"},
                {"subjectType": "GLOBAL", "period": "DAY", "maxTokens": -1},
            ):
                bad = self.client.post("/api/operations/quotas", json=bad_payload, headers={"X-Test-User": "admin"})
                self.assertEqual(bad.status_code, 400)
                self.assertEqual(bad.json()["code"], "VALIDATION_FAILED")

            # 管理员新建配额 + 更新同一 ID 配额
            created = self.client.post(
                "/api/operations/quotas",
                json={
                    "id": "q-new-1",
                    "subjectType": "GLOBAL",
                    "period": "MONTH",
                    "enforcement": "WARN",
                    "maxCalls": 5000,
                    "maxTokens": 1000000,
                    "enabled": True,
                },
                headers={"X-Test-User": "admin"},
            )
            self.assertEqual(created.status_code, 200)
            self.assertEqual(created.json()["id"], "q-new-1")
            self.assertEqual(created.json()["enforcement"], "WARN")
            self.assertEqual(created.json()["maxCalls"], 5000)

            updated = self.client.post(
                "/api/operations/quotas",
                json={
                    "id": "q-new-1",
                    "subjectType": "GLOBAL",
                    "period": "TOTAL",
                    "enforcement": "BLOCK",
                    "maxCalls": 8000,
                    "enabled": False,
                },
                headers={"X-Test-User": "admin"},
            )
            self.assertEqual(updated.status_code, 200)
            self.assertEqual(updated.json()["period"], "TOTAL")
            self.assertEqual(updated.json()["maxCalls"], 8000)
            self.assertFalse(updated.json()["enabled"])
            self.assertTrue(any(call.args[2] == "QUOTA_SAVED" for call in mock_audit.call_args_list))


if __name__ == "__main__":
    unittest.main()
