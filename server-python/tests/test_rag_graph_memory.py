"""单元 17-20 完备单元测试：高级分块、Docling解析、多向量与凭证隔离、知识图谱、个人文件增强与个人长期记忆。"""

from __future__ import annotations

import base64
from contextlib import contextmanager
from datetime import datetime, timezone
from hashlib import sha256
import json
from types import SimpleNamespace
import unittest
from unittest.mock import patch
from uuid import uuid4

from fastapi import APIRouter, FastAPI
from fastapi.responses import JSONResponse
from fastapi.testclient import TestClient
import httpx

from controller.graphs import mount_graphs
from controller.personal_files_and_memory import mount_personal_files_and_memory
from controller.vector_credentials import mount_vector_credentials
from service.docling_parser import (
    DoclingParser,
    DoclingSettings,
    check_docling_retry_state,
    decode_text_bytes,
    extract_docling_content,
    is_text_document,
)
from service.graphs import GraphRepository, apply_graph_filters
from service.knowledge_chunking import (
    Segment,
    build_persisted_chunks,
    candidate_fetch_limit,
    compute_chunk_statistics,
    detect_chunk_drift,
    keyword_recall_with_parent_child,
    merge_and_rerank_hits,
    parse_chunk_settings,
    plan_chunks,
    resolve_retrieval_chunk,
    split_segments,
    vectorizable_chunks,
)
from service.local_session import SessionError
from service.personal_files_and_memory import (
    MemoryRepository,
    MemoryVectorSettings,
    PersonalFileRepository,
    inject_html_watermark,
    parse_http_range,
    process_memory_vector_jobs,
    render_enhanced_file_response,
    validate_display_name,
    validate_relative_path,
)
from service.vector_credentials import (
    CredentialCipher,
    KnowledgeVectorSettings,
    PostgresCredential,
    VectorStoreGateway,
    endpoint_identity,
    pgvector_table_name,
    resolve_vector_credential,
    target_digest,
    validate_postgres_credential,
    validate_vector_config,
    validate_vector_endpoint,
    validate_vector_reference,
)


class FakeEngine:
    """离线假数据库引擎，避免访问真实业务库。"""

    @contextmanager
    def connect(self):
        yield object()

    @contextmanager
    def begin(self):
        yield object()


def make_actor(user_id="user-1", display_name="张三", *, admin=False, capabilities=(), api_key_id=""):
    return {
        "userId": user_id,
        "displayName": display_name,
        "platformAdmin": admin,
        "capabilities": list(capabilities),
        "orgIds": ["org-1"],
        "apiKeyId": api_key_id,
        "requestId": "req-test-1",
    }


def make_error_handler():
    def fake_error(_request, exc, protected=False):
        body = {"code": exc.code, "message": exc.message, "traceId": "trace-1"}
        if protected:
            body["requestId"] = "req-1"
        return JSONResponse(body, status_code=exc.status)

    return fake_error


# =============================================================================
# 1. 知识库高级分块与父子重排回取测试
# =============================================================================


class KnowledgeChunkingTests(unittest.TestCase):
    def test_settings_validation_and_defaults(self):
        default_cfg = parse_chunk_settings({})
        self.assertEqual((default_cfg.strategy, default_cfg.size, default_cfg.overlap, default_cfg.parent_size), ("GENERAL", 1000, 150, 0))

        # HEADING 允许保留值大于 chunkSize，但有效 overlap 强制为 0
        heading_cfg = parse_chunk_settings({"chunkStrategy": "HEADING", "chunkSize": 100, "chunkOverlap": 200})
        self.assertEqual(heading_cfg.strategy, "HEADING")
        self.assertEqual(heading_cfg.overlap, 0)

        pc_cfg = parse_chunk_settings({"chunkStrategy": "PARENT_CHILD", "chunkSize": 128, "chunkOverlap": 32, "parentChunkSize": 512})
        self.assertEqual((pc_cfg.strategy, pc_cfg.size, pc_cfg.overlap, pc_cfg.parent_size), ("PARENT_CHILD", 128, 32, 512))

        for bad in (
            {"chunkStrategy": "UNKNOWN"},
            {"chunkSize": 32},
            {"chunkSize": True},
            {"chunkSize": 100, "chunkOverlap": 100},
            {"chunkStrategy": "PARENT_CHILD", "chunkSize": 200, "parentChunkSize": 200},
        ):
            with self.assertRaises(SessionError) as ctx:
                parse_chunk_settings(bad)
            self.assertEqual(ctx.exception.status, 400)
            self.assertEqual(ctx.exception.code, "VALIDATION_FAILED")

    def test_general_recursive_heading_and_parent_child(self):
        # GENERAL 固定窗口
        seg = Segment(page=1, location="page:1", text="A" * 150)
        general = split_segments([seg], parse_chunk_settings({"chunkStrategy": "GENERAL", "chunkSize": 64, "chunkOverlap": 14}))
        self.assertEqual(len(general), 3)
        self.assertEqual(general[0].location, "page:1:chars:0-64")
        self.assertEqual(general[1].location, "page:1:chars:50-114")

        # RECURSIVE 优先段落再句子且不跨 PDF 页
        p1 = Segment(page=1, location="page:1", text="第一段内容比较简短。\n\n第二段有第一句。第二句内容也在这里。")
        p2 = Segment(page=2, location="page:2", text="第二页独立正文。")
        rec = split_segments([p1, p2], parse_chunk_settings({"chunkStrategy": "RECURSIVE", "chunkSize": 64, "chunkOverlap": 10}))
        self.assertTrue(all(c.page in (1, 2) for c in rec))
        self.assertEqual(rec[-1].page, 2)
        self.assertIn("第二页独立正文", rec[-1].text)

        # HEADING 识别标题与跨页保留层级栈
        h1 = Segment(page=1, location="page:1", text="# 第一章 总则\n\n## 1.1 适用范围\n" + "内容条款。" * 25)
        h2 = Segment(page=2, location="page:2", text="续页条款内容说明。")
        head_chunks = split_segments([h1, h2], parse_chunk_settings({"chunkStrategy": "HEADING", "chunkSize": 80, "chunkOverlap": 30}))
        self.assertTrue(len(head_chunks) >= 2)
        # 第二页续页正文保留上一页的标题层级上下文
        self.assertIn("# 第一章 总则", head_chunks[-1].text)
        self.assertIn("## 1.1 适用范围", head_chunks[-1].text)

        # PARENT_CHILD 父子分块与统计
        long_seg = Segment(page=1, location="page:1", text=("句子内容测试说明。" * 40))
        pc_settings = parse_chunk_settings({"chunkStrategy": "PARENT_CHILD", "chunkSize": 80, "chunkOverlap": 16, "parentChunkSize": 200})
        parts = plan_chunks([long_seg], pc_settings)
        parents = [p for p in parts if p.is_parent]
        children = [p for p in parts if not p.is_parent]
        self.assertGreaterEqual(len(parents), 2)
        self.assertGreater(len(children), len(parents))
        self.assertTrue(all(p.parent_ordinal is not None for p in children))

        persisted = build_persisted_chunks(
            resource_id="kb-1",
            document_id="doc-1",
            file_id="file-1",
            source_version=1,
            generation_id="gen-1",
            segments=[long_seg],
            settings=pc_settings,
        )
        vec_chunks = vectorizable_chunks(persisted)
        self.assertEqual(len(vec_chunks), len(children))
        stats = compute_chunk_statistics(persisted, vector_count=len(vec_chunks))
        self.assertEqual(stats["chunkCount"], len(persisted))
        self.assertEqual(stats["vectorCount"], len(vec_chunks))
        self.assertEqual(stats["vectorCoverage"], 100.0)

    def test_parent_child_retrieval_dedup_rerank_and_drift(self):
        parent_a = {"id": "p-a", "documentId": "d-1", "fileId": "f-1", "sourceVersion": 1, "location": "page:1", "text": "父块A完整正文", "chunkRole": "PARENT", "parentChunkId": None}
        parent_b = {"id": "p-b", "documentId": "d-1", "fileId": "f-1", "sourceVersion": 1, "location": "page:2", "text": "父块B完整正文", "chunkRole": "PARENT", "parentChunkId": None}
        child_a1 = {"id": "c-a1", "documentId": "d-1", "fileId": "f-1", "sourceVersion": 1, "location": "page:1", "text": "子块A1 能源审批", "chunkRole": "CHILD", "parentChunkId": "p-a"}
        child_a2 = {"id": "c-a2", "documentId": "d-1", "fileId": "f-1", "sourceVersion": 1, "location": "page:1", "text": "子块A2 能源审批细节", "chunkRole": "CHILD", "parentChunkId": "p-a"}
        child_b1 = {"id": "c-b1", "documentId": "d-1", "fileId": "f-1", "sourceVersion": 1, "location": "page:2", "text": "子块B1 预算规则", "chunkRole": "CHILD", "parentChunkId": "p-b"}
        orphan_child = {"id": "c-orphan", "documentId": "d-1", "fileId": "f-1", "sourceVersion": 1, "location": "page:3", "text": "孤儿块绝不返回", "chunkRole": "CHILD", "parentChunkId": "missing-parent"}
        local = {c["id"]: c for c in (parent_a, parent_b, child_a1, child_a2, child_b1, orphan_child)}

        self.assertEqual(candidate_fetch_limit(local, 5), 15)
        self.assertIsNone(resolve_retrieval_chunk(orphan_child, local))
        self.assertIsNone(resolve_retrieval_chunk(parent_a, local))
        self.assertEqual(resolve_retrieval_chunk(child_a1, local)["id"], "p-a")

        rerank_inputs: list[str] = []

        def fake_reranker(_q, texts, _k):
            rerank_inputs.extend(texts)
            # 反转顺序，验证重排结果生效
            return [{"index": 1, "relevance_score": 0.99}, {"index": 0, "relevance_score": 0.72}]

        merged = merge_and_rerank_hits(
            [
                {"id": "c-a1", "score": 0.6},
                {"id": "c-a2", "score": 0.9},
                {"id": "c-b1", "score": 0.75},
                {"id": "c-orphan", "score": 0.99},
            ],
            local,
            top_k=2,
            query="能源审批",
            reranker=fake_reranker,
        )
        # 重排前去重：p-a 仅出现一次（取最高子分 0.9），孤儿块被忽略，重排输入是完整父块正文
        self.assertEqual(rerank_inputs, ["父块A完整正文", "父块B完整正文"])
        self.assertEqual([m["id"] for m in merged], ["p-b", "p-a"])
        self.assertEqual(merged[1]["score"], 0.9)
        self.assertEqual(merged[0]["rerankScore"], 0.99)

        # 关键词回退同样对子块评分并回取父块
        kw = keyword_recall_with_parent_child("能源审批", local, top_k=3)
        self.assertEqual(len(kw), 1)
        self.assertEqual(kw[0]["id"], "p-a")
        self.assertEqual(kw[0]["text"], "父块A完整正文")

        # 漂移检测：HEADING 模式下改未用重叠值不触发漂移
        self.assertFalse(
            detect_chunk_drift(
                {"chunkStrategy": "HEADING", "chunkSize": 500, "chunkOverlap": 200},
                {"chunkStrategy": "HEADING", "chunkSize": 500, "chunkOverlap": 0},
            )
        )
        self.assertTrue(
            detect_chunk_drift(
                {"chunkStrategy": "PARENT_CHILD", "chunkSize": 500, "chunkOverlap": 50, "parentChunkSize": 2000},
                {"chunkStrategy": "PARENT_CHILD", "chunkSize": 500, "chunkOverlap": 50, "parentChunkSize": 4000},
            )
        )


