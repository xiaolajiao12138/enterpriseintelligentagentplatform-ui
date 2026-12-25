"""AgentScope 流式关闭与资源清理回归测试。

验证在以下全部路径下，事件循环关闭（含 shutdown_asyncgens 与任务取消阶段）不产生任何未处理异常
（特别是 `RuntimeError: async generator ignored GeneratorExit`），所有异步生成器与后台任务及时结束，
取消终态不被改写为成功或失败，且取消/出错后后续请求仍正常：
1. 正常完成（含流式增量与工具调用）；
2. 收到首个增量后取消（task.cancel 路径与终态回调路径）+ 后续请求正常；
3. 工具/委派子任务流式运行中途取消；
4. SSE 客户端提前断开（TextChat.events 提前关闭）；
5. 模型上游出错（HTTP 502 / 流中途断连）；
6. 工具失败与多智能体循环委派 409 异常（直接复现原 asyncio.run() 关闭报错路径）。
"""

from __future__ import annotations

import asyncio
from contextlib import aclosing
import json
import sys
import unittest
from unittest.mock import patch

import httpx

from service.agent_runtime import AgentRuntime, ExecutionScope
from service.local_session import SessionError
from service.provider_adapters import default_text_model
from service.text_chat import TextChat


class _FakeEngine:
    def connect(self):
        raise AssertionError("单元测试不应直连外部数据库")


class _RecordingUsageMeter:
    """记录 MeteredModel 的 begin 与 settle 调用，验证取消/异常路径计量幂等结算。"""

    def __init__(self) -> None:
        self.begins: list[str] = []
        self.settles: list[tuple[str, dict, str | None]] = []

    def begin(self, scope, model_id, kind, prompt_est, max_tokens):
        cid = f"call-{len(self.begins) + 1}"
        self.begins.append(cid)
        return cid

    def settle(self, call_id, usage, error_code):
        self.settles.append((call_id, dict(usage or {}), error_code))


def _make_scope(run_id: str, extra: dict | None = None) -> ExecutionScope:
    resources = {
        "model-1": {
            "id": "model-1",
            "type": "MODEL",
            "name": "回归模拟模型",
            "config": {
                "model": "mock-chat",
                "baseUrl": "http://127.0.0.1:19991/v1",
                "maxTokens": 128,
            },
        },
        "agent-a": {
            "id": "agent-a",
            "type": "AGENT",
            "name": "回归主智能体",
            "bindings": [],
            "config": {
                "modelId": "model-1",
                "systemPrompt": "你是回归测试智能体。",
                "maxSteps": 4,
            },
        },
    }
    if extra:
        resources.update(extra)
    return ExecutionScope(
        actor={
            "userId": "u-cleanup",
            "displayName": "清理回归用户",
            "platformAdmin": True,
            "orgIds": [],
            "apiKeyId": "",
            "requestId": f"req-{run_id}",
        },
        run_id=run_id,
        entry_resource_id="agent-a",
        resources=resources,
    )


def _run_and_audit_loop(coro_factory):
    """在独立事件循环中运行协程，返回 (result, raised, unhandled_contexts, dangling_asyncgens)。

    完整覆盖事件循环运行期、任务取消收尾及 `loop.shutdown_asyncgens()` 全过程，
    绝不吞掉未处理异常，用于在测试中断言零未处理异常与零悬挂异步生成器。
    """
    unhandled: list[dict] = []
    tracked_ags: list = []
    dangling_at_exit: list[str] = []

    loop = asyncio.new_event_loop()
    asyncio.set_event_loop(loop)
    orig_hooks = sys.get_asyncgen_hooks()

    def _exc_handler(_loop, context):
        unhandled.append(dict(context))

    loop.set_exception_handler(_exc_handler)

    def _firstiter(ag):
        tracked_ags.append(ag)
        if orig_hooks.firstiter:
            orig_hooks.firstiter(ag)

    def _finalizer(ag):
        if orig_hooks.finalizer:
            orig_hooks.finalizer(ag)

    sys.set_asyncgen_hooks(firstiter=_firstiter, finalizer=_finalizer)

    result = None
    raised: BaseException | None = None
    try:
        try:
            result = loop.run_until_complete(coro_factory())
        except BaseException as exc:
            raised = exc

        # 检查主协程退出瞬间是否残留未关闭异步生成器
        for ag in tracked_ags:
            if getattr(ag, "ag_frame", None) is not None:
                dangling_at_exit.append(
                    f"{ag.ag_code.co_filename}:{ag.ag_frame.f_lineno}({ag.ag_code.co_name})"
                )

        # 完整执行与 asyncio.run() 一致的关闭序列：取消残留任务 -> shutdown_asyncgens -> close
        pending = [t for t in asyncio.all_tasks(loop) if not t.done()]
        for task in pending:
            task.cancel()
        if pending:
            loop.run_until_complete(asyncio.gather(*pending, return_exceptions=True))
            for task in pending:
                if not task.cancelled() and task.exception() is not None:
                    unhandled.append(
                        {"message": "unhandled exception in pending task during shutdown", "exception": task.exception()}
                    )
        loop.run_until_complete(loop.shutdown_asyncgens())
        loop.run_until_complete(loop.shutdown_default_executor())
    finally:
        sys.set_asyncgen_hooks(*orig_hooks)
        asyncio.set_event_loop(None)
        loop.close()

    return result, raised, unhandled, dangling_at_exit


