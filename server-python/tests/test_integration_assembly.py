"""总装整合关键边界回归测试（覆盖死锁规避、GIMS 配置、上下文透传与自定义 PGVECTOR 校验）。"""

from collections import Counter
from contextlib import contextmanager
import os
import re
import unittest
from unittest.mock import MagicMock, patch
from uuid import uuid4

import main
from service.http_requests import _resolve_gims_headers
from service.knowledge_configuration import validate_knowledge_config
from service.local_session import SessionError
from service.text_chat import TextChat
from service.vector_credentials import target_digest


class IntegrationAssemblyRegressionTest(unittest.TestCase):
    def test_custom_pgvector_knowledge_config_accepts_valid_credential_ref(self):
        endpoint = "postgresql://pg.internal:5432/vectors?sslmode=require"
        digest = target_digest("PGVECTOR", endpoint)
        ref = f"DB:knowledge.vector.{digest}.{uuid4()}"

        # 携带合法目标摘要凭证引用时应通过校验
        validate_knowledge_config(
            {
                "chunkStrategy": "PARENT_CHILD",
                "chunkSize": 500,
                "chunkOverlap": 50,
                "parentChunkSize": 2000,
                "vectorMode": "CUSTOM",
                "vectorType": "PGVECTOR",
                "vectorUrl": endpoint,
                "vectorCredentialRef": ref,
            }
        )

        # 自定义 PGVECTOR 缺失凭证引用时仍应拒绝 400
        with self.assertRaises(SessionError) as ctx:
            validate_knowledge_config(
                {
                    "vectorMode": "CUSTOM",
                    "vectorType": "PGVECTOR",
                    "vectorUrl": endpoint,
                }
            )
        self.assertEqual(ctx.exception.status, 400)
        self.assertEqual(ctx.exception.code, "VALIDATION_FAILED")

    def test_submit_response_creation_delegates_without_holding_run_lock(self):
        events = []

        class TrackingEngine:
            @contextmanager
            def connect(self):
                events.append("connect_enter")
                try:
                    yield object()
                finally:
                    events.append("connect_exit")

            @contextmanager
            def begin(self):
                events.append("begin_enter")
                yield object()
                events.append("begin_exit")

        creation_svc = MagicMock()

        def fake_respond(actor, identifier, body, key):
            # 此时只读连接必须已关闭，且绝未进入 engine.begin() 持有咨询锁
            self.assertEqual(events, ["connect_enter", "connect_exit"])
            return {"interactionId": identifier, "runId": "run-creation-1", "status": "ACCEPTED"}

        creation_svc.respond.side_effect = fake_respond
        chat = TextChat(TrackingEngine(), None, creation_service=creation_svc)
        actor = {"userId": "u1", "displayName": "张三", "platformAdmin": False, "orgIds": [], "apiKeyId": ""}

        with patch(
            "service.text_chat.owned",
            return_value={"id": "int-1", "run_id": "run-creation-1", "interaction_kind": "CREATION"},
        ), patch("service.text_chat.lock") as mock_lock:
            result, work = chat.submit_response(actor, "int-1", {"clientRequestId": "req-1", "response": {"ok": True}})

        self.assertEqual(result["status"], "ACCEPTED")
        self.assertIsNone(work)
        mock_lock.assert_not_called()
        creation_svc.respond.assert_called_once()

    def test_env_gims_config_matches_http_requests_contract(self):
        with patch.dict(
            os.environ,
            {
                "NEWPLATFORM_GIMS_ORIGIN": "https://gims.example.internal:8443",
                "NEWPLATFORM_GIMS_AK": "ak-demo",
                "NEWPLATFORM_GIMS_SK": "sk-demo",
            },
            clear=False,
        ):
            cfg = main._env_gims_config()
        self.assertEqual(
            cfg,
            {"baseUrl": "https://gims.example.internal:8443", "ak": "ak-demo", "sk": "sk-demo"},
        )
        headers = _resolve_gims_headers("https://gims.example.internal:8443", cfg)
        self.assertEqual(headers["ak"], "ak-demo")
        self.assertTrue(headers["signature"])
        self.assertTrue(headers["timestamp"])

    def test_create_app_wires_all_routes_and_shared_contexts(self):
        captured = {}
        orig_mount_chat = __import__("controller.local_session", fromlist=["mount_chat"]).mount_chat
        orig_mount_schedules = __import__("controller.local_session", fromlist=["mount_schedules"]).mount_schedules

        def spy_mount_chat(*args, **kwargs):
            chat = orig_mount_chat(*args, **kwargs)
            captured["chat"] = chat
            return chat

        def spy_mount_schedules(*args, **kwargs):
            svc = orig_mount_schedules(*args, **kwargs)
            captured["schedule_service"] = svc
            return svc

        dummy_search = lambda *_a, **_kw: {"items": []}
        with patch("controller.local_session.mount_chat", side_effect=spy_mount_chat), patch(
            "controller.local_session.mount_schedules", side_effect=spy_mount_schedules
        ):
            app = main.create_app(
                search_index=dummy_search,
                http_allowed_origins=["https://api.example.internal"],
                credential_encryption_key="0" * 64,
                gims_config={"baseUrl": "https://gims.example.internal", "ak": "a", "sk": "s"},
            )

        self.assertIs(captured["chat"].search_index, dummy_search)
        self.assertIsNotNone(captured["chat"].creation_service)
        self.assertEqual(captured["chat"].http_allowed_origins, ["https://api.example.internal"])
        self.assertEqual(captured["chat"].credential_encryption_key, "0" * 64)
        self.assertEqual(captured["chat"].gims_config["baseUrl"], "https://gims.example.internal")
        self.assertIsNotNone(captured["schedule_service"].run_starter)
        self.assertIsNotNone(captured["schedule_service"].http_request_invoker)
        self.assertIsNotNone(captured["schedule_service"].internal_http_executor)

        raw_pairs = []

        def walk(routes):
            for route in routes:
                orig = getattr(route, "original_router", None)
                if orig is not None:
                    walk(orig.routes)
                else:
                    path = getattr(route, "path", "") or ""
                    methods = getattr(route, "methods", None) or set()
                    for method in sorted(methods - {"HEAD", "OPTIONS"}):
                        if not path.startswith(("/docs", "/redoc", "/openapi")):
                            raw_pairs.append((method, path))

        walk(app.routes)
        norm = [(m, re.sub(r"\{[^}]+\}", "{_}", p)) for m, p in raw_pairs]
        dups = {k: v for k, v in Counter(norm).items() if v > 1}
        self.assertEqual(dups, {})
        self.assertGreaterEqual(len(raw_pairs), 170)
        norm_set = set(norm)
        for expected in (
            ("GET", "/api/knowledge-policies"),
            ("GET", "/api/knowledge-policies/projects"),
            ("GET", "/api/knowledge-spaces/{_}/statistics"),
            ("GET", "/api/knowledge-spaces/{_}/documents/{_}/chunks"),
            ("POST", "/api/knowledge-spaces/{_}/rebuild"),
            ("POST", "/api/auth/tokens"),
            ("GET", "/api/identity/users/{_}/access"),
            ("GET", "/api/credentials"),
            ("POST", "/api/credentials"),
            ("GET", "/api/resources/{_}/access"),
            ("GET", "/api/operations/usage"),
            ("GET", "/api/operations/audits"),
            ("GET", "/api/me/usage"),
            ("GET", "/api/operations/quotas"),
            ("POST", "/api/operations/quotas"),
        ):
            self.assertIn(expected, norm_set)


if __name__ == "__main__":
    unittest.main()