# =============================================================================
# 2. Docling 标准异步解析与防盲目重发测试
# =============================================================================


class DoclingParserTests(unittest.TestCase):
    def test_text_routing_and_decoding(self):
        self.assertTrue(is_text_document("data.jsonl", "application/x-ndjson"))
        self.assertTrue(is_text_document("report.csv", "application/vnd.ms-excel"))
        self.assertFalse(is_text_document("manual.pdf", "application/pdf"))

        self.assertEqual(decode_text_bytes(b"\xef\xbb\xbfhello\nworld"), "hello\nworld")
        self.assertEqual(decode_text_bytes(b"\xff\xfe" + "你好".encode("utf-16-le")), "你好")
        self.assertEqual(decode_text_bytes("中文GB18030正文".encode("gb18030")), "中文GB18030正文")

        with self.assertRaises(SessionError) as ctx:
            decode_text_bytes(b"a" * 20, character_limit=10)
        self.assertEqual(ctx.exception.code, "DOCUMENT_LIMIT_EXCEEDED")

    def test_docling_content_tree_table_and_fallback(self):
        exported = {
            "json_content": {
                "body": {
                    "children": [{"$ref": "#/texts/0"}, {"$ref": "#/tables/0"}, {"$ref": "#/texts/1"}]
                },
                "texts": [
                    {"label": "section_header", "level": 2, "text": "核心指标", "prov": [{"page_no": 1}]},
                    {"label": "text", "text": "跨页段落", "prov": [{"page_no": 1}, {"page_no": 2}]},
                    {"label": "text", "text": "富文本单元格"},
                ],
                "tables": [
                    {
                        "label": "table",
                        "prov": [{"page_no": 1}],
                        "data": {
                            "num_rows": 2,
                            "num_cols": 2,
                            "table_cells": [
                                {"start_row_offset_idx": 0, "start_col_offset_idx": 0, "text": "项目"},
                                {"start_row_offset_idx": 0, "start_col_offset_idx": 1, "text": "数值"},
                                {"start_row_offset_idx": 1, "start_col_offset_idx": 0, "text": "A|B"},
                                {"start_row_offset_idx": 1, "start_col_offset_idx": 1, "text": "", "ref": {"$ref": "#/texts/2"}},
                            ],
                        },
                    }
                ],
            },
            "md_content": "fallback markdown",
        }
        segments = extract_docling_content(exported, headings=True)
        self.assertEqual(len(segments), 2)
        self.assertEqual(segments[0].page, 1)
        self.assertIn("## 核心指标", segments[0].text)
        self.assertIn("A\\|B", segments[0].text)
        self.assertIn("富文本单元格", segments[0].text)
        # 跨页节点页码必须为空
        self.assertIsNone(segments[1].page)
        self.assertEqual(segments[1].location, "docling:section:2")

        # 结构化为空时回退 md_content
        md_only = extract_docling_content({"json_content": {}, "md_content": "仅Markdown内容"})
        self.assertEqual(len(md_only), 1)
        self.assertIsNone(md_only[0].page)
        self.assertEqual(md_only[0].text, "仅Markdown内容")

    def test_docling_async_lifecycle_and_guardrails(self):
        calls: list[tuple[str, str]] = []
        poll_count = {"n": 0}
        auth_count = {"n": 0}

        def handler(request: httpx.Request) -> httpx.Response:
            calls.append((request.method, request.url.path))
            self.assertEqual(request.headers.get("X-Api-Key"), "secret-docling")
            if request.url.path == "/docling/v1/convert/file/async":
                raw_multipart = request.content.decode("utf-8", errors="ignore")
                self.assertIn('name="target_type"\r\n\r\ninbody', raw_multipart)
                self.assertIn('name="to_formats"\r\n\r\nmd', raw_multipart)
                self.assertIn('name="to_formats"\r\n\r\njson', raw_multipart)
                self.assertIn('name="do_pdf_heading_hierarchy"\r\n\r\ntrue', raw_multipart)
                return httpx.Response(200, json={"task_id": "task-123", "task_status": "pending"})
            if request.url.path == "/docling/v1/status/poll/task-123":
                poll_count["n"] += 1
                if poll_count["n"] == 1:
                    return httpx.Response(503, text="busy")
                return httpx.Response(200, json={"task_status": "success", "task_position": 0})
            if request.url.path == "/docling/v1/result/task-123":
                return httpx.Response(
                    200,
                    json={"status": "success", "document": {"json_content": {}, "md_content": "Docling转换成功正文"}},
                )
            return httpx.Response(404, json={"detail": "Not found"})

        settings = DoclingSettings(
            base_url="https://gateway.local/docling",
            api_key="secret-docling",
            poll_interval_millis=1,
            document_timeout=5,
            request_timeout_seconds=5,
        )
        progress_events: list[dict] = []
        client = httpx.Client(transport=httpx.MockTransport(handler))
        parser = DoclingParser(settings, http_client=client, sleep_fn=lambda _s: None)
        segments = parser.parse(
            b"%PDF-1.4 fake",
            "report.pdf",
            "application/pdf",
            headings=True,
            authorize=lambda: auth_count.__setitem__("n", auth_count["n"] + 1),
            progress=lambda st: progress_events.append(st),
        )
        self.assertEqual(len(segments), 1)
        self.assertEqual(segments[0].text, "Docling转换成功正文")
        # 503 重试只重查 poll，绝不重发 POST
        self.assertEqual(sum(1 for m, _ in calls if m == "POST"), 1)
        self.assertGreaterEqual(auth_count["n"], 4)
        self.assertEqual(progress_events[-1]["state"], "RESULT_READ")

        # 防止盲目重发：previous 为 SUBMITTING / UNKNOWN 时抛出 409 DOCLING_SUBMISSION_UNKNOWN
        for state in ("SUBMITTING", "UNKNOWN"):
            with self.assertRaises(SessionError) as ctx:
                parser.parse(b"%PDF", "a.pdf", "application/pdf", previous={"engine": "DOCLING", "state": state})
            self.assertEqual(ctx.exception.status, 409)
            self.assertEqual(ctx.exception.code, "DOCLING_SUBMISSION_UNKNOWN")

            with self.assertRaises(SessionError) as ctx2:
                check_docling_retry_state({"engine": "DOCLING", "state": state})
            self.assertEqual(ctx2.exception.code, "DOCLING_SUBMISSION_UNKNOWN")

        # 已有 taskId 但 endpoint 变化报 409 DOCLING_ENDPOINT_CHANGED
        with self.assertRaises(SessionError) as ctx:
            parser.parse(
                b"%PDF",
                "a.pdf",
                "application/pdf",
                previous={"engine": "DOCLING", "taskId": "task-123", "endpoint": "https://other.local/docling", "state": "started"},
            )
        self.assertEqual(ctx.exception.status, 409)
        self.assertEqual(ctx.exception.code, "DOCLING_ENDPOINT_CHANGED")

        # poll 404 Task not found -> DOCLING_TASK_MISSING
        missing_client = httpx.Client(
            transport=httpx.MockTransport(lambda _r: httpx.Response(404, json={"detail": "Task not found"}))
        )
        missing_parser = DoclingParser(settings, http_client=missing_client, sleep_fn=lambda _s: None)
        with self.assertRaises(SessionError) as ctx:
            missing_parser.parse(
                b"%PDF",
                "a.pdf",
                "application/pdf",
                previous={"engine": "DOCLING", "taskId": "gone-1", "endpoint": settings.base_url, "state": "started", "options": {}},
            )
        self.assertEqual(ctx.exception.code, "DOCLING_TASK_MISSING")

        # 响应超过 max_response_bytes 直接报 DOCUMENT_LIMIT_EXCEEDED 不重试
        big_client = httpx.Client(
            transport=httpx.MockTransport(
                lambda req: httpx.Response(200, json={"task_status": "success"})
                if "/poll/" in req.url.path
                else httpx.Response(200, content=b"x" * 200)
            )
        )
        big_parser = DoclingParser(settings, max_response_bytes=50, http_client=big_client, sleep_fn=lambda _s: None)
        with self.assertRaises(SessionError) as ctx:
            big_parser.parse(
                b"%PDF",
                "a.pdf",
                "application/pdf",
                previous={"engine": "DOCLING", "taskId": "t-big", "endpoint": settings.base_url, "state": "started", "options": {}},
            )
        self.assertEqual(ctx.exception.code, "DOCUMENT_LIMIT_EXCEEDED")

        # result 410 -> DOCLING_RESULT_MISSING；连接未建立 -> DOCLING_UNAVAILABLE + NOT_SUBMITTED
        gone_client = httpx.Client(
            transport=httpx.MockTransport(
                lambda req: httpx.Response(200, json={"task_status": "success"})
                if "/poll/" in req.url.path
                else httpx.Response(410, text="gone")
            )
        )
        gone_parser = DoclingParser(settings, http_client=gone_client, sleep_fn=lambda _s: None)
        with self.assertRaises(SessionError) as ctx:
            gone_parser.parse(
                b"%PDF",
                "a.pdf",
                "application/pdf",
                previous={"engine": "DOCLING", "taskId": "t-gone", "endpoint": settings.base_url, "state": "started", "options": {}},
            )
        self.assertEqual(ctx.exception.code, "DOCLING_RESULT_MISSING")

        def raise_connect(_req):
            raise httpx.ConnectError("refused")

        unavail_events: list[dict] = []
        unavail_parser = DoclingParser(settings, http_client=httpx.Client(transport=httpx.MockTransport(raise_connect)), sleep_fn=lambda _s: None)
        with self.assertRaises(SessionError) as ctx:
            unavail_parser.parse(b"%PDF", "a.pdf", "application/pdf", progress=lambda st: unavail_events.append(st))
        self.assertEqual(ctx.exception.code, "DOCLING_UNAVAILABLE")
        self.assertEqual(unavail_events[-1]["state"], "NOT_SUBMITTED")


