"""单元 21-24 单元测试：完整 Agent 执行引擎 + 工作流 6 类 AI 节点 + 会话分享 + 用户级定时计划调度。

完全离线执行（SQLite 内存库附加 newplatform schema + FastAPI TestClient + mock 回调），
不依赖外网和真实 PostgreSQL 实例。
"""

from __future__ import annotations

import asyncio
from datetime import datetime, timedelta, timezone
import json
import unittest
from unittest.mock import patch

from fastapi import APIRouter, FastAPI, Request
from fastapi.responses import JSONResponse
from fastapi.testclient import TestClient
from sqlalchemy import create_engine, event, text
from sqlalchemy.pool import StaticPool

from controller.schedules import mount_schedules
from controller.session_shares import mount_session_shares
from service.agent_runtime import (
    AgentRuntime,
    ExecutionScope,
    UsageMeter,
    parse_prompt_input,
    render_prompt_template,
    resolve_reasoning_effort,
    run_agent_execution,
    sanitize_trace_value,
)
from service.local_session import SessionError
from service.schedules import (
    ScheduleService,
    next_cron_time,
    parse_cron,
    resolve_scheduled_parameters,
)
from service.workflow_ai_nodes import (
    build_ai_node_executor,
    collect_workflow_dependencies,
    execute_workflow_graph,
    validate_workflow_graph,
)


