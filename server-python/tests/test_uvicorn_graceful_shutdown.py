"""Uvicorn 优雅停机与聊天后台任务排空单元测试。

覆盖：
1. 宽限期内自然结束：保留 COMPLETED 与 run.completed，计量正常结算一次，任务表清空；
2. 超过宽限期超时中断：主动取消 AgentScope 任务、关闭上游流、不再产出增量、计量仅结算一次、
   持久化唯一一次 INTERRUPTED + SERVICE_SHUTDOWN，且仍连接的 SSE 流在结束前收到一次 run.interrupted；
3. 客户端提前断开 SSE 连接后的停机清理与数据库收尾；
4. 显式取消（CANCELLED）先于停机发生时，终态不被覆盖为 INTERRUPTED；
5. Uvicorn Server 宽限期前置钩子自动发现、时间预算分配与卸载恢复。
"""

from __future__ import annotations

import asyncio
from contextlib import aclosing
import json
import sys
import unittest
from unittest.mock import patch

import uvicorn

from service.agent_runtime import ExecutionScope
from service.text_chat import TextChat
from service.text_chat_recovery import (
    ChatShutdownRegistry,
    _install_uvicorn_pre_shutdown_hook,
)


class _FakeEngine:
    def connect(self):
        raise AssertionError("单元测试不应直连外部数据库")


class _InMemoryRunStore:
    """模拟 PostgreSQL runtime_run 与 runtime_event 的原子状态机，验证终态唯一性与 SSE 序列。"""

    def __init__(self, run_id: str, owner: str = "u-1") -> None:
        self.run_id = run_id
        self.owner = owner
        self.status = "QUEUED"
        self.code = ""
        self.sequence = 0
        self.events: list[dict] = []

    def run_change(self, _engine, _actor, identifier, kind, payload=None, **_kwargs):
        assert identifier == self.run_id
        terminal = {"COMPLETED", "FAILED", "CANCELLED", "INTERRUPTED"}
        if self.status in terminal:
            return {"id": self.run_id, "status": self.status, "errorCode": self.code, "sequence": self.sequence}
        payload = dict(payload or {})
        if kind == "run.started":
            self.status = "RUNNING"
        elif kind in ("run.completed", "run.failed", "run.cancelled", "run.interrupted"):
            self.status = payload["status"]
            self.code = payload.get("code", "")
        self.sequence += 1
        self.events.append({
            "eventId": f"{self.run_id}:{self.sequence}",
            "runId": self.run_id,
            "sequence": self.sequence,
            "type": kind,
            "payload": payload,
        })
        return {"id": self.run_id, "status": self.status, "errorCode": self.code, "sequence": self.sequence}

    def read_events(self, _engine, _actor, identifier, cursor):
        assert identifier == self.run_id
        terminal = {"COMPLETED", "FAILED", "CANCELLED", "INTERRUPTED"}
        items = [e for e in self.events if e["sequence"] > cursor]
        return items, (self.status in terminal), self.sequence


class _MeterStub:
    def __init__(self) -> None:
        self.begins = 0
        self.settles: list[tuple[str, str | None]] = []

    def begin(self, *_args):
        self.begins += 1
        return f"call-{self.begins}"

    def settle(self, call_id, _usage, error_code):
        self.settles.append((call_id, error_code))


def _make_scope(run_id: str) -> ExecutionScope:
    return ExecutionScope(
        actor={
            "userId": "u-1",
            "displayName": "测试用户",
            "platformAdmin": True,
            "orgIds": [],
            "apiKeyId": "",
            "requestId": f"req-{run_id}",
        },
        run_id=run_id,
        entry_resource_id="agent-a",
        resources={
            "model-1": {
                "id": "model-1",
                "type": "MODEL",
                "name": "模拟模型",
                "config": {"model": "m1", "maxTokens": 64},
            },
            "agent-a": {
                "id": "agent-a",
                "type": "AGENT",
                "name": "主智能体",
                "bindings": [],
                "config": {"modelId": "model-1", "systemPrompt": "你是助手", "maxSteps": 4},
            },
        },
    )