# =============================================================================
# 3. 多向量连接与凭证隔离测试
# =============================================================================


class InMemoryCredentialStore:
    def __init__(self):
        self.data: dict[str, str] = {}

    def save(self, _engine, name: str, encrypted_value: str) -> None:
        self.data[name] = encrypted_value

    def find(self, _engine, name: str) -> str | None:
        return self.data.get(name)


class FakePgCursor:
    def __init__(self, state: dict):
        self.state = state
        self.rows = []
        self.rowcount = 1

    def __enter__(self):
        return self

    def __exit__(self, *_args):
        return False

    def execute(self, sql: str, params=None):
        self.state["sqls"].append((sql, params))
        if "FROM pg_catalog.pg_extension" in sql:
            self.rows = [(self.state["ext_schema"],)] if self.state["ext_schema"] else []
        elif "FROM pg_catalog.pg_class" in sql:
            self.rows = [("r",)] if self.state["table_exists"] else []
        elif "FROM pg_catalog.pg_attribute" in sql:
            self.rows = [
                ("id", "uuid", "pg_catalog", -1, True),
                ("document_id", "varchar", "pg_catalog", 132, True),
                ("source_version", "int8", "pg_catalog", -1, True),
                ("vector", "vector", self.state["ext_schema"], self.state["table_dim"], True),
            ]
        elif "FROM pg_catalog.pg_index" in sql:
            self.rows = [(True,)]
        elif sql.startswith("CREATE TABLE"):
            self.state["table_exists"] = True
            self.rows = []
        elif sql.startswith("INSERT INTO"):
            pid, doc_id, ver, vec_lit = params
            self.state["points"][pid] = (doc_id, ver, vec_lit)
            self.rowcount = 1
        elif "AS point_count" in sql:
            doc_id, ver = params
            cnt = sum(1 for d, v, _ in self.state["points"].values() if d == doc_id and v == ver)
            self.rows = [(cnt,)]
        elif "OPERATOR(" in sql:
            _, doc_id, ver, top_k = params
            matched = [(pid, 0.92) for pid, (d, v, _) in self.state["points"].items() if d == doc_id and v == ver]
            self.rows = matched[:top_k]
        elif sql.startswith("DROP TABLE"):
            self.state["table_exists"] = False
            self.state["points"].clear()

    def fetchone(self):
        return self.rows[0] if self.rows else None

    def fetchall(self):
        return list(self.rows)


class FakePgConnection:
    def __init__(self, state: dict):
        self.state = state

    def cursor(self):
        return FakePgCursor(self.state)

    def commit(self):
        self.state["commits"] += 1

    def rollback(self):
        self.state["rollbacks"] += 1

    def close(self):
        pass


