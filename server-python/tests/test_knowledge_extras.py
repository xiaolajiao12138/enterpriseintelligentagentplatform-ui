"""知识库 5 条历史补全接口单元测试（策略、项目候选、活动统计、切片查看、重建）。"""

from __future__ import annotations

from contextlib import contextmanager
import unittest
from unittest.mock import patch

from fastapi import APIRouter, FastAPI
from fastapi.responses import JSONResponse
from fastapi.testclient import TestClient
import httpx

from controller.knowledge_extras import mount_knowledge_extras
from service.knowledge_extras import (
    InvestmentProjectClient,
    ProjectAuthorization,
    ProjectCode,
    get_knowledge_statistics,
    list_document_chunks,
    list_policy_projects,
    rebuild_knowledge_space,
    summarize_knowledge_statistics,
)
from service.local_session import SessionError
from service.vector_credentials import KnowledgeVectorSettings


class FakeEngine:
    @contextmanager
    def connect(self):
        yield object()

    @contextmanager
    def begin(self):
        yield object()


def make_actor(user_id="user-1", display_name="测试员", *, admin=False, api_key_id=""):
    return {
        "userId": user_id,
        "displayName": display_name,
        "userName": "zhangsan",
        "platformAdmin": admin,
        "capabilities": [],
        "orgIds": ["org-1"],
        "apiKeyId": api_key_id,
        "requestId": "req-ke-1",
    }


def make_error_handler():
    def fake_error(_request, exc, protected=False):
        body = {"code": exc.code, "message": exc.message, "traceId": "trace-ke"}
        if protected:
            body["requestId"] = "req-ke"
        return JSONResponse(body, status_code=exc.status)

    return fake_error