def _run_clean_loop(coro_fn):
    unhandled: list[dict] = []
    loop = asyncio.new_event_loop()
    asyncio.set_event_loop(loop)
    loop.set_exception_handler(lambda _l, ctx: unhandled.append(dict(ctx)))
    try:
        res = loop.run_until_complete(coro_fn())
        pending = [t for t in asyncio.all_tasks(loop) if not t.done()]
        loop.run_until_complete(loop.shutdown_asyncgens())
        loop.run_until_complete(loop.shutdown_default_executor())
        return res, unhandled, len(pending)
    finally:
        asyncio.set_event_loop(None)
        loop.close()


class UvicornGracefulShutdownUnitTests(unittest.TestCase):
    def test_grace_period_natural_completion_preserves_completed_and_sse(self):
        """宽限期内自然完成的 AgentScope 流保留 COMPLETED、run.completed，且任务表清空。"""
        store = _InMemoryRunStore("run-nat")
        meter = _MeterStub()
        upstream_closed = {"flag": False}

        async def fast_model(_cfg, _msg, _hist, _opt=None):
            try:
                yield "第一段"
                await asyncio.sleep(0.08)
                yield "第二段"
            finally:
                upstream_closed["flag"] = True

        async def _scenario():
            chat = TextChat(_FakeEngine(), fast_model, usage_meter=meter)
            actor = {"userId": "u-1", "apiKeyId": ""}
            scope = _make_scope("run-nat")
            first_delta = asyncio.Event()

            orig_rc = store.run_change

            def hooked_rc(*args, **kwargs):
                res = orig_rc(*args, **kwargs)
                if args[3] == "message.delta":
                    first_delta.set()
                return res

            sse_types: list[str] = []

            async def _consume_sse():
                async with aclosing(chat.events(actor, "run-nat", 0)) as stream:
                    async for raw in stream:
                        for line in raw.splitlines():
                            if line.startswith("data: "):
                                sse_types.append(json.loads(line[6:])["type"])

            with patch("service.text_chat.run_change", side_effect=hooked_rc), \
                 patch("service.text_chat.read_events", side_effect=store.read_events), \
                 patch.object(chat, "require_current_model", return_value=None):
                chat.schedule(actor, "run-nat", ({}, "你好", [], "AGENT", "agent-a:1", "agent-a", True, False, scope))
                sse_task = asyncio.create_task(_consume_sse())
                await asyncio.wait_for(first_delta.wait(), timeout=5)
                # 宽限期 1.5s 足以让 0.08s 的上游自然收尾
                await chat.shutdown_drain(grace_seconds=1.5)
                await asyncio.wait_for(sse_task, timeout=5)
            return sse_types, dict(chat.tasks)

        (sse_types, remaining_tasks), unhandled, pending_count = _run_clean_loop(_scenario)
        self.assertEqual(unhandled, [])
        self.assertEqual(pending_count, 0)
        self.assertEqual(remaining_tasks, {})
        self.assertTrue(upstream_closed["flag"])
        self.assertEqual(store.status, "COMPLETED")
        self.assertEqual(sse_types[-1], "run.completed")
        self.assertNotIn("run.interrupted", sse_types)
        self.assertEqual(meter.settles, [("call-1", None)])

    def test_exceeding_grace_period_interrupts_once_sends_sse_and_closes_upstream(self):
        """超过宽限期仍打开的上游流在停机时被主动关闭，SSE 收到唯一一次 run.interrupted，DB 记 SERVICE_SHUTDOWN。"""
        store = _InMemoryRunStore("run-to")
        meter = _MeterStub()
        upstream_state = {"closed": False, "extra_deltas": 0}

        async def hanging_model(_cfg, _msg, _hist, _opt=None):
            try:
                yield "首片增量"
                await asyncio.sleep(10)
                upstream_state["extra_deltas"] += 1
                yield "绝不应产出的增量"
            finally:
                upstream_state["closed"] = True

        async def _scenario():
            chat = TextChat(_FakeEngine(), hanging_model, usage_meter=meter)
            actor = {"userId": "u-1", "apiKeyId": ""}
            scope = _make_scope("run-to")
            first_delta = asyncio.Event()

            def hooked_rc(*args, **kwargs):
                res = store.run_change(*args, **kwargs)
                if args[3] == "message.delta":
                    first_delta.set()
                return res

            sse_frames: list[dict] = []

            async def _consume_sse():
                async with aclosing(chat.events(actor, "run-to", 0)) as stream:
                    async for raw in stream:
                        for line in raw.splitlines():
                            if line.startswith("data: "):
                                sse_frames.append(json.loads(line[6:]))

            with patch("service.text_chat.run_change", side_effect=hooked_rc), \
                 patch("service.text_chat.read_events", side_effect=store.read_events), \
                 patch.object(chat, "require_current_model", return_value=None):
                chat.schedule(actor, "run-to", ({}, "你好", [], "AGENT", "agent-a:1", "agent-a", True, False, scope))
                sse_task = asyncio.create_task(_consume_sse())
                await asyncio.wait_for(first_delta.wait(), timeout=5)
                # 短宽限期 0.15s 到期后主动中断并等待收尾
                await chat.shutdown_drain(grace_seconds=0.15)
                # 再次调用 shutdown_drain 验证幂等不重复写终态
                await chat.shutdown_drain(grace_seconds=0.0)
                await asyncio.wait_for(sse_task, timeout=5)
            return sse_frames, dict(chat.tasks)

        (sse_frames, remaining_tasks), unhandled, pending_count = _run_clean_loop(_scenario)
        self.assertEqual(unhandled, [])
        self.assertEqual(pending_count, 0)
        self.assertEqual(remaining_tasks, {})
        self.assertTrue(upstream_state["closed"])
        self.assertEqual(upstream_state["extra_deltas"], 0)
        self.assertEqual(store.status, "INTERRUPTED")
        self.assertEqual(store.code, "SERVICE_SHUTDOWN")
        interrupted_events = [e for e in store.events if e["type"] == "run.interrupted"]
        self.assertEqual(len(interrupted_events), 1)
        self.assertEqual(sse_frames[-1]["type"], "run.interrupted")
        self.assertEqual(sse_frames[-1]["payload"]["code"], "SERVICE_SHUTDOWN")
        self.assertEqual(sum(1 for f in sse_frames if f["type"] == "message.delta"), 1)
        self.assertEqual(meter.settles, [("call-1", "CANCELLED")])

    def test_client_disconnected_before_shutdown_still_cleans_upstream_and_db(self):
        """客户端提前断开 SSE 后触发停机，仍完成上游关闭、任务移除与数据库 INTERRUPTED 收尾。"""
        store = _InMemoryRunStore("run-disc")
        meter = _MeterStub()
        upstream_closed = {"flag": False}

        async def hanging_model(_cfg, _msg, _hist, _opt=None):
            try:
                yield "首片"
                await asyncio.sleep(10)
            finally:
                upstream_closed["flag"] = True

        async def _scenario():
            chat = TextChat(_FakeEngine(), hanging_model, usage_meter=meter)
            actor = {"userId": "u-1", "apiKeyId": ""}
            scope = _make_scope("run-disc")

            with patch("service.text_chat.run_change", side_effect=store.run_change), \
                 patch("service.text_chat.read_events", side_effect=store.read_events), \
                 patch.object(chat, "require_current_model", return_value=None):
                chat.schedule(actor, "run-disc", ({}, "你好", [], "AGENT", "agent-a:1", "agent-a", True, False, scope))
                # 客户端读到首个 message.delta 后立即断开（退出 aclosing）
                async with aclosing(chat.events(actor, "run-disc", 0)) as stream:
                    async for raw in stream:
                        if '"message.delta"' in raw:
                            break
                await chat.shutdown_drain(grace_seconds=0.1)
            return dict(chat.tasks)

        remaining_tasks, unhandled, pending_count = _run_clean_loop(_scenario)
        self.assertEqual(unhandled, [])
        self.assertEqual(pending_count, 0)
        self.assertEqual(remaining_tasks, {})
        self.assertTrue(upstream_closed["flag"])
        self.assertEqual(store.status, "INTERRUPTED")
        self.assertEqual(store.code, "SERVICE_SHUTDOWN")
        self.assertEqual(meter.settles, [("call-1", "CANCELLED")])

    def test_uvicorn_server_hook_installs_and_runs_before_wait_tasks(self):
        """验证 _install_uvicorn_pre_shutdown_hook 自动识别运行中的 uvicorn.Server 并按宽限期排空。"""
        order: list[tuple[str, float | None]] = []

        class _DummyTarget:
            async def shutdown_drain(self, *, grace_seconds=0.0, force_exit_check=None):
                order.append(("drain", grace_seconds))

        registry = ChatShutdownRegistry()
        registry.register(_DummyTarget())

        cfg = uvicorn.Config(app=lambda s, r, snd: None, timeout_graceful_shutdown=2)
        srv = uvicorn.Server(cfg)

        async def orig_wait():
            order.append(("uvicorn_wait", None))

        srv._wait_tasks_to_complete = orig_wait

        async def _fake_server_frame():
            # 构造与真实 Server.serve 一致的栈帧局部变量 self=srv
            async def _serve_like(self):
                uninstall = _install_uvicorn_pre_shutdown_hook(registry)
                await self._wait_tasks_to_complete()
                uninstall()

            await _serve_like(srv)

        _, unhandled, _ = _run_clean_loop(_fake_server_frame)
        self.assertEqual(unhandled, [])
        self.assertEqual(len(order), 2)
        self.assertEqual(order[0][0], "drain")
        # grace=2s 时，预留 0.5s 冲刷窗口，自然宽限期应为 1.5s，且严格早于 uvicorn_wait 执行
        self.assertAlmostEqual(order[0][1], 1.5, places=2)
        self.assertEqual(order[1][0], "uvicorn_wait")
        self.assertIs(srv._wait_tasks_to_complete, orig_wait)

    def test_explicit_cancel_before_shutdown_preserves_cancelled(self):
        """显式取消（CANCELLED）先于停机排空发生时，终态保持 CANCELLED 不被覆盖为 INTERRUPTED。"""
        store = _InMemoryRunStore("run-exp-c")
        meter = _MeterStub()

        async def hanging_model(_cfg, _msg, _hist, _opt=None):
            yield "首片"
            await asyncio.sleep(10)

        async def _scenario():
            chat = TextChat(_FakeEngine(), hanging_model, usage_meter=meter)
            actor = {"userId": "u-1", "apiKeyId": ""}
            scope = _make_scope("run-exp-c")
            first_delta = asyncio.Event()

            def hooked_rc(*args, **kwargs):
                res = store.run_change(*args, **kwargs)
                if args[3] == "message.delta":
                    first_delta.set()
                return res

            with patch("service.text_chat.run_change", side_effect=hooked_rc), \
                 patch("service.text_chat.read_events", side_effect=store.read_events), \
                 patch.object(chat, "require_current_model", return_value=None), \
                 patch.object(chat, "read", return_value={"id": "run-exp-c", "status": "CANCELLED"}):
                chat.schedule(actor, "run-exp-c", ({}, "你好", [], "AGENT", "agent-a:1", "agent-a", True, False, scope))
                await asyncio.wait_for(first_delta.wait(), timeout=5)
                chat.cancel(actor, "run-exp-c")
                await chat.shutdown_drain(grace_seconds=0.05)
            return dict(chat.tasks)

        remaining_tasks, unhandled, pending_count = _run_clean_loop(_scenario)
        self.assertEqual(unhandled, [])
        self.assertEqual(pending_count, 0)
        self.assertEqual(remaining_tasks, {})
        self.assertEqual(store.status, "CANCELLED")
        self.assertNotIn("run.interrupted", [e["type"] for e in store.events])


if __name__ == "__main__":
    unittest.main()