class VectorCredentialsAndGatewayTests(unittest.TestCase):
    def test_aes256_gcm_nist_vector_and_aad_isolation(self):
        # NIST SP 800-38D Test Case 16 (AES-256-GCM with AAD)
        key = bytes.fromhex("feffe9928665731c6d6a8f9467308308feffe9928665731c6d6a8f9467308308")
        nonce = bytes.fromhex("cafebabefacedbaddecaf888")
        plaintext = bytes.fromhex(
            "d9313225f88406e5a55909c5aff5269a"
            "86a7a9531534f7da2e4c303d8a318a72"
            "1c3c0c95956809532fcf0e2449a6b525"
            "b16aedf5aa0de657ba637b39"
        )
        aad = bytes.fromhex("feedfacedeadbeeffeedfacedeadbeefabaddad2")
        expected_ct = bytes.fromhex(
            "522dc1f099567d07f47f37a32a84427d"
            "643a8cdcbfe5c0c97598a2bd2555d1aa"
            "8cb08e48590dbb3da7b08b1056828838"
            "c5f61e6393ba7a0abcc9f662"
        )
        expected_tag = bytes.fromhex("76fc6ece0f4e1768cddf8853bb2d551b")

        from service.vector_credentials import _pure_aes256_gcm_decrypt, _pure_aes256_gcm_encrypt

        ct_tag = _pure_aes256_gcm_encrypt(key, nonce, plaintext, aad)
        self.assertEqual(ct_tag[:-16], expected_ct)
        self.assertEqual(ct_tag[-16:], expected_tag)
        self.assertEqual(_pure_aes256_gcm_decrypt(key, nonce, ct_tag, aad), plaintext)

        cipher = CredentialCipher(base64.b64encode(key).decode("ascii"))
        enc = cipher.encrypt("KNOWLEDGE_VECTOR:k1", "my-secret-value")
        self.assertTrue(enc.startswith("v1:"))
        self.assertEqual(cipher.decrypt("KNOWLEDGE_VECTOR:k1", enc), "my-secret-value")
        # 通用 AAD 不能解开专用密文
        with self.assertRaises(SessionError) as ctx:
            cipher.decrypt("k1", enc)
        self.assertEqual(ctx.exception.code, "SECRET_DECRYPTION_FAILED")

    def test_endpoint_validation_and_credential_http_route(self):
        # HTTP 端点校验与规范化等价
        validate_vector_endpoint("QDRANT", "https://Vector.Example.com:443/sub/")
        self.assertEqual(
            endpoint_identity("QDRANT", "https://Vector.Example.com:443/sub/"),
            endpoint_identity("QDRANT", "https://vector.example.com/sub"),
        )
        # PGVECTOR 合法 sslmode 与 jdbc 等价
        validate_vector_endpoint("PGVECTOR", "jdbc:postgresql://db.local:5432/kb?sslmode=require")
        self.assertEqual(
            target_digest("PGVECTOR", "jdbc:postgresql://db.local:5432/kb?sslmode=require"),
            target_digest("PGVECTOR", "postgresql://db.local/kb?sslmode=require"),
        )
        # 改变 sslmode 会改变目标摘要
        self.assertNotEqual(
            target_digest("PGVECTOR", "postgresql://db.local/kb?sslmode=require"),
            target_digest("PGVECTOR", "postgresql://db.local/kb?sslmode=disable"),
        )
        # 非法端点拒绝
        for vt, bad_url in (
            ("QDRANT", "https://user:pass@q.local:6333"),
            ("QDRANT", "https://q.local:6333?a=1"),
            ("PGVECTOR", "postgresql://db.local/kb?sslmode=bogus"),
            ("PGVECTOR", "postgresql://user:pw@db.local/kb"),
        ):
            with self.assertRaises(SessionError):
                validate_vector_endpoint(vt, bad_url)

        # HTTP 控制器测试
        key = base64.b64encode(b"0123456789abcdef0123456789abcdef").decode("ascii")
        cipher = CredentialCipher(key)
        store = InMemoryCredentialStore()
        current_actor = {"actor": make_actor(capabilities=["RESOURCE_CREATE"])}

        app = FastAPI()
        router = APIRouter(prefix="/api")
        mount_vector_credentials(router, FakeEngine(), lambda _req: current_actor["actor"], make_error_handler(), cipher=cipher, store=store)
        app.include_router(router)
        client = TestClient(app)

        with patch("service.vector_credentials.audit"):
            resp = client.post(
                "/api/knowledge-vector-credentials",
                json={"vectorType": "QDRANT", "vectorUrl": "https://qdrant.local:6333", "value": "qdrant-key-123"},
            )
            self.assertEqual(resp.status_code, 200)
            ref = resp.json()["credentialRef"]
            self.assertTrue(ref.startswith(f"DB:knowledge.vector.{target_digest('QDRANT', 'https://qdrant.local:6333')}."))
            validate_vector_reference(ref, "QDRANT", "https://qdrant.local:6333/")
            validate_vector_config({"vectorMode": "CUSTOM", "vectorType": "QDRANT", "vectorUrl": "https://qdrant.local:6333", "vectorCredentialRef": ref})

            # 跨地址转发必须拒绝
            with self.assertRaises(SessionError) as ctx:
                validate_vector_reference(ref, "QDRANT", "https://evil.local:6333")
            self.assertEqual(ctx.exception.code, "VECTOR_CREDENTIAL_TARGET_MISMATCH")

            # 运行时按绑定目标解密成功
            plain = resolve_vector_credential(
                FakeEngine(),
                {"vectorType": "QDRANT", "qdrantUrl": "https://qdrant.local:6333", "qdrantCredentialRef": ref},
                cipher=cipher,
                store=store,
            )
            self.assertEqual(plain, "qdrant-key-123")

            # API Key 拒绝 403
            current_actor["actor"] = make_actor(user_id="api-key:k1", api_key_id="k1", admin=True)
            resp_key = client.post(
                "/api/knowledge-vector-credentials",
                json={"vectorType": "QDRANT", "vectorUrl": "https://qdrant.local:6333", "value": "k"},
            )
            self.assertEqual(resp_key.status_code, 403)

            # PGVECTOR 账户 JSON 校验
            current_actor["actor"] = make_actor(capabilities=["RESOURCE_CREATE"])
            bad_pg = client.post(
                "/api/knowledge-vector-credentials",
                json={"vectorType": "PGVECTOR", "vectorUrl": "postgresql://pg.local/kb", "value": "not-json"},
            )
            self.assertEqual(bad_pg.status_code, 400)
            ok_pg = client.post(
                "/api/knowledge-vector-credentials",
                json={"vectorType": "PGVECTOR", "vectorUrl": "postgresql://pg.local/kb", "value": json.dumps({"username": "kb_user", "password": ""})},
            )
            self.assertEqual(ok_pg.status_code, 200)
            cred = validate_postgres_credential(json.dumps({"username": "kb_user", "password": ""}))
            self.assertEqual(cred, PostgresCredential("kb_user", ""))

        # 默认连接变化报 409 VECTOR_CREDENTIAL_CHANGED
        default_settings = KnowledgeVectorSettings(default_type="QDRANT", default_url="https://new.q.local", default_api_key="k-new")
        with self.assertRaises(SessionError) as ctx:
            default_settings.resolve_credential(
                {"vectorType": "QDRANT", "qdrantUrl": "https://old.q.local", "qdrantCredentialRef": "CONFIG:knowledge.vector"},
                custom_resolver=lambda _: "",
            )
        self.assertEqual(ctx.exception.status, 409)
        self.assertEqual(ctx.exception.code, "VECTOR_CREDENTIAL_CHANGED")

    def test_all_five_vector_backends_protocol(self):
        point_id = str(uuid4())
        collection = "newplatform_k_test_gen1"
        sample_point = {"id": point_id, "vector": [0.1, 0.2, 0.3], "payload": {"documentId": "doc-1", "sourceVersion": 1}}

        # 1) QDRANT + 2) MILVUS + 3) WEAVIATE + 4) ELASTICSEARCH
        def mock_http(request: httpx.Request) -> httpx.Response:
            host = request.url.host
            path = request.url.path
            if host == "qdrant.local":
                self.assertEqual(request.headers.get("api-key"), "q-token")
                if request.method == "GET" and path == f"/collections/{collection}":
                    return httpx.Response(404)
                if request.method == "PUT" and path == f"/collections/{collection}":
                    return httpx.Response(200, json={"status": "ok", "result": True})
                if path == f"/collections/{collection}/points":
                    return httpx.Response(200, json={"status": "ok", "result": {"status": "completed"}})
                if path == f"/collections/{collection}/points/count":
                    return httpx.Response(200, json={"status": "ok", "result": {"count": 1}})
                if path == f"/collections/{collection}/points/search":
                    return httpx.Response(200, json={"status": "ok", "result": [{"id": point_id, "score": 0.88}]})
                if request.method == "DELETE":
                    return httpx.Response(200, json={"status": "ok", "result": True})
            elif host == "milvus.local":
                self.assertEqual(request.headers.get("Authorization"), "Bearer m-token")
                if path.endswith("/has"):
                    return httpx.Response(200, json={"code": 0, "data": {"has": False}})
                if path.endswith("/create") or path.endswith("/load") or path.endswith("/drop"):
                    return httpx.Response(200, json={"code": 0, "data": {}})
                if path.endswith("/upsert"):
                    return httpx.Response(200, json={"code": 0, "data": {"upsertCount": 1}})
                if path.endswith("/search"):
                    return httpx.Response(200, json={"code": 0, "data": [{"id": point_id, "distance": 0.77}]})
            elif host == "weaviate.local":
                self.assertEqual(request.headers.get("Authorization"), "Bearer w-token")
                if request.method == "GET" and "/v1/schema/" in path:
                    return httpx.Response(404)
                if request.method == "POST" and path == "/v1/schema":
                    return httpx.Response(200, json={"class": "N" + collection[1:]})
                if path == "/v1/batch/objects":
                    return httpx.Response(200, json=[{"id": point_id, "result": {"status": "SUCCESS"}}])
                if path == "/v1/graphql":
                    cname = "N" + collection[1:]
                    return httpx.Response(
                        200,
                        json={"data": {"Get": {cname: [{"_additional": {"id": point_id, "distance": 0.2}}]}}},
                    )
                if request.method == "DELETE":
                    return httpx.Response(200, content=b"")
            elif host == "es.local":
                self.assertEqual(request.headers.get("Authorization"), "ApiKey es-key")
                if request.method == "GET" and path.endswith("/_mapping"):
                    return httpx.Response(404)
                if request.method == "PUT" and path == f"/{collection}":
                    return httpx.Response(200, json={"acknowledged": True, "shards_acknowledged": True, "index": collection})
                if path == f"/{collection}/_bulk":
                    return httpx.Response(
                        200,
                        json={"errors": False, "items": [{"index": {"_id": point_id, "_index": collection, "status": 201}}]},
                    )
                if path == f"/{collection}/_count":
                    return httpx.Response(200, json={"_shards": {"failed": 0}, "count": 1})
                if path == f"/{collection}/_search":
                    return httpx.Response(
                        200,
                        json={"timed_out": False, "_shards": {"failed": 0}, "hits": {"hits": [{"_id": point_id, "_score": 1.65}]}},
                    )
                if request.method == "DELETE":
                    return httpx.Response(200, json={"acknowledged": True})
            return httpx.Response(500)

        http_client = httpx.Client(transport=httpx.MockTransport(mock_http))
        for vtype, url, api_key, expected_score in (
            ("QDRANT", "https://qdrant.local", "q-token", 0.88),
            ("MILVUS", "https://milvus.local", "m-token", 0.77),
            ("WEAVIATE", "https://weaviate.local", "w-token", 0.8),
            ("ELASTICSEARCH", "https://es.local", "es-key", 0.65),
        ):
            settings = KnowledgeVectorSettings(default_type=vtype, default_url=url, default_api_key=api_key)
            gw = VectorStoreGateway(settings=settings, http_client=http_client)
            cfg = settings.resolve({})
            gw.create(cfg, collection, 3)
            gw.upsert(cfg, collection, [sample_point])
            hits = gw.search(cfg, collection, [0.1, 0.2, 0.3], "doc-1", 1, 5)
            self.assertEqual(len(hits), 1)
            self.assertEqual(hits[0]["id"], point_id)
            self.assertAlmostEqual(hits[0]["score"], expected_score, places=4)
            gw.delete(cfg, collection)

        # 5) PGVECTOR（非 public 扩展 schema + 62字节表名 + 维度校验）
        self.assertEqual(len(pgvector_table_name(collection)), 62)
        pg_state = {"ext_schema": "extensions", "table_exists": False, "table_dim": 3, "points": {}, "sqls": [], "commits": 0, "rollbacks": 0}
        pg_settings = KnowledgeVectorSettings(default_type="PGVECTOR", default_url="postgresql://pg.local:5432/vec?sslmode=require", default_username="u1", default_password="p1")
        pg_gw = VectorStoreGateway(settings=pg_settings, pg_connect_fn=lambda _u, _c: FakePgConnection(pg_state))
        pg_cfg = pg_settings.resolve({})
        pg_gw.create(pg_cfg, collection, 3)
        pg_gw.upsert(pg_cfg, collection, [sample_point])
        self.assertEqual(pg_gw.count(pg_cfg, collection, "doc-1", 1), 1)
        pg_hits = pg_gw.search(pg_cfg, collection, [0.1, 0.2, 0.3], "doc-1", 1, 5)
        self.assertEqual(pg_hits[0]["id"], point_id)
        # 维度不匹配报 409 VECTOR_DIMENSION_MISMATCH
        with self.assertRaises(SessionError) as ctx:
            pg_gw.create(pg_cfg, collection, 8)
        self.assertEqual(ctx.exception.status, 409)
        self.assertEqual(ctx.exception.code, "VECTOR_DIMENSION_MISMATCH")
        pg_gw.delete(pg_cfg, collection)
        self.assertFalse(pg_state["table_exists"])