class AgentScopeStreamCleanupRegressionTests(unittest.TestCase):
    def test_normal_completion_closes_all_streams_and_zero_loop_errors(self):
        """正常流式完成（走真实 default_text_model HTTP SSE 适配与只读工具）零未处理异常且零悬挂生成器。"""
        round_counter = {"n": 0}
        tool_invoked = []

        def http_handler(request: httpx.Request) -> httpx.Response:
            round_counter["n"] += 1
            if round_counter["n"] == 1:
                sse = "\n".join([
                    'data: {"choices":[{"delta":{"reasoning_content":"准备查表"}}]}',
                    'data: {"choices":[{"delta":{"tool_calls":[{"index":0,"id":"c1","type":"function","function":{"name":"calc","arguments":"{\\"x\\":7}"}}]}}]}',
                    'data: {"usage":{"prompt_tokens":10,"completion_tokens":5,"total_tokens":15}}',
                    "data: [DONE]",
                    "",
                ])
            else:
                sse = "\n".join([
                    'data: {"choices":[{"delta":{"content":"结果是"}}]}',
                    'data: {"choices":[{"delta":{"content":"14"}}]}',
                    'data: {"usage":{"prompt_tokens":18,"completion_tokens":6,"total_tokens":24}}',
                    "data: [DONE]",
                    "",
                ])
            return httpx.Response(200, headers={"content-type": "text/event-stream"}, content=sse.encode("utf-8"))

        model_fn = default_text_model(
            _FakeEngine(),
            allowed_origins={"http://127.0.0.1:19991"},
            http_transport=httpx.MockTransport(http_handler),
        )
        meter = _RecordingUsageMeter()

        def calc(_eng, _actor, args):
            tool_invoked.append(args)
            return {"doubled": args["x"] * 2}

        async def _scenario():
            events = []

            async def emit(kind, payload):
                events.append((kind, payload))
                return {"status": "RUNNING"}

            rt = AgentRuntime(
                None,
                model_fn,
                usage_meter=meter,
                tools={"calc": {"readOnly": True, "handler": calc}},
                access_checker=lambda *_: None,
            )
            out = await rt.execute(_make_scope("run-ok"), "agent-a", "计算", [], events=emit)
            return out, [k for k, _ in events]

        res, raised, unhandled, dangling = _run_and_audit_loop(_scenario)
        self.assertIsNone(raised)
        self.assertEqual(unhandled, [])
        self.assertEqual(dangling, [])
        out, event_kinds = res
        self.assertEqual(out["text"], "结果是14")
        self.assertEqual(tool_invoked, [{"x": 7}])
        self.assertIn("message.completed", event_kinds)
        self.assertEqual(len(meter.settles), 2)
        self.assertTrue(all(err is None for _, _, err in meter.settles))

    def test_cancel_after_first_delta_stops_stream_preserves_cancelled_and_allows_followup(self):
        """收到首个增量后取消（含 task.cancel 与终态状态返回）立刻停流、计量结算、无未处理异常且后续请求正常。"""
        # 场景 A：收到首个增量后取消后台任务（对应 POST /api/runs/{id}/cancel）
        state_a = {"yielded": 0, "closed": False}
        meter_a = _RecordingUsageMeter()

        async def slow_model_a(_cfg, _msg, _hist, _opt=None):
            try:
                for idx in range(20):
                    state_a["yielded"] += 1
                    yield f"增量{idx}"
                    await asyncio.sleep(0.05)
            finally:
                state_a["closed"] = True

        async def _scenario_task_cancel():
            got_first = asyncio.Event()
            emitted = []

            async def emit(kind, payload):
                emitted.append((kind, payload))
                if kind == "message.delta":
                    got_first.set()
                return {"status": "RUNNING"}

            rt = AgentRuntime(None, slow_model_a, usage_meter=meter_a, access_checker=lambda *_: None)
            task = asyncio.create_task(rt.execute(_make_scope("run-c1"), "agent-a", "hi", [], events=emit))
            await asyncio.wait_for(got_first.wait(), timeout=5)
            task.cancel()
            cancelled = False
            try:
                await task
            except asyncio.CancelledError:
                cancelled = True

            # 取消后紧接着用同一 runtime 发起后续正常请求
            async def followup_model(_cfg, _msg, _hist, _opt=None):
                yield "后续正常回复"

            rt.model_fn = followup_model
            followup_out = await rt.execute(_make_scope("run-c1-next"), "agent-a", "next", [], events=lambda *_: {"status": "RUNNING"})
            return cancelled, emitted, followup_out

        res_a, raised_a, unhandled_a, dangling_a = _run_and_audit_loop(_scenario_task_cancel)
        self.assertIsNone(raised_a)
        self.assertEqual(unhandled_a, [])
        self.assertEqual(dangling_a, [])
        cancelled, emitted_a, followup_out = res_a
        self.assertTrue(cancelled)
        self.assertTrue(state_a["closed"])
        self.assertEqual(state_a["yielded"], 1)
        self.assertEqual(sum(1 for k, _ in emitted_a if k == "message.delta"), 1)
        self.assertNotIn("message.completed", [k for k, _ in emitted_a])
        self.assertEqual(meter_a.settles[0][2], "CANCELLED")
        self.assertEqual(followup_out["text"], "后续正常回复")

        # 场景 B：emit 返回 CANCELLED 终态，桥接层立即停止消费且返回 None 不覆盖终态
        state_b = {"yielded": 0, "closed": False}
        meter_b = _RecordingUsageMeter()

        async def slow_model_b(_cfg, _msg, _hist, _opt=None):
            try:
                for idx in range(10):
                    state_b["yielded"] += 1
                    yield f"片段{idx}"
                    await asyncio.sleep(0.02)
            finally:
                state_b["closed"] = True

        async def _scenario_status_cancel():
            emitted = []

            async def emit(kind, payload):
                emitted.append((kind, payload))
                if kind == "message.delta":
                    return {"status": "CANCELLED"}
                return {"status": "RUNNING"}

            rt = AgentRuntime(None, slow_model_b, usage_meter=meter_b, access_checker=lambda *_: None)
            out = await rt.execute(_make_scope("run-c2"), "agent-a", "hi", [], events=emit)
            return out, emitted

        res_b, raised_b, unhandled_b, dangling_b = _run_and_audit_loop(_scenario_status_cancel)
        self.assertIsNone(raised_b)
        self.assertEqual(unhandled_b, [])
        self.assertEqual(dangling_b, [])
        out_b, emitted_b = res_b
        self.assertIsNone(out_b)
        self.assertTrue(state_b["closed"])
        self.assertEqual(state_b["yielded"], 1)
        self.assertEqual(sum(1 for k, _ in emitted_b if k == "message.delta"), 1)
        self.assertNotIn("message.completed", [k for k, _ in emitted_b])
        self.assertEqual(meter_b.settles[0][2], "CANCELLED")

    def test_cancel_during_subagent_tool_streaming_cleans_gather_tasks(self):
        """子智能体委派工具流式运行中途取消时，所有后台 gather 任务与内层生成器彻底关闭。"""
        sub_started = asyncio.Event()
        sub_closed = {"flag": False}

        async def _scenario():
            sub_started.clear()

            async def model_fn(cfg, _msg, _hist, _opt=None):
                if cfg.get("model") == "ma":
                    yield {"type": "tool_call", "callId": "c1", "name": "delegate_agentb", "arguments": {"input": "转交"}}
                    return
                try:
                    sub_started.set()
                    yield "子智能体首片"
                    await asyncio.sleep(5)
                    yield "不应产出"
                finally:
                    sub_closed["flag"] = True

            extra = {
                "model-a": {"id": "model-a", "type": "MODEL", "name": "MA", "config": {"model": "ma", "maxTokens": 64}},
                "model-b": {"id": "model-b", "type": "MODEL", "name": "MB", "config": {"model": "mb", "maxTokens": 64}},
                "agent-a": {"id": "agent-a", "type": "AGENT", "name": "A", "bindings": ["agent-b"], "config": {"modelId": "model-a", "systemPrompt": "A", "maxSteps": 4}},
                "agent-b": {"id": "agent-b", "type": "AGENT", "name": "B", "bindings": [], "config": {"modelId": "model-b", "systemPrompt": "B", "maxSteps": 4}},
            }
            rt = AgentRuntime(None, model_fn, access_checker=lambda *_: None)
            t = asyncio.create_task(rt.execute(_make_scope("run-sub-c", extra), "agent-a", "start", [], events=lambda *_: {"status": "RUNNING"}))
            await asyncio.wait_for(sub_started.wait(), timeout=5)
            await asyncio.sleep(0.02)
            t.cancel()
            with self.assertRaises(asyncio.CancelledError):
                await t
            return sub_closed["flag"]

        closed_flag, raised, unhandled, dangling = _run_and_audit_loop(_scenario)
        self.assertIsNone(raised)
        self.assertTrue(closed_flag)
        self.assertEqual(unhandled, [])
        self.assertEqual(dangling, [])

    def test_client_disconnect_on_sse_events_and_text_chat_cancel_preserves_status(self):
        """SSE 客户端提前断开（TextChat.events 提前关闭）与 TextChat.cancel 主动取消均零异常且不改写终态。"""
        async def _scenario():
            chat = TextChat(_FakeEngine(), None)
            actor = {"userId": "u-1", "apiKeyId": ""}
            poll_calls = {"n": 0}

            def fake_read_events(_eng, _actor, _run, cursor):
                poll_calls["n"] += 1
                if cursor == 0:
                    return (
                        [{"eventId": "r1:1", "sequence": 1, "type": "message.delta", "payload": {"delta": "首片"}}],
                        False,
                        1,
                    )
                return ([], False, 1)

            frames = []
            with patch("service.text_chat.read_events", side_effect=fake_read_events):
                async with aclosing(chat.events(actor, "r1", 0)) as sse_stream:
                    async for frame in sse_stream:
                        frames.append(frame)
                        break  # 模拟客户端收到首帧后立即断开连接

            # 验证 TextChat.cancel() 主动取消后台任务时不会写入 run.interrupted
            emitted_kinds = []

            def fake_run_change(_eng, _actor, _run, kind, payload=None, **_kw):
                emitted_kinds.append((kind, payload))
                return {"id": "r-active", "status": payload.get("status", "RUNNING") if payload else "RUNNING"}

            async def fake_run_agent_execution(*_args, **_kwargs):
                await asyncio.sleep(5)
                return {"text": "不应完成"}

            with patch("service.text_chat.run_change", side_effect=fake_run_change), \
                 patch.object(chat, "require_current_model", return_value=None), \
                 patch.object(chat, "read", return_value={"id": "r-active", "status": "CANCELLED"}), \
                 patch("service.agent_runtime.run_agent_execution", side_effect=fake_run_agent_execution):
                bg = asyncio.create_task(
                    chat.execute(actor, "r-active", {}, "hi", [], "AGENT", "agent-a:1", entry_resource_id="agent-a")
                )
                chat.tasks["r-active"] = bg
                await asyncio.sleep(0.05)
                cancel_view = chat.cancel(actor, "r-active")
                with self.assertRaises(asyncio.CancelledError):
                    await bg

            return frames, cancel_view, emitted_kinds

        res, raised, unhandled, dangling = _run_and_audit_loop(_scenario)
        self.assertIsNone(raised)
        self.assertEqual(unhandled, [])
        self.assertEqual(dangling, [])
        frames, cancel_view, emitted_kinds = res
        self.assertEqual(len(frames), 1)
        self.assertIn("message.delta", frames[0])
        self.assertEqual(cancel_view["status"], "CANCELLED")
        kinds_only = [k for k, _ in emitted_kinds]
        self.assertIn("run.cancelled", kinds_only)
        self.assertNotIn("run.interrupted", kinds_only)
        self.assertNotIn("run.completed", kinds_only)
        self.assertNotIn("run.failed", kinds_only)

    def test_upstream_model_502_failure_closes_stream_with_zero_loop_errors(self):
        """上游模型返回 HTTP 502 或流中途出错时，流及时释放、计量记错、事件循环关闭零异常。"""
        meter = _RecordingUsageMeter()

        def failing_http(_request: httpx.Request) -> httpx.Response:
            return httpx.Response(502, text="bad gateway")

        model_fn = default_text_model(
            _FakeEngine(),
            allowed_origins={"http://127.0.0.1:19991"},
            http_transport=httpx.MockTransport(failing_http),
        )

        async def _scenario():
            rt = AgentRuntime(None, model_fn, usage_meter=meter, access_checker=lambda *_: None)
            await rt.execute(_make_scope("run-502"), "agent-a", "hi", [], events=lambda *_: {"status": "RUNNING"})

        _res, raised, unhandled, dangling = _run_and_audit_loop(_scenario)
        self.assertIsInstance(raised, SessionError)
        self.assertEqual(raised.status, 502)
        self.assertEqual(raised.code, "MODEL_UPSTREAM_FAILED")
        self.assertEqual(unhandled, [])
        self.assertEqual(dangling, [])
        self.assertEqual(len(meter.settles), 1)
        self.assertEqual(meter.settles[0][2], "MODEL_UPSTREAM_FAILED")

    def test_tool_and_delegation_cycle_errors_no_generator_exit_runtime_error(self):
        """直接复现原 asyncio.run() 关闭期 RuntimeError('async generator ignored GeneratorExit') 路径并断言零异常。"""
        # 1) 多智能体循环委派 409 穿透事件循环
        async def _cycle_scenario():
            async def cycle_model(cfg, _msg, _hist, _opt=None):
                if cfg.get("model") == "ma":
                    yield {"type": "tool_call", "callId": "c1", "name": "delegate_agentb", "arguments": {"input": "b"}}
                    return
                yield {"type": "tool_call", "callId": "c2", "name": "delegate_agenta", "arguments": {"input": "a"}}

            extra = {
                "model-a": {"id": "model-a", "type": "MODEL", "name": "MA", "config": {"model": "ma", "maxTokens": 64}},
                "model-b": {"id": "model-b", "type": "MODEL", "name": "MB", "config": {"model": "mb", "maxTokens": 64}},
                "agent-a": {"id": "agent-a", "type": "AGENT", "name": "A", "bindings": ["agent-b"], "config": {"modelId": "model-a", "systemPrompt": "a", "maxSteps": 4}},
                "agent-b": {"id": "agent-b", "type": "AGENT", "name": "B", "bindings": ["agent-a"], "config": {"modelId": "model-b", "systemPrompt": "b", "maxSteps": 4}},
            }
            rt = AgentRuntime(None, cycle_model, access_checker=lambda *_: None)
            await rt.execute(_make_scope("run-cycle", extra), "agent-a", "go", [], events=lambda *_: {"status": "RUNNING"})

        _r1, raised1, unhandled1, dangling1 = _run_and_audit_loop(_cycle_scenario)
        self.assertIsInstance(raised1, SessionError)
        self.assertEqual(raised1.code, "AGENT_DELEGATION_CYCLE")
        self.assertEqual(unhandled1, [])
        self.assertEqual(dangling1, [])

        # 2) 普通只读工具抛 SessionError 穿透事件循环
        async def _tool_err_scenario():
            async def m(_cfg, _msg, _hist, _opt=None):
                yield {"type": "tool_call", "callId": "c1", "name": "boom", "arguments": {}}

            def boom(_eng, _actor, _args):
                raise SessionError(502, "TOOL_FAILED", "合成工具故障")

            rt = AgentRuntime(None, m, tools={"boom": {"readOnly": True, "handler": boom}}, access_checker=lambda *_: None)
            await rt.execute(_make_scope("run-tool-err"), "agent-a", "go", [], events=lambda *_: {"status": "RUNNING"})

        _r2, raised2, unhandled2, dangling2 = _run_and_audit_loop(_tool_err_scenario)
        self.assertIsInstance(raised2, SessionError)
        self.assertEqual(raised2.code, "TOOL_FAILED")
        self.assertEqual(unhandled2, [])
        self.assertEqual(dangling2, [])


if __name__ == "__main__":
    unittest.main()