class KnowledgeExtrasTests(unittest.TestCase):
    def test_policies_and_policy_projects_routes(self):
        actor_box = {"actor": make_actor()}
        fake_resources = [
            {"id": "pol-1", "type": "TOOL", "status": "PUBLISHED", "config": {"kind": "KNOWLEDGE_POLICY", "readOnly": True, "policyType": "INVESTMENT_PROJECT_V1"}},
            # 模拟普通仅具 USE 权限的用户收到的脱敏投影：无 config 字段，仅保留顶层 toolKind
            {"id": "pol-use-only", "type": "TOOL", "status": "PUBLISHED", "toolKind": "KNOWLEDGE_POLICY"},
            {"id": "tool-http", "type": "TOOL", "status": "PUBLISHED", "toolKind": "HTTP", "config": {"kind": "HTTP", "readOnly": True}},
        ]

        class FakeProjectClient:
            def list_allowed_projects(self, user_name: str):
                assert user_name == "zhangsan"
                return ProjectAuthorization(("PRJ-001", "PRJ-002"), "2026-11-05T00:00:00Z")

            def get_project_codes(self, codes):
                return [ProjectCode(c, f"项目-{c}") for c in codes]

        app = FastAPI()
        router = APIRouter(prefix="/api")
        mount_knowledge_extras(
            router,
            FakeEngine(),
            lambda _req: actor_box["actor"],
            make_error_handler(),
            project_client=FakeProjectClient(),
        )
        app.include_router(router)
        client = TestClient(app)

        with patch("service.knowledge_extras.list_resources", return_value=fake_resources):
            resp = client.get("/api/knowledge-policies")
            self.assertEqual(resp.status_code, 200)
            self.assertEqual([item["id"] for item in resp.json()], ["pol-1", "pol-use-only"])

        pol_row = {
            "id": "pol-1",
            "resource_type": "TOOL",
            "lifecycle_status": "PUBLISHED",
            "published_revision_id": "pol-1:1",
            "draft_id": "d-pol-1",
        }
        pol_snap = {
            "pol-1:1": {
                "config": {"kind": "KNOWLEDGE_POLICY", "readOnly": True, "policyType": "INVESTMENT_PROJECT_V1"}
            }
        }
        with patch("service.knowledge_extras.directory_row", return_value=pol_row), \
             patch("service.knowledge_extras.require", return_value=["USE"]), \
             patch("service.knowledge_extras.snapshots", return_value=pol_snap), \
             patch("service.knowledge_extras._lookup_actor_username", return_value="zhangsan"):
            resp_proj = client.get("/api/knowledge-policies/projects?policyResourceId=pol-1")
            self.assertEqual(resp_proj.status_code, 200)
            data = resp_proj.json()
            self.assertEqual(data["projectIds"], ["PRJ-001", "PRJ-002"])
            self.assertEqual(data["projects"], [{"code": "PRJ-001", "name": "项目-PRJ-001"}, {"code": "PRJ-002", "name": "项目-PRJ-002"}])
            self.assertEqual(data["evaluatedAt"], "2026-11-05T00:00:00Z")

        # API Key 调用策略项目候选报 424 PROJECT_AUTH_IDENTITY_UNAVAILABLE
        api_key_actor = make_actor(user_id="api-key:k1", api_key_id="k1")
        with patch("service.knowledge_extras.directory_row", return_value=pol_row), \
             patch("service.knowledge_extras.require", return_value=["USE"]), \
             patch("service.knowledge_extras.snapshots", return_value=pol_snap):
            with self.assertRaises(SessionError) as ctx:
                list_policy_projects(FakeEngine(), api_key_actor, "pol-1", project_client=FakeProjectClient())
            self.assertEqual(ctx.exception.status, 424)
            self.assertEqual(ctx.exception.code, "PROJECT_AUTH_IDENTITY_UNAVAILABLE")

        # GIMS 客户端 HTTP 协议解析、签名头透传（ak/timestamp/signature）与非法响应拦截
        seen_headers: list[dict[str, str]] = []

        def mock_gims(request: httpx.Request) -> httpx.Response:
            seen_headers.append(dict(request.headers))
            if request.url.path.endswith("/getPermissionLogic"):
                return httpx.Response(200, json={"code": 200, "result": ["P1", "P2"]})
            if request.url.path.endswith("/getProjectCodeAll"):
                return httpx.Response(200, json={"code": 200, "list": [{"code": "P1", "projectName": "光伏一期"}]})
            return httpx.Response(404)

        gims = InvestmentProjectClient(
            base_url="https://gims.local",
            ak="demo-ak",
            sk="demo-sk",
            http_client=httpx.Client(transport=httpx.MockTransport(mock_gims)),
        )
        authz = gims.list_allowed_projects("zhangsan")
        self.assertEqual(authz.allowed_project_ids, ("P1", "P2"))
        codes = gims.get_project_codes(authz.allowed_project_ids)
        self.assertEqual(codes, [ProjectCode("P1", "光伏一期")])
        self.assertEqual(len(seen_headers), 2)
        for hdrs in seen_headers:
            self.assertEqual(hdrs.get("ak"), "demo-ak")
            self.assertTrue(hdrs.get("timestamp"))
            self.assertEqual(len(hdrs.get("signature", "")), 32)

    def test_knowledge_statistics_permissions_and_drift_detection(self):
        config = {
            "embeddingModelId": "emb-1",
            "chunkStrategy": "PARENT_CHILD",
            "chunkSize": 256,
            "chunkOverlap": 32,
            "parentChunkSize": 1024,
            "ocrModelId": "",
            "vectorType": "QDRANT",
            "qdrantUrl": "https://qdrant.local:6333",
        }
        docs = [
            {
                "id": "doc-ok",
                "sourceVersion": 1,
                "status": "INDEXED",
                "jobId": "gen-1",
                "activeGeneration": "gen-1",
                "collection": "newplatform_k_1",
                "embeddingModelId": "emb-1",
                "embeddingModelVersion": 2,
                "chunkCount": 4,
                "indexConfig": {"vectorType": "QDRANT", "qdrantUrl": "https://qdrant.local:6333"},
                "indexSettings": {
                    "chunkStrategy": "PARENT_CHILD",
                    "chunkSize": 256,
                    "chunkOverlap": 32,
                    "parentChunkSize": 1024,
                    "ocrModelId": "",
                },
            },
            {
                "id": "doc-drift",
                "sourceVersion": 1,
                "status": "FAILED",
                "jobId": "gen-2",
                "activeGeneration": "gen-2",
                "collection": "newplatform_k_2",
                "embeddingModelId": "emb-1",
                "embeddingModelVersion": 1,  # 模型发布版本漂移
                "chunkCount": 2,
                "indexConfig": {"vectorType": "QDRANT", "qdrantUrl": "https://qdrant.local:6333"},
                "indexSettings": {"chunkStrategy": "GENERAL", "chunkSize": 1000, "chunkOverlap": 150, "ocrModelId": ""},
            },
        ]
        # doc-ok 持久化 6 块（2父+4子），仅 4 子块作为向量覆盖分母
        chunk_counts = {("doc-ok", "gen-1"): (6, 4), ("doc-drift", "gen-2"): (2, 2)}
        summary = summarize_knowledge_statistics(docs, chunk_counts, config, 2)
        self.assertEqual(summary["documentCount"], 2)
        self.assertEqual(summary["chunkCount"], 8)
        self.assertEqual(summary["vectorCount"], 6)
        self.assertEqual(summary["vectorCoverage"], 100.0)
        self.assertEqual(summary["failedDocumentCount"], 1)
        self.assertEqual(summary["indexMismatchCount"], 1)
        self.assertTrue(summary["rebuildRequired"])
        self.assertEqual(summary["warnings"][0]["code"], "INDEX_REBUILD_REQUIRED")

        # 仅有 USE 权限即可读取统计（但读取发布版本配置快照）；无 USE/VIEW 拒绝 403
        kb_row = {"id": "kb-1", "resource_type": "KNOWLEDGE", "draft_id": "d-kb", "published_version": 1, "published_revision_id": "kb-1:1"}
        emb_row = {"id": "emb-1", "resource_type": "MODEL", "published_version": 2}
        snaps = {"kb-1:1": {"config": {"embeddingModelId": "emb-1", "chunkStrategy": "GENERAL"}, "bindingVersions": {"emb-1": 2}}}
        vsettings = KnowledgeVectorSettings(default_type="QDRANT", default_url="https://qdrant.local:6333")

        with patch("service.knowledge_extras.directory_row", side_effect=lambda _db, rid: kb_row if rid == "kb-1" else emb_row), \
             patch("service.knowledge_extras.snapshots", return_value=snaps), \
             patch("service.knowledge_extras.current_actions", return_value=["USE"]):
            stat = get_knowledge_statistics(
                FakeEngine(),
                make_actor(),
                "kb-1",
                vector_settings=vsettings,
                stats_loader=lambda _db, _rid: ([], {}),
            )
            self.assertEqual(stat["documentCount"], 0)
            self.assertFalse(stat["rebuildRequired"])

        with patch("service.knowledge_extras.directory_row", return_value=kb_row), \
             patch("service.knowledge_extras.current_actions", return_value=[]):
            with self.assertRaises(SessionError) as ctx:
                get_knowledge_statistics(FakeEngine(), make_actor(), "kb-1", vector_settings=vsettings)
            self.assertEqual(ctx.exception.status, 403)

    def test_document_chunks_view_only_and_pagination(self):
        kb_row = {"id": "kb-1", "resource_type": "KNOWLEDGE", "draft_id": "d-kb"}
        doc_row = {"id": "doc-1", "knowledge_resource_id": "kb-1", "active_generation_id": "gen-1", "latest_job_id": "gen-1"}
        sample_chunks = [
            {"id": "p-1", "resourceId": "kb-1", "documentId": "doc-1", "fileId": "f-1", "sourceVersion": 1, "generation": "gen-1", "ordinal": 0, "page": 1, "location": "page:1", "text": "父块正文", "chunkRole": "PARENT"},
            {"id": "c-1", "resourceId": "kb-1", "documentId": "doc-1", "fileId": "f-1", "sourceVersion": 1, "generation": "gen-1", "ordinal": 1, "page": 1, "location": "page:1", "text": "子块正文", "chunkRole": "CHILD", "parentChunkId": "p-1"},
        ]

        # 仅有 USE 无 VIEW -> 403 PERMISSION_DENIED
        with patch("service.knowledge_extras.directory_row", return_value=kb_row), \
             patch("service.knowledge_extras.require", side_effect=SessionError(403, "PERMISSION_DENIED", "无 VIEW 权")), \
             patch("service.knowledge_extras.audit"):
            with self.assertRaises(SessionError) as ctx:
                list_document_chunks(FakeEngine(), make_actor(), "kb-1", "doc-1")
            self.assertEqual(ctx.exception.status, 403)

        # 具备 VIEW 权限 -> 无分页返回数组，带分页返回 PageResult
        with patch("service.knowledge_extras.directory_row", return_value=kb_row), \
             patch("service.knowledge_extras.require", return_value=["VIEW"]), \
             patch("service.knowledge_extras.audit"):
            arr = list_document_chunks(
                FakeEngine(),
                make_actor(),
                "kb-1",
                "doc-1",
                doc_loader=lambda _db, _id: doc_row,
                chunks_loader=lambda _db, _r, _d, _g, _q, _p: (sample_chunks, None),
            )
            self.assertEqual(len(arr), 2)
            self.assertEqual(arr[0]["chunkRole"], "PARENT")
            self.assertEqual(arr[1]["parentChunkId"], "p-1")

            paged = list_document_chunks(
                FakeEngine(),
                make_actor(),
                "kb-1",
                "doc-1",
                page=1,
                page_size=1,
                q="子块",
                doc_loader=lambda _db, _id: doc_row,
                chunks_loader=lambda _db, _r, _d, _g, _q, _p: ([sample_chunks[1]], 1),
            )
            self.assertEqual(paged["total"], 1)
            self.assertEqual(paged["totalPages"], 1)
            self.assertEqual(paged["items"][0]["id"], "c-1")

    def test_rebuild_space_enqueues_jobs_and_blocks_unknown_docling(self):
        kb_row = {"id": "kb-1", "resource_type": "KNOWLEDGE", "draft_id": "d-kb"}
        docs = [
            {"id": "doc-1", "document_status": "INDEXED", "latest_job_id": "old-job-1", "file_id": "f-1"},
            {"id": "doc-2", "document_status": "FAILED", "latest_job_id": "old-job-2", "file_id": "f-2"},
        ]
        enqueued: list[tuple[str, dict]] = []

        def fake_enqueue(_db, values, _op, details):
            enqueued.append((values["id"], dict(details)))
            return {"id": values["job"], "documentId": values["id"], "status": "QUEUED", "details": dict(details)}

        # doc-2 保留未完成 Docling taskId 时应透传续查，不盲目重发
        old_opts = {
            "old-job-1": {},
            "old-job-2": {"parser": {"engine": "DOCLING", "taskId": "d-task-9", "endpoint": "https://d.local", "state": "started"}},
        }
        with patch("service.knowledge_extras.directory_row", return_value=kb_row), \
             patch("service.knowledge_extras.require", return_value=["EDIT"]), \
             patch("service.knowledge_extras.lock"), \
             patch("service.knowledge_extras.audit"):
            res = rebuild_knowledge_space(
                FakeEngine(),
                make_actor(),
                "kb-1",
                docs_loader=lambda _db, _rid: docs,
                job_options_loader=lambda _db, jid: old_opts.get(jid, {}),
                enqueue_fn=fake_enqueue,
            )
            self.assertEqual(len(res["jobs"]), 2)
            self.assertEqual(enqueued[0], ("doc-1", {}))
            self.assertEqual(enqueued[1][1]["parser"]["taskId"], "d-task-9")

            # 若旧任务停在 UNKNOWN 且无 taskId，拒绝盲目重发并报 409 DOCLING_SUBMISSION_UNKNOWN
            with self.assertRaises(SessionError) as ctx:
                rebuild_knowledge_space(
                    FakeEngine(),
                    make_actor(),
                    "kb-1",
                    docs_loader=lambda _db, _rid: [docs[1]],
                    job_options_loader=lambda _db, _jid: {"parser": {"engine": "DOCLING", "state": "UNKNOWN"}},
                    enqueue_fn=fake_enqueue,
                )
            self.assertEqual(ctx.exception.status, 409)
            self.assertEqual(ctx.exception.code, "DOCLING_SUBMISSION_UNKNOWN")

            # 文档正在处理中 -> 409 CONFLICT
            with self.assertRaises(SessionError) as ctx2:
                rebuild_knowledge_space(
                    FakeEngine(),
                    make_actor(),
                    "kb-1",
                    docs_loader=lambda _db, _rid: [{"id": "doc-run", "document_status": "RUNNING", "latest_job_id": "j-r", "file_id": "f-r"}],
                    job_options_loader=lambda _db, _jid: {},
                    enqueue_fn=fake_enqueue,
                )
            self.assertEqual(ctx2.exception.status, 409)
            self.assertEqual(ctx2.exception.code, "CONFLICT")

    def test_http_routes_mounted_cleanly(self):
        app = FastAPI()
        router = APIRouter(prefix="/api")
        mount_knowledge_extras(router, FakeEngine(), lambda _req: make_actor(), make_error_handler())
        app.include_router(router)
        openapi_paths = app.openapi()["paths"]
        expected = {
            "/api/knowledge-policies": "get",
            "/api/knowledge-policies/projects": "get",
            "/api/knowledge-spaces/{resource_id}/statistics": "get",
            "/api/knowledge-spaces/{resource_id}/documents/{document_id}/chunks": "get",
            "/api/knowledge-spaces/{resource_id}/rebuild": "post",
        }
        for path, method in expected.items():
            self.assertIn(path, openapi_paths)
            self.assertIn(method, openapi_paths[path])

        # 端到端 HTTP 冒烟验证 statistics / chunks / rebuild 路由绑定与参数透传
        client = TestClient(app)
        with patch("controller.knowledge_extras.get_knowledge_statistics", return_value={"documentCount": 1, "rebuildRequired": False}):
            self.assertEqual(client.get("/api/knowledge-spaces/kb-1/statistics").json()["documentCount"], 1)
        with patch("controller.knowledge_extras.list_document_chunks", return_value={"items": [], "total": 0, "page": 1, "pageSize": 10, "totalPages": 0}):
            self.assertEqual(client.get("/api/knowledge-spaces/kb-1/documents/doc-1/chunks?page=1&pageSize=10&q=abc").json()["total"], 0)
        with patch("controller.knowledge_extras.rebuild_knowledge_space", return_value={"jobs": [{"id": "j-1"}]}):
            self.assertEqual(client.post("/api/knowledge-spaces/kb-1/rebuild").json()["jobs"][0]["id"], "j-1")


if __name__ == "__main__":
    unittest.main()