# =============================================================================
# 4. 知识图谱 CRUD / 权限边界 / 路径查询 / 流式抽取与重建测试
# =============================================================================


class InMemoryGraphRepository(GraphRepository):
    def __init__(self):
        self.documents: dict[str, dict] = {}
        self.chunks: dict[tuple[str, str], list[dict]] = {}
        self.sources: dict[str, dict] = {}
        self.entities: dict[str, dict] = {}
        self.relations: dict[str, dict] = {}
        self.versions: list[dict] = []
        self.extractions: dict[str, dict] = {}

    def find_document(self, _db, document_id: str):
        return self.documents.get(document_id)

    def documents_by_resources(self, _db, resource_ids):
        rset = set(resource_ids)
        return [d for d in self.documents.values() if d["resourceId"] in rset]

    def chunks_by_generation(self, _db, document_id: str, generation: str):
        return list(self.chunks.get((document_id, generation), []))

    def find_source(self, _db, source_id: str):
        return self.sources.get(source_id)

    def find_text_source_by_hash(self, _db, graph_id: str, content_hash: str):
        return next((s for s in self.sources.values() if s["resourceId"] == graph_id and s["contentHash"] == content_hash), None)

    def sources_by_graph(self, _db, graph_id: str):
        return [s for s in self.sources.values() if s["resourceId"] == graph_id]

    def create_source(self, _db, source_id: str, owner_id: str, graph_id: str, data):
        rec = {**dict(data), "id": source_id, "ownerId": owner_id, "resourceId": graph_id}
        self.sources[source_id] = rec
        return rec

    def entities_by_graph(self, _db, graph_id: str):
        return [dict(e) for e in self.entities.values() if e["resourceId"] == graph_id]

    def get_entity(self, _db, entity_id: str):
        return dict(self.entities[entity_id]) if entity_id in self.entities else None

    def save_entity(self, _db, entity_id: str, owner_id: str, graph_id: str, data):
        rec = {**dict(data), "id": entity_id, "ownerId": owner_id, "resourceId": graph_id}
        self.entities[entity_id] = rec
        return dict(rec)

    def delete_entity(self, _db, entity_id: str):
        self.entities.pop(entity_id, None)

    def relations_by_graph(self, _db, graph_id: str):
        return [dict(r) for r in self.relations.values() if r["resourceId"] == graph_id]

    def get_relation(self, _db, relation_id: str):
        return dict(self.relations[relation_id]) if relation_id in self.relations else None

    def save_relation(self, _db, relation_id: str, owner_id: str, graph_id: str, data):
        rec = {**dict(data), "id": relation_id, "ownerId": owner_id, "resourceId": graph_id}
        self.relations[relation_id] = rec
        return dict(rec)

    def delete_relation(self, _db, relation_id: str):
        self.relations.pop(relation_id, None)

    def archive_version(self, _db, record):
        self.versions.append(dict(record))

    def versions_by_graph(self, _db, graph_id: str):
        return [dict(v) for v in reversed(self.versions) if v["resourceId"] == graph_id]

    def extractions_by_graph(self, _db, graph_id: str):
        return [dict(op) for op in self.extractions.values() if op["resourceId"] == graph_id]

    def save_extraction(self, _db, extraction_id: str, owner_id: str, graph_id: str, data):
        rec = {**dict(data), "id": extraction_id, "ownerId": owner_id, "resourceId": graph_id}
        self.extractions[extraction_id] = rec
        return dict(rec)


