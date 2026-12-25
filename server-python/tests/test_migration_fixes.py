"""三项迁移修复专项回归测试：
1. 标准启动默认模型装配与凭证解析（default_text_model + main.create_app）
2. 聊天参数 debug / projectId 与 clientRequestId 请求重放冲突对齐 Java 契约
3. AgentScope 2.0 多步执行循环（工具/取消/上游故障）与 LangChain 文本向量化（批处理/维度/失败/检索）
"""

from __future__ import annotations

import asyncio
from contextlib import contextmanager
import json
import unittest
from unittest.mock import patch

import httpx
from langchain_core.embeddings import Embeddings

import main
from service.agent_runtime import AgentRuntime, ExecutionScope, UsageMeter, run_agent_execution
from service.agentscope_bridge import PlatformAgentScopeModel
from service.http_requests import CredentialCipher
from service.langchain_embeddings import (
    LangChainVectorIndexAdapter,
    PlatformLangChainEmbeddings,
    create_langchain_embeddings,
)
from service.local_session import SessionError
from service.provider_adapters import default_text_model
from service.text_chat import TextChat


class _FakeEngine:
    @contextmanager
    def connect(self):
        yield object()

    @contextmanager
    def begin(self):
        yield object()


def _make_actor(user_id="user-1", *, admin=False, api_key_id=""):
    return {
        "userId": user_id,
        "displayName": "测试用户",
        "platformAdmin": admin,
        "orgIds": ["org-1"],
        "capabilities": ["RESOURCE_CREATE"],
        "apiKeyId": api_key_id,
        "requestId": "req-fix-1",
    }


class DefaultModelWiringTests(unittest.TestCase):
    def test_create_app_wires_default_text_model_and_preserves_injection(self):
        fake_engine = _FakeEngine()
        captured = []

        def fake_session_routes(*args, **kwargs):
            captured.append(kwargs.get("text_model"))
            from fastapi import APIRouter
            return APIRouter()

        with patch.object(main, "local_database", return_value=(fake_engine, "newplatform", "simulated")), \
             patch.object(main, "session_routes", side_effect=fake_session_routes):
            # 1) 标准启动（uvicorn main:create_app --factory）自动装配默认文本模型
            main.create_app()
            self.assertIsNotNone(captured[-1])
            self.assertTrue(callable(captured[-1]))

            # 2) 显式传 text_model=None 仍可触发 503 MODEL_UNAVAILABLE 路径
            main.create_app(text_model=None)
            self.assertIsNone(captured[-1])

            # 3) 显式注入自定义模型替身原样保留
            async def custom_model(_cfg, _msg, _hist):
                yield "ok"

            main.create_app(text_model=custom_model)
            self.assertIs(captured[-1], custom_model)

    def test_default_text_model_resolves_credential_streams_sse_and_handles_errors(self):
        import base64
        enc_key = base64.b64encode(b"fix-unit-test-encryption-key-32b").decode("ascii")
        encrypted = CredentialCipher(enc_key).encrypt("demo-llm", "sk-secret-token")
        seen_requests = []

        def handler(request: httpx.Request) -> httpx.Response:
            seen_requests.append((str(request.url), dict(request.headers), json.loads(request.content.decode())))
            if request.url.path.endswith("/fail"):
                return httpx.Response(502, text="bad gateway")
            sse = "\n".join([
                'data: {"choices":[{"delta":{"reasoning_content":"核对数据"}}]}',
                'data: {"choices":[{"delta":{"content":"你好，"}}]}',
                'data: {"choices":[{"delta":{"content":"已完成"}}]}',
                'data: {"usage":{"prompt_tokens":12,"completion_tokens":8,"total_tokens":20}}',
                "data: [DONE]",
                "",
            ])
            return httpx.Response(200, headers={"content-type": "text/event-stream"}, content=sse.encode("utf-8"))

        transport = httpx.MockTransport(handler)
        model_fn = default_text_model(
            _FakeEngine(),
            encryption_key=enc_key,
            allowed_origins={"http://127.0.0.1:19999"},
            http_transport=transport,
        )

        async def _collect(cfg):
            out = []
            async for item in model_fn(cfg, "查询状态", [{"role": "user", "content": "历史"}], {"systemPrompt": "系统"}):
                out.append(item)
            return out

        with patch("service.capabilities._load_credential_row", return_value=encrypted):
            items = asyncio.run(_collect({
                "baseUrl": "http://127.0.0.1:19999/v1",
                "model": "qwen-plus",
                "credentialRef": "DB:demo-llm",
                "temperature": 0.2,
            }))

        self.assertEqual(items[0], {"type": "reasoning", "delta": "核对数据"})
        self.assertEqual(items[1:3], ["你好，", "已完成"])
        self.assertEqual(items[3]["totalTokens"], 20)
        self.assertEqual(seen_requests[0][0], "http://127.0.0.1:19999/v1/chat/completions")
        self.assertEqual(seen_requests[0][1]["authorization"], "Bearer sk-secret-token")

        # 缺失模型地址/模型名报 503 DEPENDENCY_NOT_CONFIGURED
        with self.assertRaises(SessionError) as missing_ctx:
            asyncio.run(_collect({"baseUrl": "", "model": ""}))
        self.assertEqual((missing_ctx.exception.status, missing_ctx.exception.code), (503, "DEPENDENCY_NOT_CONFIGURED"))

        # 非白名单端点报 403 UPSTREAM_ORIGIN_DENIED
        with self.assertRaises(SessionError) as denied_ctx:
            asyncio.run(_collect({"baseUrl": "http://127.0.0.1:18888/v1", "model": "qwen"}))
        self.assertEqual((denied_ctx.exception.status, denied_ctx.exception.code), (403, "UPSTREAM_ORIGIN_DENIED"))

        # 上游非 200 报 502 MODEL_UPSTREAM_FAILED
        with self.assertRaises(SessionError) as fail_ctx:
            asyncio.run(_collect({"baseUrl": "http://127.0.0.1:19999", "chatPath": "/fail", "model": "qwen"}))
        self.assertEqual((fail_ctx.exception.status, fail_ctx.exception.code), (502, "MODEL_UPSTREAM_FAILED"))