def _create_memory_pg_like_engine():
    """构建带 newplatform schema 与 CONCAT_WS 函数的 SQLite 内存引擎，用于端到端 SQL 契约验证。"""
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
                CREATE TABLE newplatform.chat_session (
                  id TEXT PRIMARY KEY,
                  owner_principal_id TEXT NOT NULL,
                  entry_resource_id TEXT,
                  title TEXT NOT NULL,
                  pinned BOOLEAN DEFAULT 0,
                  opened_at TIMESTAMP,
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
                CREATE TABLE newplatform.chat_message (
                  id TEXT PRIMARY KEY,
                  owner_principal_id TEXT NOT NULL,
                  session_id TEXT NOT NULL,
                  run_id TEXT,
                  role TEXT NOT NULL,
                  content TEXT NOT NULL,
                  sent_at TIMESTAMP NOT NULL,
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
                CREATE TABLE newplatform.np_session_share (
                  id TEXT PRIMARY KEY,
                  session_id TEXT NOT NULL,
                  owner_principal_id TEXT NOT NULL,
                  title TEXT NOT NULL,
                  revoked_at TIMESTAMP,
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
                CREATE TABLE newplatform.np_session_share_message (
                  share_id TEXT NOT NULL,
                  ordinal INTEGER NOT NULL,
                  role TEXT NOT NULL,
                  content TEXT NOT NULL,
                  sent_at TIMESTAMP,
                  row_version INTEGER DEFAULT 1,
                  status_cd TEXT DEFAULT 'VALID',
                  created_at TIMESTAMP,
                  updated_at TIMESTAMP,
                  PRIMARY KEY (share_id, ordinal)
                )
                """
            )
        )
        db.execute(
            text(
                """
                CREATE TABLE newplatform.auto_schedule (
                  id TEXT PRIMARY KEY,
                  owner_principal_id TEXT NOT NULL,
                  entry_resource_id TEXT,
                  target_type TEXT NOT NULL,
                  system_managed BOOLEAN DEFAULT 0,
                  name TEXT,
                  trigger_kind TEXT NOT NULL,
                  at_time TIMESTAMP,
                  at_input TEXT,
                  interval_seconds INTEGER,
                  cron_expression TEXT,
                  time_zone TEXT NOT NULL,
                  parameters TEXT,
                  misfire_policy TEXT NOT NULL,
                  overlap_policy TEXT NOT NULL,
                  max_queued INTEGER,
                  enabled BOOLEAN NOT NULL,
                  next_at TIMESTAMP,
                  last_scheduled_at TIMESTAMP,
                  published_version INTEGER,
                  scheduled_created_at TIMESTAMP,
                  business_updated_at TIMESTAMP,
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
                CREATE TABLE newplatform.auto_schedule_resource (
                  schedule_id TEXT NOT NULL,
                  resource_id TEXT NOT NULL,
                  revision_id TEXT NOT NULL,
                  row_version INTEGER DEFAULT 1,
                  status_cd TEXT DEFAULT 'VALID',
                  created_at TIMESTAMP,
                  updated_at TIMESTAMP,
                  PRIMARY KEY (schedule_id, resource_id)
                )
                """
            )
        )
        db.execute(
            text(
                """
                CREATE TABLE newplatform.auto_trigger (
                  id TEXT PRIMARY KEY,
                  owner_principal_id TEXT NOT NULL,
                  schedule_id TEXT NOT NULL,
                  entry_resource_id TEXT,
                  target_type TEXT NOT NULL,
                  scheduled_at TIMESTAMP,
                  manual BOOLEAN DEFAULT 0,
                  trigger_status TEXT NOT NULL,
                  reason TEXT,
                  parameters TEXT,
                  run_id TEXT,
                  summary TEXT,
                  started_at TIMESTAMP,
                  finished_at TIMESTAMP,
                  triggered_created_at TIMESTAMP,
                  business_updated_at TIMESTAMP,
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
                CREATE TABLE newplatform.auto_trigger_resource (
                  trigger_id TEXT NOT NULL,
                  resource_id TEXT NOT NULL,
                  revision_id TEXT NOT NULL,
                  row_version INTEGER DEFAULT 1,
                  status_cd TEXT DEFAULT 'VALID',
                  created_at TIMESTAMP,
                  updated_at TIMESTAMP,
                  PRIMARY KEY (trigger_id, resource_id)
                )
                """
            )
        )
        db.execute(
            text(
                """
                CREATE TABLE newplatform.runtime_run (
                  id TEXT PRIMARY KEY,
                  session_id TEXT,
                  entry_resource_id TEXT,
                  owner_principal_id TEXT,
                  run_status TEXT NOT NULL,
                  error_code TEXT,
                  status_cd TEXT DEFAULT 'VALID'
                )
                """
            )
        )
        db.execute(
            text(
                """
                CREATE TABLE newplatform.user_notification (
                  id TEXT PRIMARY KEY,
                  recipient_principal_id TEXT NOT NULL,
                  run_id TEXT,
                  execution_ref TEXT,
                  title TEXT NOT NULL,
                  content TEXT NOT NULL,
                  is_read BOOLEAN DEFAULT 0,
                  quota_id TEXT,
                  period_key TEXT,
                  notified_at TIMESTAMP,
                  row_version INTEGER DEFAULT 1,
                  status_cd TEXT DEFAULT 'VALID',
                  created_at TIMESTAMP,
                  updated_at TIMESTAMP
                )
                """
            )
        )
    return engine


def _make_actor(user_id: str, *, admin: bool = False, api_key: bool = False) -> dict:
    return {
        "userId": f"api-key:{user_id}" if api_key else user_id,
        "displayName": f"用户-{user_id}",
        "platformAdmin": admin,
        "orgIds": ["org-1"],
        "apiKeyId": "key-1" if api_key else "",
        "requestId": f"req-{user_id}",
    }


def _make_test_app(engine, actors: dict[str, dict], *, schedule_service: ScheduleService | None = None):
    app = FastAPI()

    @app.middleware("http")
    async def _attach_ids(request: Request, call_next):
        request.state.trace_id = "trace-test"
        request.state.request_id = "req-test"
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
    mount_session_shares(router, engine, access, error)
    mount_schedules(router, engine, access, error, schedule_service=schedule_service)
    app.include_router(router)
    return app


class AgentRuntimeContractTest(unittest.TestCase):
    """单元 21：完整 Agent 执行内核（防环委派、深度思考、Trace 脱敏、Token 计量）。"""

    def test_prompt_template_and_reasoning_effort(self):
        cfg = {
            "inputSchema": {
                "type": "object",
                "required": ["topic"],
                "properties": {"topic": {"type": "string", "minLength": 2}},
                "additionalProperties": False,
            },
            "promptVariables": {"topic": "默认主题", "tone": "专业"},
            "reasoningEffort": "high",
        }
        parsed = parse_prompt_input('{"topic":"光伏巡检"}', cfg)
        rendered = render_prompt_template("请以{{tone}}口吻分析{{topic}}（原始：{{input.topic}}）", parsed, cfg["promptVariables"])
        self.assertEqual(rendered, "请以专业口吻分析光伏巡检（原始：光伏巡检）")

        with self.assertRaises(SessionError) as bad_input:
            parse_prompt_input("不是JSON", cfg)
        self.assertEqual((bad_input.exception.status, bad_input.exception.code), (422, "VALIDATION_FAILED"))

        self.assertEqual(resolve_reasoning_effort(cfg, {"supportedReasoningEfforts": ["low", "high"]}), "high")
        with self.assertRaises(SessionError) as unsupported:
            resolve_reasoning_effort(cfg, {"supportedReasoningEfforts": ["low"]})
        self.assertEqual((unsupported.exception.status, unsupported.exception.code), (422, "CAPABILITY_NOT_SUPPORTED"))

    def test_thinking_passthrough_trace_redaction_and_metered_usage(self):
        actor = _make_actor("u1")
        scope = ExecutionScope(
            actor=actor,
            run_id="run-think-1",
            entry_resource_id="agent-1",
            thinking_enabled=True,
            resources={
                "agent-1": {
                    "id": "agent-1",
                    "name": "能源分析助手",
                    "type": "AGENT",
                    "publishedVersion": 3,
                    "config": {
                        "modelId": "model-1",
                        "systemPrompt": "你是分析专家",
                        "reasoningEffort": "medium",
                        "outputSchema": {
                            "type": "object",
                            "required": ["conclusion"],
                            "properties": {"conclusion": {"type": "string"}},
                        },
                    },
                },
                "model-1": {
                    "id": "model-1",
                    "name": "DeepSeek-R1",
                    "type": "MODEL",
                    "publishedVersion": 1,
                    "config": {
                        "model": "deepseek-r1",
                        "baseUrl": "https://mock.local/v1",
                        "maxTokens": 1024,
                        "supportedReasoningEfforts": ["low", "medium", "high"],
                    },
                },
            },
        )

        captured_options = []
        usage_ledger = []

        def on_begin(sc, mid, cap, in_bound, out_bound):
            cid = f"call-{len(usage_ledger) + 1}"
            usage_ledger.append({"callId": cid, "modelId": mid, "cap": cap, "outBound": out_bound, "status": "RESERVED"})
            return cid

        def on_settle(cid, raw, err):
            for rec in usage_ledger:
                if rec["callId"] == cid:
                    rec["raw"] = raw
                    rec["error"] = err
                    rec["status"] = "SETTLED" if raw else "UNKNOWN"

        async def mock_model(_cfg, _msg, history, options):
            captured_options.append(options)
            if not any(h.get("role") == "tool" for h in history):
                yield {"type": "thinking", "delta": "先调用安全工具核验"}
                yield {
                    "type": "tool_call",
                    "callId": "tc-1",
                    "name": "safe_echo",
                    "arguments": {"query": "电站A", "apiKey": "sk-secret-123", "note": "Bearer tok-xyz"},
                }
                yield {"type": "usage", "inputTokens": 50, "outputTokens": 20, "totalTokens": 70, "reasoningTokens": 10}
                return
            yield {"type": "thinking", "delta": "汇总最终JSON"}
            yield '{"conclusion":"运行正常"}'
            yield {"type": "usage", "inputTokens": 80, "outputTokens": 15, "totalTokens": 95}

        events = []
        tools = {
            "safe_echo": {
                "readOnly": True,
                "inputSchema": {"type": "object", "required": ["query"], "properties": {"query": {"type": "string"}}},
                "handler": lambda _e, _a, args: {"ok": True, "password": "hidden", "echo": args["query"]},
            }
        }
        meter = UsageMeter(None, on_begin=on_begin, on_settle=on_settle)
        result = asyncio.run(
            run_agent_execution(
                None,
                actor,
                "run-think-1",
                "agent-1",
                "检查电站A",
                [],
                model_fn=mock_model,
                events=lambda k, p: events.append((k, p)),
                thinking_enabled=True,
                tools=tools,
                usage_meter=meter,
                scope=scope,
            )
        )

        # 验证深度思考参数透传与结果结构化校验
        self.assertEqual(captured_options[0]["chat_template_kwargs"], {"thinking": True})
        self.assertEqual(captured_options[0]["reasoningEffort"], "medium")
        self.assertEqual(result["text"], '{"conclusion":"运行正常"}')
        self.assertEqual(result["data"], {"conclusion": "运行正常"})
        # 验证思考增量不进入正文，且单独发出了 reasoning.delta / reasoning.completed
        event_types = [k for k, _ in events]
        self.assertIn("reasoning.delta", event_types)
        self.assertIn("reasoning.completed", event_types)
        self.assertIn("agent.started", event_types)
        self.assertEqual(event_types.count("model.completed"), 2)

        # 验证轨迹参数和结果均已脱敏，不含 apiKey / password / Bearer 明文
        arg_events = [p for k, p in events if k == "tool.arguments"]
        self.assertEqual(len(arg_events), 1)
        self.assertNotIn("apiKey", arg_events[0]["arguments"])
        self.assertEqual(arg_events[0]["arguments"]["note"], "[REDACTED]")
        comp_events = [p for k, p in events if k == "tool.completed"]
        self.assertNotIn("password", comp_events[0]["result"])
        self.assertEqual(comp_events[0]["result"]["echo"], "电站A")

        # 验证两轮真实 Token 计量均已结算
        self.assertEqual(len(usage_ledger), 2)
        self.assertEqual(usage_ledger[0]["status"], "SETTLED")
        self.assertEqual(usage_ledger[0]["raw"]["totalTokens"], 70)
        self.assertEqual(usage_ledger[1]["raw"]["totalTokens"], 95)

        # 验证 thinkingEnabled=False 时关闭深度思考且不传 reasoningEffort
        scope_off = ExecutionScope(
            actor=actor,
            run_id="run-think-2",
            entry_resource_id="agent-1",
            thinking_enabled=False,
            resources=scope.resources,
        )
        opts_off = []

        async def mock_model_off(_cfg, _msg, _hist, options):
            opts_off.append(options)
            yield '{"conclusion":"快速回复"}'

        asyncio.run(
            run_agent_execution(
                None, actor, "run-think-2", "agent-1", "hi", [], model_fn=mock_model_off, scope=scope_off
            )
        )
        self.assertEqual(opts_off[0]["chat_template_kwargs"], {"thinking": False})
        self.assertIsNone(opts_off[0]["reasoningEffort"])

    def test_multi_agent_delegation_and_cycle_prevention(self):
        actor = _make_actor("u1")
        resources = {
            "agent-a": {
                "id": "agent-a",
                "name": "主控智能体",
                "type": "AGENT",
                "publishedVersion": 1,
                "config": {"modelId": "m1", "systemPrompt": "主控"},
            },
            "agent-b": {
                "id": "agent-b",
                "name": "专业子智能体",
                "type": "AGENT",
                "publishedVersion": 1,
                "config": {"modelId": "m1", "systemPrompt": "子专家"},
            },
            "m1": {
                "id": "m1",
                "name": "ChatModel",
                "type": "MODEL",
                "publishedVersion": 1,
                "config": {"model": "qwen", "baseUrl": "https://mock/v1"},
            },
        }
        scope = ExecutionScope(actor=actor, run_id="run-del-1", entry_resource_id="agent-a", resources=resources)

        # 正常委派：agent-a -> delegate_agentb -> agent-b（验证 agent-b 工具列表中已排除 delegate_agenta）
        b_tools_seen = []

        async def mock_delegation_model(_cfg, message, history, options):
            tool_names = [t["name"] for t in options["tools"]]
            if options["systemPrompt"].startswith("主控"):
                if not history:
                    self.assertIn("delegate_agentb", tool_names)
                    self.assertNotIn("delegate_agenta", tool_names)
                    yield {"type": "tool_call", "name": "delegate_agentb", "arguments": {"input": "核查设备状态"}}
                    return
                sub = history[0]["result"]["text"]
                yield f"主控汇总：{sub}"
                return
            b_tools_seen.extend(tool_names)
            yield f"子专家完成({message})"

        events = []
        runtime = AgentRuntime(None, mock_delegation_model)
        out = asyncio.run(runtime.execute(scope, "agent-a", "run-del-1", "请核查", events=lambda k, p: events.append((k, p))))
        self.assertEqual(out["text"], "主控汇总：子专家完成(核查设备状态)")
        # 子智能体中看不到祖先 agent-a 的委派工具
        self.assertNotIn("delegate_agenta", b_tools_seen)
        # 委派工具详情仅展示摘要，不泄露完整子正文
        del_done = [p for k, p in events if k == "tool.completed" and p["name"] == "delegate_agentb"]
        self.assertEqual(del_done[0]["result"], {"summary": "已执行该操作，详情不在运行轨迹中展示"})

        # 强行在子智能体中调用 delegate_agenta 触发 ancestors 防环 409 AGENT_DELEGATION_CYCLE
        async def cyclic_model(_cfg, _message, _history, options):
            if options["systemPrompt"].startswith("主控"):
                yield {"type": "tool_call", "name": "delegate_agentb", "arguments": {"input": "子任务"}}
                return
            yield {"type": "tool_call", "name": "delegate_agenta", "arguments": {"input": "循环回调"}}

        cyclic_runtime = AgentRuntime(None, cyclic_model)
        with self.assertRaises(SessionError) as cycle_err:
            asyncio.run(cyclic_runtime.execute(scope, "agent-a", "run-del-2", "触发环"))
        self.assertEqual((cycle_err.exception.status, cycle_err.exception.code), (409, "AGENT_DELEGATION_CYCLE"))

    def test_quota_exceeded_blocks_model_call(self):
        actor = _make_actor("u1")
        scope = ExecutionScope(
            actor=actor,
            run_id="run-q-1",
            entry_resource_id="m1",
            resources={"m1": {"id": "m1", "name": "M", "type": "MODEL", "config": {"model": "m"}}},
        )
        called = False

        async def never_called(_cfg, _msg, _hist, _opts):
            nonlocal called
            called = True
            yield "should not run"

        def deny_quota(*_args):
            raise SessionError(429, "QUOTA_EXCEEDED", "已达到配额：maxTokens")

        runtime = AgentRuntime(None, never_called, usage_meter=UsageMeter(None, on_begin=deny_quota))
        with self.assertRaises(SessionError) as err:
            asyncio.run(runtime.execute(scope, "m1", "run-q-1", "hello"))
        self.assertEqual((err.exception.status, err.exception.code), (429, "QUOTA_EXCEEDED"))
        self.assertFalse(called)

    def test_unified_knowledge_search_tool_and_project_boundary(self):
        actor = _make_actor("u1")
        scope = ExecutionScope(
            actor=actor,
            run_id="run-kb-1",
            entry_resource_id="agent-k",
            allowed_projects={"P-001"},
            resources={
                "agent-k": {"id": "agent-k", "name": "检索助手", "type": "AGENT", "config": {"modelId": "m1"}},
                "m1": {"id": "m1", "name": "M1", "type": "MODEL", "config": {"model": "m1"}},
                "kb-1": {
                    "id": "kb-1",
                    "name": "允许项目库",
                    "type": "KNOWLEDGE",
                    "config": {"policyType": "INVESTMENT_PROJECT_V1", "projectId": "P-001"},
                },
                "kb-2": {
                    "id": "kb-2",
                    "name": "受限项目库",
                    "type": "KNOWLEDGE",
                    "config": {"policyType": "INVESTMENT_PROJECT_V1", "projectId": "P-999"},
                },
            },
        )
        searched = []

        def fake_kb(_sc, kid, query, top_k):
            searched.append((kid, query, top_k))
            return {"mode": "VECTOR", "items": [{"content": f"来自{kid}", "score": 0.9}]}

        async def kb_model(_cfg, _msg, history, _opts):
            if not history:
                yield {"type": "tool_call", "name": "search_knowledge", "arguments": {"query": "投资报告", "topK": 3}}
                return
            items = history[0]["result"]["items"]
            yield ",".join(i["knowledgeName"] for i in items)

        runtime = AgentRuntime(None, kb_model, knowledge_search=fake_kb)
        out = asyncio.run(runtime.execute(scope, "agent-k", "run-kb-1", "查投资报告"))
        self.assertEqual(out["text"], "允许项目库")
        self.assertEqual(searched, [("kb-1", "投资报告", 3)])

    def test_sanitize_trace_value_nested_json(self):
        cleaned = sanitize_trace_value({"nested": '{"token":"abc","safe":"ok","sk":"123"}'})
        self.assertEqual(cleaned["nested"], {"safe": "ok"})


class WorkflowAINodesContractTest(unittest.TestCase):
    """单元 22：工作流 6 类 AI 节点静态校验与全链路执行适配器。"""

    def _build_full_ai_workflow(self):
        return {
            "nodes": [
                {"id": "start", "type": "START"},
                {"id": "kb", "type": "KNOWLEDGE", "config": {"knowledgeId": "kb-1", "query": "${input.question}", "topK": 3}},
                {"id": "gr", "type": "GRAPH", "config": {"graphId": "graph-1", "query": "${input.question}", "maxDepth": 2}},
                {"id": "tl", "type": "TOOL", "config": {"toolId": "tool-1", "arguments": {"metric": "load"}}},
                {"id": "sk", "type": "SKILL", "config": {"skillId": "skill-1", "modelId": "model-1", "prompt": "参考:${nodes.kb.output.items.0.content}"}},
                {"id": "ag", "type": "AGENT", "config": {"agentId": "agent-1", "prompt": "图谱:${nodes.gr.output.summary};工具:${nodes.tl.output.value}"}},
                {"id": "lm", "type": "LLM", "config": {"modelId": "model-1", "prompt": "综合:${nodes.sk.output.text}|${nodes.ag.output.text}"}},
                {"id": "end", "type": "END", "inputMap": {"final": "${nodes.lm.output.text}"}},
            ],
            "edges": [
                {"source": "start", "target": "kb"},
                {"source": "start", "target": "gr"},
                {"source": "start", "target": "tl"},
                {"source": "kb", "target": "sk"},
                {"source": "gr", "target": "ag"},
                {"source": "tl", "target": "ag"},
                {"source": "sk", "target": "lm"},
                {"source": "ag", "target": "lm"},
                {"source": "lm", "target": "end"},
            ],
        }

    def test_static_validation_and_dependency_collection(self):
        cfg = self._build_full_ai_workflow()
        by_id, _incoming, order = validate_workflow_graph(cfg, publish=True)
        self.assertEqual(len(by_id), 8)
        self.assertEqual(order[0], "start")
        self.assertEqual(order[-1], "end")
        self.assertEqual(
            collect_workflow_dependencies(cfg),
            ["kb-1", "graph-1", "tool-1", "skill-1", "model-1", "agent-1"],
        )

        # AI 节点缺少 resourceId 发布校验失败
        bad = {
            "nodes": [{"id": "s", "type": "START"}, {"id": "l", "type": "LLM", "config": {}}, {"id": "e", "type": "END"}],
            "edges": [{"source": "s", "target": "l"}, {"source": "l", "target": "e"}],
        }
        with self.assertRaises(SessionError) as err:
            validate_workflow_graph(bad, publish=True)
        self.assertEqual((err.exception.status, err.exception.code), (400, "VALIDATION_FAILED"))
        self.assertIn("节点缺少resourceId", err.exception.message)

    def test_execute_all_six_ai_node_types(self):
        actor = _make_actor("u1")
        scope = ExecutionScope(
            actor=actor,
            run_id="run-wf-1",
            entry_resource_id="wf-1",
            resources={
                "kb-1": {"id": "kb-1", "name": "规程库", "type": "KNOWLEDGE", "config": {}},
                "graph-1": {"id": "graph-1", "name": "电网图谱", "type": "GRAPH", "config": {}},
                "tool-1": {"id": "tool-1", "name": "负荷查询", "type": "TOOL", "config": {}},
                "skill-1": {"id": "skill-1", "name": "故障诊断技能", "type": "SKILL", "config": {"modelId": "model-1"}},
                "agent-1": {"id": "agent-1", "name": "调度专家", "type": "AGENT", "config": {"modelId": "model-1", "maxSteps": 3}},
                "model-1": {"id": "model-1", "name": "Qwen", "type": "MODEL", "config": {"model": "qwen"}},
            },
        )

        seen_prompts = []

        async def mock_model(_cfg, prompt, _history, options):
            seen_prompts.append((prompt, bool(options["tools"])))
            yield f"OK<{prompt[:28]}>"

        sub_events = []
        node_events = []

        async def emit_node(kind, payload, _node_type, _state):
            node_events.append((kind, payload))
            return True

        adapter = build_ai_node_executor(
            agent_runtime=AgentRuntime(None, mock_model),
            knowledge_search=lambda _s, _id, q, k: {"items": [{"content": f"规程({q},k={k})"}]},
            graph_query=lambda _s, _id, args: {"summary": f"图谱({args['query']},d={args['maxDepth']})"},
            capability_invoker=lambda _s, _id, args, _ev: {"value": f"负荷={args['metric']}"},
        )

        result = asyncio.run(
            execute_workflow_graph(
                self._build_full_ai_workflow(),
                json.dumps({"question": "主变过温"}, ensure_ascii=False),
                emit_node,
                scope=scope,
                ai_adapter=adapter,
                emit_sub_event=lambda k, p: sub_events.append((k, p)),
            )
        )

        self.assertIn("final", result)
        self.assertIn("OK<综合:", result["final"])
        # 验证 SKILL 节点注入了 Skill 加载提示语
        self.assertTrue(any("故障诊断技能" in p for p, _ in seen_prompts))
        # 验证子事件均附带 nodeId
        self.assertTrue(any(p.get("nodeId") == "sk" for _, p in sub_events))
        self.assertTrue(any(p.get("nodeId") == "lm" for _, p in sub_events))


class SessionSharesContractTest(unittest.TestCase):
    """单元 23（会话分享）：创建/冻结/查看/撤销与归属权限边界。"""

    def setUp(self):
        self.engine = _create_memory_pg_like_engine()
        self.actors = {
            "u1": _make_actor("u1"),
            "u2": _make_actor("u2"),
            "key1": _make_actor("key1", api_key=True),
        }
        now = datetime.now(timezone.utc)
        with self.engine.begin() as db:
            db.execute(
                text(
                    """
                    INSERT INTO newplatform.chat_session(id, owner_principal_id, title, created_at, updated_at)
                    VALUES ('sess-1', 'u1', '光伏电站分析会话', :now, :now)
                    """
                ),
                {"now": now},
            )
            db.execute(
                text(
                    """
                    INSERT INTO newplatform.chat_message(id, owner_principal_id, session_id, role, content, sent_at, created_at, updated_at)
                    VALUES
                      ('m1', 'u1', 'sess-1', 'user', '第一问', :t1, :t1, :t1),
                      ('m2', 'u1', 'sess-1', 'system', '内部系统消息不应泄露', :t2, :t2, :t2),
                      ('m3', 'u1', 'sess-1', 'assistant', '第一答', :t3, :t3, :t3)
                    """
                ),
                {"t1": now, "t2": now + timedelta(seconds=1), "t3": now + timedelta(seconds=2)},
            )
        self.client = TestClient(_make_test_app(self.engine, self.actors))

    def test_share_lifecycle_freeze_and_permissions(self):
        with patch("service.session_shares.lock"), patch("service.session_shares.audit"):
            # 非本人不能分享他人会话
            resp_deny = self.client.post("/api/session-shares", json={"sessionId": "sess-1"}, headers={"X-Test-User": "u2"})
            self.assertEqual(resp_deny.status_code, 403)

            # API Key 拒绝访问分享接口
            resp_key = self.client.post("/api/session-shares", json={"sessionId": "sess-1"}, headers={"X-Test-User": "key1"})
            self.assertEqual(resp_key.status_code, 403)

            # 本人创建分享
            resp1 = self.client.post("/api/session-shares", json={"sessionId": "sess-1"}, headers={"X-Test-User": "u1"})
            self.assertEqual(resp1.status_code, 200)
            link1 = resp1.json()
            self.assertEqual(link1["url"], f"/shared/chats/{link1['id']}")
            self.assertEqual(link1["title"], "光伏电站分析会话")

            # 创建后继续向源会话追加消息，验证快照冻结不变化
            later = datetime.now(timezone.utc) + timedelta(minutes=1)
            with self.engine.begin() as db:
                db.execute(
                    text(
                        """
                        INSERT INTO newplatform.chat_message(id, owner_principal_id, session_id, role, content, sent_at, created_at, updated_at)
                        VALUES ('m4', 'u1', 'sess-1', 'user', '后续新增提问', :t, :t, :t)
                        """
                    ),
                    {"t": later},
                )

            # 他人登录可只读查看，不含 sessionId 且不含 system/后续消息
            view1 = self.client.get(f"/api/session-shares/{link1['id']}", headers={"X-Test-User": "u2"})
            self.assertEqual(view1.status_code, 200)
            data1 = view1.json()
            self.assertNotIn("sessionId", data1)
            self.assertEqual([m["role"] for m in data1["messages"]], ["user", "assistant"])
            self.assertEqual([m["content"] for m in data1["messages"]], ["第一问", "第一答"])

            # 重新创建分享自动撤销旧链接，并冻结最新消息
            resp2 = self.client.post("/api/session-shares", json={"sessionId": "sess-1"}, headers={"X-Test-User": "u1"})
            self.assertEqual(resp2.status_code, 200)
            link2 = resp2.json()
            self.assertEqual(self.client.get(f"/api/session-shares/{link1['id']}", headers={"X-Test-User": "u2"}).status_code, 404)
            view2 = self.client.get(f"/api/session-shares/{link2['id']}", headers={"X-Test-User": "u2"}).json()
            self.assertEqual(len(view2["messages"]), 3)

            # 非所有者不可撤销
            self.assertEqual(
                self.client.delete(f"/api/session-shares/{link2['id']}", headers={"X-Test-User": "u2"}).status_code,
                403,
            )

            # 源会话删除后，分享立即可读失效（404），但所有者仍可撤销墓碑且重复撤销幂等
            with self.engine.begin() as db:
                db.execute(text("UPDATE newplatform.chat_session SET status_cd = 'DELETED' WHERE id = 'sess-1'"))
            self.assertEqual(self.client.get(f"/api/session-shares/{link2['id']}", headers={"X-Test-User": "u2"}).status_code, 404)
            rev1 = self.client.delete(f"/api/session-shares/{link2['id']}", headers={"X-Test-User": "u1"})
            self.assertEqual(rev1.status_code, 200)
            self.assertEqual(rev1.json(), {"id": link2["id"], "revoked": True})
            rev2 = self.client.delete(f"/api/session-shares/{link2['id']}", headers={"X-Test-User": "u1"})
            self.assertEqual(rev2.status_code, 200)
            self.assertEqual(rev2.json(), {"id": link2["id"], "revoked": True})


class SchedulesContractTest(unittest.TestCase):
    """单元 24：用户级定时计划 CRUD、启停、手动触发、触发历史及 RUN/HTTP_REQUEST 幂等领取。"""

    def setUp(self):
        self.engine = _create_memory_pg_like_engine()
        self.actors = {
            "u1": _make_actor("u1"),
            "u2": _make_actor("u2"),
            "admin": _make_actor("admin", admin=True),
        }
        self.started_runs = []
        self.http_calls = []

        self.resource_catalog = {
            "wf-1": {
                "id": "wf-1",
                "name": "日报工作流",
                "type": "WORKFLOW",
                "publishedVersion": 2,
                "revisionId": "rev-wf-2",
                "config": {},
            },
            "http-1": {
                "id": "http-1",
                "name": "指标上报接口",
                "type": "HTTP_REQUEST",
                "publishedVersion": 3,
                "revisionId": "rev-http-3",
                "config": {
                    "inputSchema": {
                        "type": "object",
                        "required": ["runTime", "station"],
                        "properties": {
                            "runTime": {"type": "string"},
                            "station": {"type": "string"},
                            "count": {"type": "integer"},
                        },
                    }
                },
            },
        }

        def fake_freezer(actor, run_id, res_id):
            if res_id not in self.resource_catalog:
                raise SessionError(404, "NOT_FOUND", "资源不存在")
            return ExecutionScope(
                actor=actor,
                run_id=run_id,
                entry_resource_id=res_id,
                resources={res_id: self.resource_catalog[res_id]},
            )

        def fake_run_starter(actor, sched_id, res_id, params, trig_id, _res):
            run_id = f"run-{len(self.started_runs) + 1}"
            self.started_runs.append((actor["userId"], sched_id, res_id, params, trig_id, run_id))
            with self.engine.begin() as db:
                db.execute(
                    text(
                        """
                        INSERT INTO newplatform.runtime_run(id, entry_resource_id, owner_principal_id, run_status, status_cd)
                        VALUES (:id, :res, :owner, 'RUNNING', 'VALID')
                        """
                    ),
                    {"id": run_id, "res": res_id, "owner": actor["userId"]},
                )
            return {"id": run_id}

        def fake_http_invoker(scope, res_id, args, source):
            self.http_calls.append((scope.actor["userId"], res_id, args, source))
            return {"statusCode": 200, "method": "POST", "elapsedMs": 42}

        self.schedule_service = ScheduleService(
            self.engine,
            run_starter=fake_run_starter,
            http_request_invoker=fake_http_invoker,
            actor_resolver=lambda uid: self.actors[uid],
            scope_freezer=fake_freezer,
            access_checker=lambda _actor, _res: None,
        )
        # 植入一条系统内置计划用于验证权限与不可变边界
        now = datetime.now(timezone.utc)
        with self.engine.begin() as db:
            db.execute(
                text(
                    """
                    INSERT INTO newplatform.auto_schedule(
                      id, owner_principal_id, target_type, system_managed, name, trigger_kind,
                      cron_expression, time_zone, parameters, misfire_policy, overlap_policy,
                      enabled, next_at, scheduled_created_at, business_updated_at, status_cd, created_at, updated_at
                    ) VALUES (
                      'system-investment-attachments', 'admin', 'HTTP', 1, '投资项目及全局附件同步', 'CRON',
                      '0 0 1 * * *', 'Asia/Shanghai', '{}', 'COALESCE', 'SKIP',
                      1, :now, :now, :now, 'VALID', :now, :now
                    )
                    """
                ),
                {"now": now},
            )
        self.client = TestClient(_make_test_app(self.engine, self.actors, schedule_service=self.schedule_service))

    def test_cron_parser_and_scheduled_parameters(self):
        # 5 段与 6 段均合法
        parse_cron("*/15 8-18 * * MON-FRI")
        parse_cron("0 30 9 * * *")
        after = datetime(2026, 12, 22, 0, 59, 50, tzinfo=timezone.utc)  # 上海 08:59:50
        nxt = next_cron_time("0 0 9 * * *", "Asia/Shanghai", after)
        self.assertEqual(nxt, datetime(2026, 12, 22, 1, 0, 0, tzinfo=timezone.utc))

        with self.assertRaises(SessionError) as bad_cron:
            parse_cron("bad cron")
        self.assertEqual((bad_cron.exception.status, bad_cron.exception.code), (400, "VALIDATION_FAILED"))

        # $source=scheduledAt 仅可绑定到 string 参数
        cfg = self.resource_catalog["http-1"]["config"]
        resolved = resolve_scheduled_parameters(
            {"runTime": {"$source": "scheduledAt"}, "station": "S1"}, "2026-12-22T01:00:00Z", cfg
        )
        self.assertEqual(resolved["runTime"], "2026-12-22T01:00:00Z")

        with self.assertRaises(SessionError) as non_str:
            resolve_scheduled_parameters(
                {"runTime": "x", "station": "S1", "count": {"$source": "scheduledAt"}}, "2026-12-22T01:00:00Z", cfg
            )
        self.assertEqual((non_str.exception.status, non_str.exception.code), (400, "VALIDATION_FAILED"))

    def test_crud_toggle_permissions_and_system_schedule_immutable(self):
        with patch("service.schedules.lock"), patch("service.schedules.audit"), patch("controller.schedules.audit"):
            # 普通用户不可访问内置计划，管理员可看但不可编辑/删除
            self.assertEqual(
                self.client.get("/api/schedules/system-investment-attachments", headers={"X-Test-User": "u1"}).status_code,
                403,
            )
            self.assertEqual(
                self.client.get("/api/schedules/system-investment-attachments", headers={"X-Test-User": "admin"}).status_code,
                200,
            )
            edit_sys = self.client.put(
                "/api/schedules/system-investment-attachments",
                json={"enabled": False},
                headers={"X-Test-User": "admin"},
            )
            self.assertEqual(edit_sys.status_code, 409)
            self.assertEqual(edit_sys.json()["code"], "SYSTEM_SCHEDULE_IMMUTABLE")

            # 创建用户级 RUN 计划
            create_resp = self.client.post(
                "/api/schedules",
                json={
                    "name": "每日巡检日报",
                    "resourceId": "wf-1",
                    "kind": "INTERVAL",
                    "intervalSeconds": 60,
                    "overlapPolicy": "QUEUE",
                    "maxQueued": 1,
                    "parameters": {"region": "华南"},
                },
                headers={"X-Test-User": "u1"},
            )
            self.assertEqual(create_resp.status_code, 200)
            sched = create_resp.json()
            self.assertEqual(sched["targetType"], "RUN")
            self.assertTrue(sched["enabled"])
            self.assertNotIn("resources", sched)

            # 他人不可读取或删除
            self.assertEqual(self.client.get(f"/api/schedules/{sched['id']}", headers={"X-Test-User": "u2"}).status_code, 403)
            self.assertEqual(self.client.delete(f"/api/schedules/{sched['id']}", headers={"X-Test-User": "u2"}).status_code, 403)

            # 创建后禁止修改 targetType
            bad_update = self.client.put(
                f"/api/schedules/{sched['id']}",
                json={"targetType": "HTTP_REQUEST"},
                headers={"X-Test-User": "u1"},
            )
            self.assertEqual(bad_update.status_code, 400)

            # 启停切换与分页汇总
            toggle = self.client.put(
                f"/api/schedules/{sched['id']}",
                json={"enabled": False},
                headers={"X-Test-User": "u1"},
            )
            self.assertEqual(toggle.status_code, 200)
            self.assertFalse(toggle.json()["enabled"])

            page = self.client.get("/api/schedules?page=1&pageSize=10", headers={"X-Test-User": "u1"}).json()
            self.assertEqual(page["total"], 1)
            self.assertEqual(page["summary"]["disabled"], 1)
            self.assertEqual(page["summary"]["enabled"], 0)

            # save_creation 版本冲突校验
            with self.assertRaises(SessionError) as ver_err:
                self.schedule_service.save_creation(
                    self.actors["u1"],
                    {"name": "创建校验", "resourceId": "wf-1", "kind": "INTERVAL", "intervalSeconds": 30},
                    expected_version=99,
                )
            self.assertEqual((ver_err.exception.status, ver_err.exception.code), (409, "RESOURCE_VERSION_CHANGED"))

            # 删除计划
            del_resp = self.client.delete(f"/api/schedules/{sched['id']}", headers={"X-Test-User": "u1"})
            self.assertEqual(del_resp.status_code, 200)
            self.assertEqual(del_resp.json(), {"id": sched["id"], "deleted": True})

    def test_manual_trigger_idempotency_queue_reconcile_and_http_request_tick(self):
        fake_snaps = {
            item["revisionId"]: item for item in self.resource_catalog.values()
        }
        with (
            patch("service.schedules.lock"),
            patch("service.schedules.audit"),
            patch("controller.schedules.audit"),
            patch("service.schedules.snapshots", side_effect=lambda _db, revs: {r: fake_snaps[r] for r in revs if r in fake_snaps}),
        ):
            # 1. 创建 RUN 计划（overlapPolicy=QUEUE, maxQueued=1）
            sched = self.client.post(
                "/api/schedules",
                json={
                    "name": "幂等与队列测试",
                    "resourceId": "wf-1",
                    "kind": "INTERVAL",
                    "intervalSeconds": 300,
                    "overlapPolicy": "QUEUE",
                    "maxQueued": 1,
                    "parameters": {"k": "v"},
                },
                headers={"X-Test-User": "u1"},
            ).json()

            # 同一 clientRequestId 触发两次 -> 幂等返回同一触发且只启动 1 次 Run
            t1 = self.client.post(
                f"/api/schedules/{sched['id']}/trigger",
                json={"clientRequestId": "idem-key-1"},
                headers={"X-Test-User": "u1"},
            ).json()
            t1_dup = self.client.post(
                f"/api/schedules/{sched['id']}/trigger",
                json={"clientRequestId": "idem-key-1"},
                headers={"X-Test-User": "u1"},
            ).json()
            self.assertEqual(t1["id"], t1_dup["id"])
            self.assertEqual(t1["status"], "RUNNING")
            self.assertEqual(len(self.started_runs), 1)

            # 前一次仍在 RUNNING 时，第二次不同键进入 QUEUED，第三次触发满队 SKIPPED_QUEUE_FULL
            t2 = self.client.post(
                f"/api/schedules/{sched['id']}/trigger",
                json={"clientRequestId": "idem-key-2"},
                headers={"X-Test-User": "u1"},
            ).json()
            self.assertEqual(t2["status"], "QUEUED")
            t3 = self.client.post(
                f"/api/schedules/{sched['id']}/trigger",
                json={"clientRequestId": "idem-key-3"},
                headers={"X-Test-User": "u1"},
            ).json()
            self.assertEqual(t3["status"], "SKIPPED_QUEUE_FULL")

            # 将 run-1 标记为 COMPLETED 后运行 tick -> reconcile 同步终态并自动推进 QUEUED 的 t2
            with self.engine.begin() as db:
                db.execute(text("UPDATE newplatform.runtime_run SET run_status = 'COMPLETED' WHERE id = 'run-1'"))
            dispatched = self.schedule_service.tick(now=datetime.now(timezone.utc))
            self.assertIn(t2["id"], dispatched)
            self.assertEqual(len(self.started_runs), 2)

            # 查询触发历史
            history = self.client.get(f"/api/schedules/{sched['id']}/triggers", headers={"X-Test-User": "u1"}).json()
            self.assertEqual(len(history), 3)

            # 2. 创建 HTTP_REQUEST 计划（默认 enabled=False，启用后由 tick 按 $source=scheduledAt 执行）
            due_time = datetime.now(timezone.utc) - timedelta(seconds=1)
            http_sched = self.client.post(
                "/api/schedules",
                json={
                    "name": "定时上报HTTP",
                    "targetType": "HTTP_REQUEST",
                    "resourceId": "http-1",
                    "kind": "ONCE",
                    "at": due_time.isoformat().replace("+00:00", "Z"),
                    "misfirePolicy": "COALESCE",
                    "parameters": {"runTime": {"$source": "scheduledAt"}, "station": "SZ-01"},
                },
                headers={"X-Test-User": "u1"},
            ).json()
            self.assertFalse(http_sched["enabled"])
            self.client.put(f"/api/schedules/{http_sched['id']}", json={"enabled": True}, headers={"X-Test-User": "u1"})

            dispatched_http = self.schedule_service.tick(now=datetime.now(timezone.utc))
            self.assertEqual(len(dispatched_http), 1)
            self.assertEqual(len(self.http_calls), 1)
            self.assertEqual(self.http_calls[0][2]["station"], "SZ-01")
            self.assertTrue(self.http_calls[0][2]["runTime"].endswith("Z"))
            # ONCE 计划执行后自动关闭
            after_http = self.client.get(f"/api/schedules/{http_sched['id']}", headers={"X-Test-User": "u1"}).json()
            self.assertFalse(after_http["enabled"])
            http_triggers = self.client.get(f"/api/schedules/{http_sched['id']}/triggers", headers={"X-Test-User": "u1"}).json()
            self.assertEqual(http_triggers[0]["status"], "SUCCEEDED")
            self.assertIn("HTTP 200 POST 42ms", http_triggers[0]["summary"])

            # 3. 站内通知与重启恢复校验
            self.schedule_service._write_notification("u1", "run-1", "测试通知", "配额提醒")
            notifs = self.client.get("/api/notifications", headers={"X-Test-User": "u1"}).json()
            self.assertEqual(len(notifs), 1)
            self.assertEqual(notifs[0]["title"], "测试通知")
            self.assertEqual(self.client.get("/api/notifications", headers={"X-Test-User": "u2"}).json(), [])

            # 启动中断恢复：对无 runId 的 CLAIMED/HTTP 触发标为 INTERRUPTED
            now = datetime.now(timezone.utc)
            with self.engine.begin() as db:
                db.execute(
                    text(
                        """
                        INSERT INTO newplatform.auto_trigger(
                          id, owner_principal_id, schedule_id, target_type, trigger_status, parameters,
                          triggered_created_at, business_updated_at, status_cd, created_at, updated_at
                        ) VALUES ('orphan-1', 'u1', :sid, 'HTTP_REQUEST', 'RUNNING', '{}', :now, :now, 'VALID', :now, :now)
                        """
                    ),
                    {"sid": http_sched["id"], "now": now},
                )
            recovered = self.schedule_service.recover_interrupted_triggers()
            self.assertGreaterEqual(recovered, 1)

            # 4. misfirePolicy=SKIP 超过 5 秒错过自动跳过
            late_due = datetime.now(timezone.utc) - timedelta(seconds=30)
            misfire_sched = self.client.post(
                "/api/schedules",
                json={
                    "name": "错过跳过测试",
                    "resourceId": "wf-1",
                    "kind": "ONCE",
                    "at": late_due.isoformat().replace("+00:00", "Z"),
                    "misfirePolicy": "SKIP",
                },
                headers={"X-Test-User": "u1"},
            ).json()
            self.schedule_service.tick(now=datetime.now(timezone.utc))
            misfire_triggers = self.client.get(
                f"/api/schedules/{misfire_sched['id']}/triggers", headers={"X-Test-User": "u1"}
            ).json()
            self.assertEqual(len(misfire_triggers), 1)
            self.assertEqual(misfire_triggers[0]["status"], "SKIPPED_MISFIRE")


if __name__ == "__main__":
    unittest.main()