class GraphServiceAndControllerTests(unittest.TestCase):
    def test_graph_crud_permissions_query_and_sse_rebuild(self):
        repo = InMemoryGraphRepository()
        repo.documents["doc-ok"] = {"id": "doc-ok", "resourceId": "kb-ok", "sourceVersion": 1, "fileId": "f-ok", "activeGeneration": "g-1", "jobId": "g-1"}
        repo.documents["doc-secret"] = {"id": "doc-secret", "resourceId": "kb-secret", "sourceVersion": 1, "fileId": "f-sec", "activeGeneration": "g-2", "jobId": "g-2"}
        repo.chunks[("doc-ok", "g-1")] = [
            {"id": "p1", "text": "深圳能源投资光伏电站", "sourceVersion": 1, "fileId": "f-ok", "chunkRole": "PARENT"},
            {"id": "c1", "text": "子块不重复拼入", "sourceVersion": 1, "fileId": "f-ok", "chunkRole": "CHILD"},
        ]

        rows = {
            "graph-1": {"id": "graph-1", "resource_type": "GRAPH", "draft_id": "d-g1", "published_version": 0, "published_revision_id": None},
            "kb-ok": {"id": "kb-ok", "resource_type": "KNOWLEDGE", "draft_id": "d-k1", "published_version": 1, "published_revision_id": "kb-ok:1"},
            "kb-secret": {"id": "kb-secret", "resource_type": "KNOWLEDGE", "draft_id": "d-k2", "published_version": 1, "published_revision_id": "kb-secret:1"},
            "model-1": {"id": "model-1", "resource_type": "MODEL", "draft_id": "d-m1", "published_version": 1, "published_revision_id": "model-1:1"},
        }
        snaps = {
            "d-g1": {"type": "GRAPH", "config": {"extractionModelId": "model-1"}, "bindings": ["kb-ok", "kb-secret"]},
            "model-1:1": {"type": "MODEL", "config": {"model": "qwen-plus"}},
        }
        # 当前用户对 kb-ok 只有 USE，没有 VIEW（测试知识 USE 与原文 VIEW 严格分离）
        perms = {
            "graph-1": ["VIEW", "USE", "EDIT"],
            "kb-ok": ["USE"],
            "kb-secret": [],
            "model-1": ["USE"],
        }

        async def mock_extract_model(_cfg, _prompt, _hist):
            yield '{"entities":[{"key":"e1","name":"深圳能源","type":"ORG","properties":{}},'
            yield '{"key":"e2","name":"光伏电站","type":"PROJECT","properties":{}}],'
            yield '"relations":[{"from":"e1","to":"e2","type":"INVESTS","properties":{}}]}'

        app = FastAPI()
        router = APIRouter(prefix="/api")
        actor = make_actor()
        mount_graphs(router, FakeEngine(), lambda _req: actor, make_error_handler(), text_model=mock_extract_model, repo=repo)
        app.include_router(router)
        client = TestClient(app)

        def fake_actions(_db, _row, _actor, rid):
            return list(perms.get(rid, []))

        def fake_require(_db, row, _actor, rid, action):
            if row is None:
                raise SessionError(404, "NOT_FOUND", "不存在")
            if action not in perms.get(rid, []):
                raise SessionError(403, "PERMISSION_DENIED", "无权")
            return perms[rid]

        with patch("service.graphs.directory_row", side_effect=lambda _db, rid: rows.get(rid)), \
             patch("service.graphs.snapshots", side_effect=lambda _db, ids: {i: snaps[i] for i in ids if i in snaps}), \
             patch("service.graphs.current_actions", side_effect=fake_actions), \
             patch("service.graphs.require", side_effect=fake_require), \
             patch("service.graphs.lock"), \
             patch("service.graphs.audit"):

            # 1) 创建人工实体与关系
            r1 = client.post("/api/graphs/graph-1/entities", json={"name": "人工实体A", "type": "ORG", "sourceIds": ["doc-ok"]})
            self.assertEqual(r1.status_code, 200)
            manual_id = r1.json()["id"]

            r2 = client.post("/api/graphs/graph-1/entities", json={"name": "人工实体B", "type": "ORG", "sourceIds": ["doc-ok"]})
            ent_b_id = r2.json()["id"]

            # 无权来源 kb-secret 拒绝创建
            r_deny = client.post("/api/graphs/graph-1/entities", json={"name": "越权", "type": "ORG", "sourceIds": ["doc-secret"]})
            self.assertEqual(r_deny.status_code, 403)

            # 注入一条来源为 doc-secret 的实体与跨权关系，验证 data() 彻底过滤且无悬空关系
            repo.entities["e-hidden"] = {"id": "e-hidden", "resourceId": "graph-1", "ownerId": "other", "name": "机密实体", "type": "SECRET", "properties": {}, "sourceIds": ["doc-secret"], "sourceVersions": {}, "extractionId": "", "version": 1}
            repo.relations["r-hidden"] = {"id": "r-hidden", "resourceId": "graph-1", "ownerId": "other", "fromId": manual_id, "toId": "e-hidden", "name": "LINKS", "type": "LINKS", "properties": {}, "sourceIds": ["doc-ok"], "sourceVersions": {}, "extractionId": "", "version": 1}

            rel_resp = client.post("/api/graphs/graph-1/relations", json={"fromId": manual_id, "toId": ent_b_id, "type": "COOPERATES", "sourceIds": ["doc-ok"]})
            self.assertEqual(rel_resp.status_code, 200)
            rel_id = rel_resp.json()["id"]

            # 读取图数据：机密实体和悬空关系均不可见
            data_resp = client.get("/api/graphs/graph-1/data")
            self.assertEqual(data_resp.status_code, 200)
            entity_ids = [e["id"] for e in data_resp.json()["entities"]]
            relation_ids = [r["id"] for r in data_resp.json()["relations"]]
            self.assertNotIn("e-hidden", entity_ids)
            self.assertNotIn("r-hidden", relation_ids)
            self.assertIn(rel_id, relation_ids)

            # 2) 来源查看：对 kb-ok 仅有 USE 无 VIEW -> 返回 403；赋予 VIEW 后返回下载引用
            src_deny = client.get("/api/graphs/graph-1/sources/doc-ok")
            self.assertEqual(src_deny.status_code, 403)
            perms["kb-ok"].append("VIEW")
            src_ok = client.get("/api/graphs/graph-1/sources/doc-ok")
            self.assertEqual(src_ok.status_code, 200)
            self.assertEqual(src_ok.json()["downloadUrl"], "/api/files/f-ok/download")

            # 3) 起终点路径查询
            q_resp = client.post("/api/graphs/graph-1/query", json={"startId": manual_id, "endId": ent_b_id, "maxDepth": 2})
            self.assertEqual(q_resp.status_code, 200)
            self.assertEqual(q_resp.json()["paths"], [[manual_id, ent_b_id]])

            # 4) SSE 流式抽取 + 重建（保留人工实体，替换旧模型抽取实体）
            ext_resp = client.post("/api/graphs/graph-1/extract", json={"documentId": "doc-ok"})
            self.assertEqual(ext_resp.status_code, 200)
            self.assertIn("event: graph.accepted", ext_resp.text)
            self.assertIn("event: graph.completed", ext_resp.text)
            extracted_before = [e["id"] for e in repo.entities.values() if e["extractionId"]]
            self.assertEqual(len(extracted_before), 2)

            reb_resp = client.post("/api/graphs/graph-1/rebuild", json={"documentId": "doc-ok"})
            self.assertEqual(reb_resp.status_code, 200)
            self.assertIn("event: graph.completed", reb_resp.text)
            # 人工实体完好保留，旧模型抽取实体已被替换为新一轮
            self.assertIn(manual_id, repo.entities)
            for old_eid in extracted_before:
                self.assertNotIn(old_eid, repo.entities)

            # 5) 实体合并 + 版本分页 + 统计
            merge_resp = client.post(f"/api/graphs/graph-1/entities/{manual_id}/merge", json={"sourceId": ent_b_id})
            self.assertEqual(merge_resp.status_code, 200)
            self.assertEqual(merge_resp.json()["version"], 2)
            self.assertNotIn(ent_b_id, repo.entities)

            ver_resp = client.get("/api/graphs/graph-1/versions?page=1&pageSize=10")
            self.assertEqual(ver_resp.status_code, 200)
            self.assertGreaterEqual(ver_resp.json()["total"], 2)

            stat_resp = client.get("/api/graphs/graph-1/statistics")
            self.assertEqual(stat_resp.status_code, 200)
            self.assertEqual(stat_resp.json()["extractedSourceCount"], 1)
            self.assertEqual(stat_resp.json()["extractionCoverage"], 100.0)


# =============================================================================
# 5. 个人文件增强（虚拟目录 / Range / HTML 水印）与个人长期记忆测试
# =============================================================================