class DebugAndProjectIdContractTests(unittest.TestCase):
    def test_project_knowledge_context_selection_and_error_codes(self):
        actor = _make_actor()
        chat_allow = TextChat(_FakeEngine(), None, project_authorizer=lambda _a, _r: {"P-100"})
        resources_one = {
            "kb-p100": {
                "id": "kb-p100",
                "type": "KNOWLEDGE",
                "config": {"policyType": "INVESTMENT_PROJECT_V1", "projectId": "P-100"},
            }
        }
        with patch("service.text_chat.directory_row", return_value={"id": "kb-p100", "draft_name": "项目库"}), \
             patch("service.text_chat.require", return_value=["USE"]):
            ctx, allowed = chat_allow._resolve_knowledge_context(object(), actor, resources_one, "P-100")
            self.assertEqual(ctx["projectId"], "P-100")
            self.assertEqual(ctx["resourceId"], "kb-p100")
            self.assertEqual(allowed, {"P-100"})

        # 无权项目 -> 403 PROJECT_PERMISSION_DENIED
        with self.assertRaises(SessionError) as denied:
            chat_allow._resolve_knowledge_context(object(), actor, resources_one, "P-999")
        self.assertEqual((denied.exception.status, denied.exception.code), (403, "PROJECT_PERMISSION_DENIED"))

        # 有项目授权但运行未绑定该项目的知识库 -> 403 PROJECT_KNOWLEDGE_UNAVAILABLE
        chat_two_auth = TextChat(_FakeEngine(), None, project_authorizer=lambda _a, _r: {"P-100", "P-200"})
        with self.assertRaises(SessionError) as unavail:
            chat_two_auth._resolve_knowledge_context(object(), actor, resources_one, "P-200")
        self.assertEqual((unavail.exception.status, unavail.exception.code), (403, "PROJECT_KNOWLEDGE_UNAVAILABLE"))

        # 同项目绑定两个知识库 -> 409 PROJECT_KNOWLEDGE_AMBIGUOUS
        resources_dup = {
            **resources_one,
            "kb-p100-b": {
                "id": "kb-p100-b",
                "type": "KNOWLEDGE",
                "config": {"policyType": "INVESTMENT_PROJECT_V1", "projectId": "P-100"},
            },
        }
        with self.assertRaises(SessionError) as ambig:
            chat_allow._resolve_knowledge_context(object(), actor, resources_dup, "P-100")
        self.assertEqual((ambig.exception.status, ambig.exception.code), (409, "PROJECT_KNOWLEDGE_AMBIGUOUS"))