class InMemoryPersonalFileRepo(PersonalFileRepository):
    def __init__(self):
        self.folders: dict[str, dict] = {}
        self.files: dict[str, dict] = {}
        self.refs: dict[str, list[str]] = {}

    def list_folders_by_owner(self, _db, owner_id: str):
        owned = {fid: f for fid, f in self.folders.items() if f["ownerId"] == owner_id}

        def path_of(fid: str) -> str:
            node = owned[fid]
            pid = node.get("parentId")
            return path_of(pid) + "/" + node["name"] if pid and pid in owned else node["name"]

        out = [{**f, "path": path_of(fid)} for fid, f in owned.items()]
        out.sort(key=lambda x: x["path"])
        return out

    def get_folder(self, db, folder_id: str):
        f = self.folders.get(folder_id)
        if not f:
            return None
        for item in self.list_folders_by_owner(db, f["ownerId"]):
            if item["id"] == folder_id:
                return item
        return None

    def ensure_folders(self, _db, owner_id: str, directory: str):
        if not directory:
            return None
        parent_id = None
        for part in directory.split("/"):
            found = next(
                (fid for fid, f in self.folders.items() if f["ownerId"] == owner_id and f["parentId"] == parent_id and f["name"] == part),
                None,
            )
            if found is None:
                found = str(uuid4())
                self.folders[found] = {"id": found, "ownerId": owner_id, "parentId": parent_id, "name": part}
            parent_id = found
        return parent_id

    def move_folder_row(self, _db, folder_id: str, new_parent_id: str | None, new_name: str):
        self.folders[folder_id]["parentId"] = new_parent_id
        self.folders[folder_id]["name"] = new_name

    def delete_folder_row(self, _db, folder_id: str):
        self.folders.pop(folder_id, None)

    def get_file(self, _db, file_id: str):
        return dict(self.files[file_id]) if file_id in self.files else None

    def list_files_by_owner(self, _db, owner_id: str):
        return [dict(f) for f in self.files.values() if f["owner_principal_id"] == owner_id]

    def save_personal_entry(self, _db, owner_id: str, file_id: str, folder_id: str | None, display_name: str, lifecycle: str, updated_at: str):
        self.files[file_id]["folder_id"] = folder_id
        self.files[file_id]["display_name"] = display_name
        self.files[file_id]["placement_lifecycle"] = lifecycle
        self.files[file_id]["placement_updated_at_iso"] = updated_at

    def delete_file_object(self, _db, file_id: str):
        self.files.pop(file_id, None)

    def reference_kinds(self, _db, file_row):
        return list(self.refs.get(file_row["id"], []))


class InMemoryMemoryRepo(MemoryRepository):
    def __init__(self):
        self.memories: dict[str, dict] = {}
        self.audits: list[dict] = []
        self.jobs: dict[str, dict] = {}

    def list_memories(self, _db, owner_id: str):
        return [dict(m) for m in self.memories.values() if m["ownerId"] == owner_id]

    def find_memory(self, _db, memory_id: str):
        return dict(self.memories[memory_id]) if memory_id in self.memories else None

    def save_memory(self, _db, memory):
        self.memories[memory["id"]] = dict(memory)
        return dict(memory)

    def create_audit(self, _db, owner_id: str, memory_id: str, action: str, content_hash: str):
        self.audits.append({"ownerId": owner_id, "memoryId": memory_id, "action": action, "contentHash": content_hash})

    def save_vector_job(self, _db, job):
        self.jobs[job["id"]] = dict(job)
        return dict(job)

    def list_jobs_by_owner(self, _db, owner_id: str):
        return [dict(j) for j in self.jobs.values() if j["ownerId"] == owner_id]

    def list_jobs_by_memory(self, _db, memory_id: str):
        return [dict(j) for j in self.jobs.values() if j["memoryId"] == memory_id]


class PersonalFilesAndMemoryTests(unittest.TestCase):
    def test_html_watermark_and_http_range_preserve_original(self):
        # 1) HTML 动态水印（GBK + XSS 转义 + 北京时间 + 不修改原件）
        original_html = '<html><head><meta charset="gbk"></head><body><h1>报告正文</h1></body></html>'.encode("gbk")
        original_sha = sha256(original_html).hexdigest()
        fixed_utc = datetime(2026, 11, 5, 1, 2, 3, tzinfo=timezone.utc)  # 北京时间 2026-11-05 09:02:03

        marked, content_type = inject_html_watermark(original_html, "张<三>", "text/html", now=fixed_utc)
        self.assertIn("gbk", content_type.lower())
        decoded = marked.decode("gbk")
        self.assertIn("张&lt;三&gt;  2026-11-05 09:02:03", decoded)
        self.assertEqual(decoded.count("<span>张&lt;三&gt;  2026-11-05 09:02:03</span>"), 64)
        self.assertLess(decoded.index("newplatform-html-watermark"), decoded.index("</body>"))
        # 原件字节完全不变
        self.assertEqual(sha256(original_html).hexdigest(), original_sha)

        # 2) HTTP Range 解析
        self.assertEqual(parse_http_range("bytes=0-3", 10), (0, 3))
        self.assertEqual(parse_http_range("bytes=6-", 10), (6, 9))
        self.assertEqual(parse_http_range("bytes=-4", 10), (6, 9))
        self.assertIsNone(parse_http_range(None, 10))

        # 3) render_enhanced_file_response：HTML 沙箱预览 CSP + 音视频 206 Range / 416
        actor = make_actor(user_id="u-1", display_name="李四")
        html_file = {
            "id": "f-html",
            "owner_principal_id": "u-1",
            "name": "report.html",
            "display_name": "report.html",
            "mime_type": "text/html",
            "storage_backend": "database",
            "object_key": "obj-html",
            "size_bytes": len(original_html),
            "sha256": original_sha,
        }
        mp4_raw = b"0123456789ABCDEF"
        mp4_file = {
            "id": "f-mp4",
            "owner_principal_id": "u-1",
            "name": "demo.mp4",
            "display_name": "demo.mp4",
            "mime_type": "video/mp4",
            "storage_backend": "database",
            "object_key": "obj-mp4",
            "size_bytes": len(mp4_raw),
            "sha256": sha256(mp4_raw).hexdigest(),
        }
        files_map = {"f-html": html_file, "f-mp4": mp4_file}
        contents_map = {
            "obj-html": SimpleNamespace(content=original_html, size_bytes=len(original_html), sha256=original_sha),
            "obj-mp4": SimpleNamespace(content=mp4_raw, size_bytes=len(mp4_raw), sha256=sha256(mp4_raw).hexdigest()),
        }

        with patch("service.personal_files_and_memory.audit"):
            resp_html = render_enhanced_file_response(
                FakeEngine(),
                actor,
                "f-html",
                preview=True,
                now=fixed_utc,
                file_loader=lambda _db, fid: files_map.get(fid),
                content_loader=lambda _db, _k, obj: contents_map.get(obj),
            )
            self.assertEqual(resp_html.status_code, 200)
            self.assertIn("sandbox allow-scripts", resp_html.headers["content-security-policy"])
            self.assertIn("李四  2026-11-05 09:02:03", resp_html.body.decode("gbk"))
            # 存储原件未被修改
            self.assertEqual(contents_map["obj-html"].content, original_html)

            resp_206 = render_enhanced_file_response(
                FakeEngine(),
                actor,
                "f-mp4",
                preview=True,
                range_header="bytes=4-9",
                file_loader=lambda _db, fid: files_map.get(fid),
                content_loader=lambda _db, _k, obj: contents_map.get(obj),
            )
            self.assertEqual(resp_206.status_code, 206)
            self.assertEqual(resp_206.body, b"456789")
            self.assertEqual(resp_206.headers["content-range"], "bytes 4-9/16")
            self.assertEqual(resp_206.headers["accept-ranges"], "bytes")

            resp_416 = render_enhanced_file_response(
                FakeEngine(),
                actor,
                "f-mp4",
                preview=False,
                range_header="bytes=99-120",
                file_loader=lambda _db, fid: files_map.get(fid),
                content_loader=lambda _db, _k, obj: contents_map.get(obj),
            )
            self.assertEqual(resp_416.status_code, 416)
            self.assertEqual(resp_416.headers["content-range"], "bytes */16")

    def test_personal_folders_lifecycle_and_reference_retention(self):
        # 路径穿越校验
        for bad in ("/abs", "a/../b", "C:/win", "dir/", "a\x00b"):
            with self.assertRaises(SessionError):
                validate_relative_path(bad)
        with self.assertRaises(SessionError):
            validate_display_name("a/b.txt")

        file_repo = InMemoryPersonalFileRepo()
        memory_repo = InMemoryMemoryRepo()
        current_actor = {"actor": make_actor(user_id="user-a")}

        app = FastAPI()
        router = APIRouter(prefix="/api")
        mount_personal_files_and_memory(
            router, FakeEngine(), lambda _req: current_actor["actor"], make_error_handler(), file_repo=file_repo, memory_repo=memory_repo
        )
        app.include_router(router)
        client = TestClient(app)

        with patch("service.personal_files_and_memory.lock"), patch("service.personal_files_and_memory.audit"):
            # 创建多级虚拟目录
            f_resp = client.post("/api/file-folders", json={"path": "项目资料/2026"})
            self.assertEqual(f_resp.status_code, 200)
            folder_id = f_resp.json()["id"]
            self.assertEqual(f_resp.json()["path"], "项目资料/2026")

            # 禁止移入自身子目录 -> 409 CONFLICT
            bad_move = client.put(f"/api/file-folders/{folder_id}", json={"path": "项目资料/2026/子目录"})
            self.assertEqual(bad_move.status_code, 409)

            # 跨用户访问目录 -> 403 PERMISSION_DENIED（即便是管理员）
            current_actor["actor"] = make_actor(user_id="admin-b", admin=True)
            deny_move = client.put(f"/api/file-folders/{folder_id}", json={"path": "窃取"})
            self.assertEqual(deny_move.status_code, 403)
            current_actor["actor"] = make_actor(user_id="user-a")

            # 写入两个文件：一个无引用，一个被知识库引用
            file_repo.files["f-free"] = {
                "id": "f-free", "owner_principal_id": "user-a", "name": "note.txt", "size_bytes": 10,
                "mime_type": "text/plain", "sha256": "a" * 64, "category": "UPLOAD", "run_id": "",
                "file_created_at_iso": "2026-11-05T00:00:00Z", "folder_id": folder_id,
                "display_name": "note.txt", "placement_lifecycle": "ACTIVE", "placement_updated_at_iso": "2026-11-05T00:00:00Z",
            }
            file_repo.files["f-used"] = {
                "id": "f-used", "owner_principal_id": "user-a", "name": "policy.pdf", "size_bytes": 20,
                "mime_type": "application/pdf", "sha256": "b" * 64, "category": "UPLOAD", "run_id": "",
                "file_created_at_iso": "2026-11-05T00:00:00Z", "folder_id": folder_id,
                "display_name": "policy.pdf", "placement_lifecycle": "ACTIVE", "placement_updated_at_iso": "2026-11-05T00:00:00Z",
            }
            file_repo.refs["f-used"] = ["KNOWLEDGE_SOURCE"]

            # 列表与改名
            ls = client.get("/api/files?page=1&pageSize=10&directoryPath=项目资料/2026")
            self.assertEqual(ls.status_code, 200)
            self.assertEqual(ls.json()["total"], 2)

            upd = client.put("/api/files/f-free", json={"name": "新笔记.txt", "directoryPath": "项目资料/2026"})
            self.assertEqual(upd.status_code, 200)
            self.assertEqual(upd.json()["relativePath"], "项目资料/2026/新笔记.txt")

            # 删除无引用文件：原件也逻辑删除
            del_free = client.delete("/api/files/f-free")
            self.assertEqual(del_free.status_code, 200)
            self.assertFalse(del_free.json()["retainedForReferences"])
            self.assertNotIn("f-free", file_repo.files)

            # 删除有引用文件：入口移除但原件保留
            del_used = client.delete("/api/files/f-used")
            self.assertEqual(del_used.status_code, 200)
            self.assertTrue(del_used.json()["retainedForReferences"])
            self.assertEqual(del_used.json()["referenceKinds"], ["KNOWLEDGE_SOURCE"])
            self.assertIn("f-used", file_repo.files)
            self.assertEqual(file_repo.files["f-used"]["placement_lifecycle"], "DELETED")

            # 移除目录
            rm_dir = client.delete(f"/api/file-folders/{folder_id}")
            self.assertEqual(rm_dir.status_code, 200)
            self.assertTrue(rm_dir.json()["deleted"])

    def test_personal_memory_isolation_forget_tombstone_and_vector_recall(self):
        memory_repo = InMemoryMemoryRepo()
        vec_settings = MemoryVectorSettings(
            embedding_model_id="emb-1",
            embedding_model_version=2,
            qdrant_url="https://qdrant.local:6333",
            qdrant_credential_ref="DB:secret-mem",
        )
        current_actor = {"actor": make_actor(user_id="alice")}

        indexed_vectors: dict[str, list[dict]] = {}

        class FakeVectorGateway:
            def create(self, _cfg, collection, _dim):
                indexed_vectors.setdefault(collection, [])

            def upsert(self, _cfg, collection, points):
                indexed_vectors[collection] = list(points)

            def delete(self, _cfg, collection):
                indexed_vectors.pop(collection, None)

        def fake_embed(_model_id, texts):
            return [[1.0, 0.0] for _ in texts]

        def fake_search(_cfg, collection, _vec, owner_id, mem_id, content_hash):
            hits = []
            for p in indexed_vectors.get(collection, []):
                pl = p["payload"]
                if pl["ownerId"] == owner_id and pl["memoryId"] == mem_id and pl["contentHash"] == content_hash:
                    hits.append({"id": p["id"], "score": 0.95, "payload": pl})
            return hits

        app = FastAPI()
        router = APIRouter(prefix="/api")
        mount_personal_files_and_memory(
            router,
            FakeEngine(),
            lambda _req: current_actor["actor"],
            make_error_handler(),
            memory_repo=memory_repo,
            memory_vector_settings=vec_settings,
            memory_embed_fn=fake_embed,
            memory_vector_search_fn=fake_search,
        )
        app.include_router(router)
        client = TestClient(app)

        with patch("service.personal_files_and_memory.lock"):
            # 1) 创建个人记忆并校验向量任务入队且隐藏凭证
            c_resp = client.post("/api/memories", json={"content": "偏好使用简洁中文汇报", "tags": ["写作", "偏好"]})
            self.assertEqual(c_resp.status_code, 200)
            mem_id = c_resp.json()["id"]
            self.assertEqual(c_resp.json()["indexStatus"], "QUEUED")
            self.assertNotIn("contentRevisionToken", c_resp.json())

            jobs_resp = client.get("/api/memories/jobs")
            self.assertEqual(jobs_resp.status_code, 200)
            self.assertEqual(len(jobs_resp.json()), 1)
            self.assertNotIn("details", jobs_resp.json()[0])

            # 2) 处理向量入库任务后执行向量召回
            done_ids = process_memory_vector_jobs(
                FakeEngine(),
                "alice",
                vector_settings=vec_settings,
                embed_fn=fake_embed,
                vector_gateway=FakeVectorGateway(),
                repo=memory_repo,
            )
            self.assertEqual(len(done_ids), 1)
            recall_resp = client.post("/api/memories/recall", json={"query": "汇报风格", "topK": 5})
            self.assertEqual(recall_resp.status_code, 200)
            self.assertEqual(recall_resp.json()["mode"], "VECTOR")
            self.assertEqual(recall_resp.json()["items"][0]["id"], mem_id)

            # 3) 管理员也绝不能越权读取/修改/遗忘 alice 的记忆
            current_actor["actor"] = make_actor(user_id="super-admin", admin=True)
            self.assertEqual(client.get("/api/memories").json(), [])
            self.assertEqual(client.put(f"/api/memories/{mem_id}", json={"content": "篡改"}).status_code, 404)
            self.assertEqual(client.delete(f"/api/memories/{mem_id}").status_code, 404)
            current_actor["actor"] = make_actor(user_id="alice")

            # 4) 遗忘：立即清空正文和标签、保留 contentHash 墓碑、生成 FORGET 审计与删除任务
            orig_hash = memory_repo.memories[mem_id]["contentHash"]
            f_resp = client.delete(f"/api/memories/{mem_id}")
            self.assertEqual(f_resp.status_code, 200)
            self.assertEqual(f_resp.json(), {"forgotten": True})
            tombstone = memory_repo.memories[mem_id]
            self.assertEqual(tombstone["status"], "FORGOTTEN")
            self.assertEqual(tombstone["content"], "")
            self.assertEqual(tombstone["tags"], [])
            self.assertEqual(tombstone["contentHash"], orig_hash)
            self.assertTrue(any(a["action"] == "FORGET" and a["memoryId"] == mem_id for a in memory_repo.audits))

            # 清理任务执行完毕后 indexStatus 变为 DELETED，召回为空
            process_memory_vector_jobs(
                FakeEngine(),
                "alice",
                vector_settings=vec_settings,
                embed_fn=fake_embed,
                vector_gateway=FakeVectorGateway(),
                repo=memory_repo,
            )
            self.assertEqual(memory_repo.memories[mem_id]["indexStatus"], "DELETED")
            self.assertEqual(client.post("/api/memories/recall", json={"query": "汇报"}).json()["items"], [])


if __name__ == "__main__":
    unittest.main()