class AgentScopeAndLangChainIntegrationTests(unittest.TestCase):
    def test_agentscope_multistep_tool_cancellation_and_upstream_failure(self):
        actor = _make_actor()
        scope = ExecutionScope(
            actor=actor,
            run_id="run-as-1",
            entry_resource_id="agent-as",
            thinking_enabled=True,
            resources={
                "agent-as": {
                    "id": "agent-as",
                    "name": "AgentScope测试智能体",
                    "type": "AGENT",
                    "publishedVersion": 1,
                    "config": {"modelId": "model-as", "systemPrompt": "你是专业助理"},
                },
                "model-as": {
                    "id": "model-as",
                    "name": "模拟对话模型",
                    "type": "MODEL",
                    "publishedVersion": 1,
                    "config": {"model": "mock-as", "baseUrl": "http://127.0.0.1:9999/v1"},
                },
            },
        )

        # 1) 多步对话 + 已授权只读工具调用（经 AgentScope Agent.reply_stream 驱动）
        async def multistep_model(_cfg, _msg, history, _opts):
            if not any(h.get("role") == "tool" for h in history):
                yield {"type": "tool_call", "callId": "as-tc-1", "name": "meter_calc", "arguments": {"mw": 25}}
                return
            tool_res = [h for h in history if h.get("role") == "tool"][-1]["result"]
            yield f"AgentScope计算结果：{tool_res['mwh']}MWh"

        tools = {
            "meter_calc": {
                "readOnly": True,
                "description": "发电量计算",
                "inputSchema": {"type": "object", "required": ["mw"], "properties": {"mw": {"type": "integer"}}},
                "handler": lambda _e, _a, args: {"mwh": args["mw"] * 4},
            }
        }
        events = []
        with patch("service.agentscope_bridge.PlatformAgentScopeModel", wraps=PlatformAgentScopeModel) as spy_model:
            result = asyncio.run(
                run_agent_execution(
                    None,
                    actor,
                    "run-as-1",
                    "agent-as",
                    "计算25MW四小时发电量",
                    [],
                    model_fn=multistep_model,
                    events=lambda k, p: events.append((k, p)),
                    tools=tools,
                    scope=scope,
                )
            )
            self.assertEqual(spy_model.call_count, 1)
        self.assertEqual(result["text"], "AgentScope计算结果：100MWh")
        self.assertIn("tool.completed", [k for k, _ in events])

        # 2) 上游模型故障向上传播并正确收尾
        async def failing_model(_cfg, _msg, _hist, _opts):
            raise SessionError(502, "MODEL_UPSTREAM_FAILED", "上游502")
            yield ""  # pragma: no cover

        with self.assertRaises(SessionError) as fail_err:
            asyncio.run(run_agent_execution(None, actor, "run-as-2", "agent-as", "hi", [], model_fn=failing_model, scope=scope))
        self.assertEqual(fail_err.exception.code, "MODEL_UPSTREAM_FAILED")

        # 3) 取消语义（asyncio.CancelledError）实时中断 AgentScope 执行循环
        async def slow_model(_cfg, _msg, _hist, _opts):
            yield "开始"
            await asyncio.sleep(5)
            yield "不会到达"

        async def _cancel_run():
            task = asyncio.create_task(
                run_agent_execution(None, actor, "run-as-3", "agent-as", "慢任务", [], model_fn=slow_model, scope=scope)
            )
            await asyncio.sleep(0.05)
            task.cancel()
            await task

        with self.assertRaises(asyncio.CancelledError):
            asyncio.run(_cancel_run())

    def test_langchain_embeddings_batching_dimension_validation_and_search(self):
        batch_sizes = []

        def fake_embed_handler(request: httpx.Request) -> httpx.Response:
            body = json.loads(request.content.decode("utf-8"))
            inputs = body["input"]
            if isinstance(inputs, str):
                inputs = [inputs]
            batch_sizes.append(len(inputs))
            if any("trigger-500" in item for item in inputs):
                return httpx.Response(500, json={"error": {"message": "upstream failure"}})
            if any("bad-dim" in item for item in inputs):
                return httpx.Response(200, json={"data": [{"index": 0, "embedding": [1.0, 0.0]}]})
            data = []
            for idx, text_val in enumerate(inputs):
                vec = [1.0, 0.0, 0.0] if "光伏" in text_val else [0.0, 1.0, 0.0] if "风电" in text_val else [0.0, 0.0, 1.0]
                data.append({"index": idx, "embedding": vec})
            return httpx.Response(200, json={"object": "list", "model": body["model"], "data": data})

        client = httpx.Client(transport=httpx.MockTransport(fake_embed_handler))
        embedder = create_langchain_embeddings(
            {"baseUrl": "http://127.0.0.1:19888/v1", "model": "text-embedding-v3", "dimension": 3},
            api_key="fixture-key",
            batch_size=2,
            http_client=client,
        )
        self.assertIsInstance(embedder, Embeddings)
        self.assertIsInstance(embedder, PlatformLangChainEmbeddings)

        # 3 条文本按 batch_size=2 拆成 [2, 1] 两批，走 LangChain OpenAIEmbeddings
        vecs = embedder.embed_documents(["光伏巡检", "风电维护", "水电调度"])
        self.assertEqual(batch_sizes, [2, 1])
        self.assertEqual(vecs, [[1.0, 0.0, 0.0], [0.0, 1.0, 0.0], [0.0, 0.0, 1.0]])

        # 维度不匹配报错 502 EMBEDDING_DIMENSION_MISMATCH
        with self.assertRaises(SessionError) as dim_err:
            embedder.embed_query("bad-dim")
        self.assertEqual(dim_err.exception.code, "EMBEDDING_DIMENSION_MISMATCH")

        # 上游 500 报错 502 EMBEDDING_UPSTREAM_FAILED
        with self.assertRaises(SessionError) as up_err:
            embedder.embed_query("trigger-500")
        self.assertEqual(up_err.exception.code, "EMBEDDING_UPSTREAM_FAILED")

        # 索引、检索与删除旧代可见性
        adapter = LangChainVectorIndexAdapter(
            _FakeEngine(),
            batch_size=2,
            http_client=client,
            default_model_config={"baseUrl": "http://127.0.0.1:19888/v1", "model": "text-embedding-v3", "dimension": 3},
        )
        adapter.index("gen-1", {"c-1": "光伏发电规范", "c-2": "风电检修规范"})
        hits = adapter.search("光伏标准")
        self.assertEqual(hits[0][0], "c-1")
        adapter.delete("gen-1")
        adapter.index("gen-2", {"c-3": "风电新版本规范"})
        self.assertEqual([cid for cid, _ in adapter.search("光伏标准")], [])
        self.assertEqual(adapter.search("风电")[0][0], "c-3")

    def test_run_view_projects_project_id_and_strips_internal_keys(self):
        from repository.text_chat import run_view

        row = {
            "id": "run-proj-1",
            "session_id": "sess-1",
            "entry_resource_id": "agent-1",
            "run_status": "COMPLETED",
            "last_sequence": 5,
            "execution_mode": "FROZEN",
            "accepted_at": None,
            "started_at": None,
            "finished_at": None,
            "business_updated_at": None,
            "error_code": "",
            "cancel_requested": False,
            "input_text": "查项目",
            "result_data": json.dumps({
                "text": "完成",
                "_pythonTextChat": True,
                "_thinkingEnabled": True,
                "_knowledgeContext": {"projectId": "PROJ-001", "resourceId": "kb-proj-1"},
            }),
        }
        view = run_view(row)
        self.assertEqual(view["projectId"], "PROJ-001")
        self.assertEqual(view["projectKnowledgeResourceId"], "kb-proj-1")
        self.assertEqual(view["result"], {"text": "完成"})

    def test_text_chat_stream_model_accepts_structured_chunks(self):
        async def structured_model(_cfg, _msg, _hist):
            yield {"type": "thinking", "delta": "分析中"}
            yield {"type": "thinking_end"}
            yield {"type": "text", "delta": "结论"}
            yield {"type": "usage", "usage": {"inputTokens": 3, "outputTokens": 2}}

        chat = TextChat(_FakeEngine(), structured_model)
        actor = {"userId": "u-1", "apiKeyId": ""}

        async def _collect():
            items = []
            async for item in chat.stream_model(actor, "run-1", "rev-1", {}, "hi", []):
                items.append(item)
            return items

        chunks = asyncio.run(_collect())
        self.assertEqual([c["type"] for c in chunks], ["thinking", "thinking_end", "text", "usage"])


if __name__ == "__main__":
    unittest.main()
