"""AgentScope 2.0 智能体执行桥接层。

让 AgentScope 原生 `Agent` + `Toolkit` + `ReActConfig` 承担实际的多步推理与工具调用循环，
同时复用平台既有的权限复核、版本冻结、SSE 持久事件、取消语义、轨迹追踪与 Token 计量。

资源清理责任划分：
1. `PlatformAgentScopeModel` 负责追踪其创建的每个 `_stream_responses` 异步生成器，
   并在关闭时按由内到外顺序调用 `aclose()`，确保 `MeteredModel.stream` 与底层 `httpx`
   HTTP 响应流即时释放、计量幂等结算；
2. `_ManagedAgent(Agent)` 在原生 `Agent` 基础上补齐子异步生成器（`_reasoning`、
   `_execute_sequential_tool_calls`、`_execute_concurrent_tool_calls`）的 `aclosing`
   与 `gather_task` 取消收尾，且严禁在 `GeneratorExit` / `CancelledError` / `finally`
   关闭路径中再次 `yield`，从源头消除 `RuntimeError: async generator ignored GeneratorExit`；
3. `run_with_agentscope` 监听业务事件发射返回的运行状态，一旦进入终态（如 `CANCELLED`）
   立即中止消费并执行确定性清理，返回 `None` 供上层保持取消终态而不覆盖为成功或失败。
"""

from __future__ import annotations

import asyncio
from asyncio import Queue
from contextlib import aclosing
import inspect
import json
from typing import Any, Callable, Iterator

from pydantic import BaseModel

from agentscope.agent import Agent, ReActConfig
from agentscope.credential import CredentialBase
from agentscope.event import (
    ExceedMaxItersEvent,
    RequireExternalExecutionEvent,
    RequireUserConfirmEvent,
    TextBlockDeltaEvent,
    ThinkingBlockDeltaEvent,
    ThinkingBlockEndEvent,
    ToolResultEndEvent,
)
from agentscope.formatter import OpenAIChatFormatter
from agentscope.message import (
    Msg,
    TextBlock,
    ThinkingBlock,
    ToolCallBlock,
    ToolResultBlock,
    ToolResultState,
    UserMsg,
)
from agentscope.model import ChatModelBase, ChatResponse, FinishedReason
from agentscope.tool import FunctionTool, ToolChunk, Toolkit

from repository.text_chat import TERMINAL
from service.local_session import SessionError


class _PlatformCredential(CredentialBase):
    """占位凭证对象；真实密钥由平台 CredentialCipher 按次解析，不存入 AgentScope 内存。"""


class _PlatformParameters(BaseModel):
    """占位参数模型；生成参数通过平台 generate_options 统一透传。"""


def _extract_tool_steps(messages: list[Msg], call_args_by_id: dict[str, Any]) -> list[dict[str, Any]]:
    """从 AgentScope 维护的对话消息中提取已完成的工具调用步骤，保持与平台 history 契约一致。"""
    steps: list[dict[str, Any]] = []
    seen_ids: set[str] = set()
    for msg in messages:
        for block in getattr(msg, "content", None) or []:
            if isinstance(block, ToolResultBlock):
                call_id = str(getattr(block, "id", "") or "")
                if call_id in seen_ids:
                    continue
                seen_ids.add(call_id)
                name = str(getattr(block, "name", "") or "")
                texts = [
                    str(getattr(item, "text", ""))
                    for item in (getattr(block, "output", None) or [])
                    if isinstance(item, TextBlock)
                ]
                raw_text = "".join(texts)
                try:
                    parsed_result: Any = json.loads(raw_text)
                except ValueError:
                    parsed_result = raw_text
                steps.append(
                    {
                        "role": "tool",
                        "callId": call_id,
                        "name": name,
                        "arguments": call_args_by_id.get(call_id, {}),
                        "result": parsed_result,
                    }
                )
    return steps


class PlatformAgentScopeModel(ChatModelBase):
    """将平台 MeteredModel 适配为 AgentScope 2.0 原生 ChatModelBase。"""

    def __init__(
        self,
        *,
        model_name: str,
        metered_model: Any,
        model_cfg: dict[str, Any],
        input_text: str,
        base_history: list[dict[str, Any]],
        generate_options: dict[str, Any],
        run_id: str,
    ) -> None:
        super().__init__(
            credential=_PlatformCredential(),
            model=model_name or "platform-model",
            parameters=_PlatformParameters(),
            stream=True,
            max_retries=0,
        )
        self.formatter = OpenAIChatFormatter()
        self._metered = metered_model
        self._model_cfg = model_cfg
        self._input_text = input_text
        self._base_history = list(base_history)
        self._generate_options = generate_options
        self._run_id = run_id
        self._runtime = None
        self._scope = None
        self._path: set[str] = set()
        self._runtime_tools: dict[str, dict[str, Any]] = {}
        self._round = 0
        self.call_args_by_id: dict[str, Any] = {}
        self.call_order: list[tuple[str, str, Any]] = []
        self._active_streams: list[Any] = []

    async def aclose_active_streams(self) -> None:
        """按后进先出顺序显式关闭所有尚未结束的模型流，确保底层 HTTP 连接与计量即时释放。"""
        while self._active_streams:
            gen = self._active_streams.pop()
            if getattr(gen, "ag_frame", None) is not None:
                await gen.aclose()

    async def __call__(
        self,
        messages: list[Msg],
        tools: list[dict] | None = None,
        tool_choice: Any = None,
        *,
        _skip_text_continuation: bool = False,
        **kwargs: Any,
    ):
        self._round += 1
        current_round = self._round
        tool_steps = _extract_tool_steps(messages, self.call_args_by_id)
        working_history = [*self._base_history, *tool_steps]

        async def _stream_responses():
            call_seq = 0
            thinking_parts: list[str] = []
            text_parts: list[str] = []
            tool_blocks: list[ToolCallBlock] = []
            async with aclosing(
                self._metered.stream(
                    self._model_cfg,
                    self._input_text,
                    working_history,
                    self._generate_options,
                )
            ) as stream:
                async for chunk in stream:
                    if isinstance(chunk, str):
                        if chunk:
                            text_parts.append(chunk)
                            yield ChatResponse(content=[TextBlock(text=chunk)], is_last=False)
                        continue
                    if not isinstance(chunk, dict):
                        raise SessionError(502, "MODEL_OUTPUT_INVALID", "模型返回格式错误")
                    chunk_type = chunk.get("type")
                    if chunk_type in ("thinking", "reasoning"):
                        delta = str(chunk.get("delta") or "")
                        if delta:
                            thinking_parts.append(delta)
                            yield ChatResponse(content=[ThinkingBlock(thinking=delta)], is_last=False)
                        continue
                    if chunk_type in ("thinking_end", "reasoning_end"):
                        continue
                    if chunk_type == "text":
                        delta = str(chunk.get("delta") or "")
                        if delta:
                            text_parts.append(delta)
                            yield ChatResponse(content=[TextBlock(text=delta)], is_last=False)
                        continue
                    if chunk_type == "tool_call":
                        call_seq += 1
                        tool_name = str(chunk.get("name") or "")
                        call_id = str(chunk.get("callId") or "") or f"{self._run_id}:call:{current_round}:{call_seq}"
                        arguments = chunk.get("arguments")
                        # 未注册工具（含多智能体祖先循环委派）立即委托平台权限/防环校验抛出精准错误码
                        if tool_name not in self._runtime_tools and self._runtime is not None:
                            await self._runtime._invoke_tool(
                                self._scope, self._path, self._runtime_tools, tool_name, arguments, call_id, None
                            )
                        self.call_args_by_id[call_id] = arguments
                        self.call_order.append((call_id, tool_name, arguments))
                        args_json = json.dumps(
                            arguments if isinstance(arguments, dict) else {"raw": arguments},
                            ensure_ascii=False,
                            separators=(",", ":"),
                        )
                        tb = ToolCallBlock(id=call_id, name=tool_name, input=args_json)
                        tool_blocks.append(tb)
                        yield ChatResponse(content=[tb], is_last=False)
                        continue
                    raise SessionError(502, "MODEL_OUTPUT_INVALID", f"不支持的模型输出块类型：{chunk_type}")
            # AgentScope 2.0 依赖 is_last=True 帧中的完整块列表触发后续工具调用与消息归档
            final_blocks: list[Any] = []
            if thinking_parts:
                final_blocks.append(ThinkingBlock(thinking="".join(thinking_parts)))
            if text_parts:
                final_blocks.append(TextBlock(text="".join(text_parts)))
            final_blocks.extend(tool_blocks)
            yield ChatResponse(content=final_blocks, is_last=True, finished_reason=FinishedReason.COMPLETED)

        gen = _stream_responses()
        self._active_streams.append(gen)
        return gen


class _ManagedAgent(Agent):
    """在 AgentScope 原生 Agent 之上补齐子异步生成器与后台工具任务的确定性清理。

    解决 AgentScope 2.0.13 三处资源清理缺口：
    1. `_reply_impl` 迭代 `_reasoning` 与工具批量生成器时未加 `aclosing`，外层提前退出会导致内层悬挂；
    2. `_execute_concurrent_tool_calls` 在关闭/取消分支执行 `yield`，在 `GeneratorExit` 上下文会引发
       `RuntimeError: async generator ignored GeneratorExit`，且提前退出时不取消后台 `gather_task`；
    3. `interrupt_reply` 在取消的 `finally` 中产出事件，而平台取消态由 `AgentRunTrace` 独立维护。
    """

    def __init__(self, *args: Any, **kwargs: Any) -> None:
        super().__init__(*args, **kwargs)
        self._tracked_subgens: list[Any] = []

    def _track_subgen(self, gen: Any) -> Any:
        self._tracked_subgens.append(gen)
        return gen

    async def aclose_subgens(self) -> None:
        """按后进先出顺序显式关闭所有已追踪的内层异步生成器，避免遗留到事件循环关闭期。"""
        while self._tracked_subgens:
            gen = self._tracked_subgens.pop()
            if getattr(gen, "ag_frame", None) is not None:
                await gen.aclose()

    @staticmethod
    def interrupt_reply(state: Any, name: str) -> Iterator[Any]:
        """取消路径的工具轨迹由平台 AgentRunTrace 统一收尾，避免 AgentScope 在 finally 中产出冗余事件。"""
        return iter(())

    def _convert_chat_response_to_event(self, block_ids: dict, chat_response: ChatResponse):
        gen = super(_ManagedAgent, self)._convert_chat_response_to_event(block_ids, chat_response)
        return self._track_subgen(gen)

    def _observe_model_stream(self, stream: Any, model: ChatModelBase):
        async def _gen():
            observed = super(_ManagedAgent, self)._observe_model_stream(stream, model)
            self._track_subgen(observed)
            async with aclosing(observed) as inner:
                async for chunk in inner:
                    yield chunk

        return self._track_subgen(_gen())

    def _reasoning(self, tool_choice: Any = None):
        async def _gen():
            inner = self._reasoning_impl(tool_choice=tool_choice)
            self._track_subgen(inner)
            async with aclosing(inner) as stream:
                async for item in stream:
                    yield item

        return self._track_subgen(_gen())

    def _execute_sequential_tool_calls(self, tool_calls: list[ToolCallBlock]):
        async def _gen():
            break_execution = False
            for tool_call in tool_calls:
                inner = self._execute_tool_call(tool_call)
                self._track_subgen(inner)
                async with aclosing(inner) as stream:
                    async for evt in stream:
                        yield evt
                        if isinstance(
                            evt,
                            (RequireUserConfirmEvent, RequireExternalExecutionEvent),
                        ) or (
                            isinstance(evt, ToolResultEndEvent)
                            and evt.state == ToolResultState.INTERRUPTED
                        ):
                            break_execution = True
                            break
                if break_execution:
                    break

        return self._track_subgen(_gen())

    def _execute_concurrent_tool_calls(self, tool_calls: list[ToolCallBlock]):
        """并发执行工具并在任意退出路径（正常、取消、异常、GeneratorExit）中彻底停止后台任务。

        绝不在 `CancelledError`、`GeneratorExit` 或 `finally` 中 `yield`，防止触发
        `RuntimeError: async generator ignored GeneratorExit` 与后台孤儿任务泄漏。
        """
        async def _gen():
            sentinel = object()
            queue: Queue = Queue()
            kept_rules: list[Any] = []

            async def _into_queue_managed(tc: ToolCallBlock) -> None:
                inner = self._execute_tool_call(tc, kept_rules)
                self._track_subgen(inner)
                async with aclosing(inner) as stream:
                    async for evt in stream:
                        await queue.put(evt)

            async def _run_all() -> list[BaseException | None]:
                try:
                    return await asyncio.gather(
                        *[_into_queue_managed(tc) for tc in tool_calls],
                        return_exceptions=True,
                    )
                finally:
                    await queue.put(sentinel)

            gather_task = asyncio.create_task(_run_all())
            try:
                while True:
                    event = await queue.get()
                    if event is sentinel:
                        break
                    yield event
            finally:
                if not gather_task.done():
                    gather_task.cancel()
                    await asyncio.gather(gather_task, return_exceptions=True)

            results = gather_task.result()
            exceptions = [r for r in results if isinstance(r, Exception)]
            if exceptions:
                raise ExceptionGroup("One or more tool calls raised an exception", exceptions)

        return self._track_subgen(_gen())


async def run_with_agentscope(
    *,
    runtime: Any,
    scope: Any,
    resource_id: str,
    model_cfg: dict[str, Any],
    metered_model: Any,
    trace: Any,
    system_prompt: str,
    input_text: str,
    history: list[dict[str, Any]],
    generate_options: dict[str, Any],
    runtime_tools: dict[str, dict[str, Any]],
    path: set[str],
    max_steps: int,
    events: Callable[[str, dict[str, Any]], Any] | None,
) -> list[str] | None:
    """通过 AgentScope 2.0 原生 Agent.reply_stream 驱动多步 ReAct 与受控只读工具执行。

    若业务层通知运行已进入终态（例如 CANCELLED），立即关闭所有流并返回 `None`。
    """
    reply_id = f"{scope.run_id}:{resource_id}:reply"
    text_block_id = f"{scope.run_id}:{resource_id}:text"
    think_block_id = f"{scope.run_id}:{resource_id}:thinking"
    collected_text: list[str] = []
    message_started = False
    thinking_active = False
    terminated_early = False
    fatal_tool_error: list[BaseException] = []

    async def _emit_public(kind: str, payload: dict[str, Any]) -> bool:
        """发射平台事件；若底层运行已进入终态则返回 False 指示立即停止流消费。"""
        nonlocal terminated_early
        if events is None:
            return True
        res = events(kind, payload)
        if inspect.isawaitable(res):
            res = await res
        if isinstance(res, dict) and res.get("status") in TERMINAL:
            terminated_early = True
            return False
        return True

    as_model = PlatformAgentScopeModel(
        model_name=str(model_cfg.get("model") or "platform-model"),
        metered_model=metered_model,
        model_cfg=model_cfg,
        input_text=input_text,
        base_history=history,
        generate_options=generate_options,
        run_id=scope.run_id,
    )
    as_model._runtime = runtime
    as_model._scope = scope
    as_model._path = path
    as_model._runtime_tools = runtime_tools

    # 注册平台已授权工具到 AgentScope 原生 Toolkit（每个回调复用平台实时权限校验与轨迹追踪）
    toolkit = Toolkit()
    call_cursor = {"idx": 0}

    def _make_tool_handler(tool_name: str):
        async def _handler(**kwargs: Any) -> ToolChunk:
            call_id = f"{scope.run_id}:call:{call_cursor['idx'] + 1}"
            raw_args: Any = kwargs
            # 优先匹配模型发出的原始 callId 与参数，保持与 trace 事件严格对应
            for idx in range(call_cursor["idx"], len(as_model.call_order)):
                cid, cname, cargs = as_model.call_order[idx]
                if cname == tool_name:
                    call_id = cid
                    raw_args = cargs
                    call_cursor["idx"] = idx + 1
                    break
            await trace.tool_started(reply_id, call_id, tool_name, raw_args)
            try:
                result = await runtime._invoke_tool(
                    scope, path, runtime_tools, tool_name, raw_args, call_id, events
                )
            except asyncio.CancelledError:
                await trace.tool_finished(call_id, None, success=False, state="CANCELLED")
                raise
            except BaseException as exc:
                await trace.tool_finished(call_id, None, success=False, state="FAILED")
                fatal_tool_error.append(exc)
                raise
            await trace.tool_finished(call_id, result, success=True, state="SUCCESS")
            encoded = json.dumps(result, ensure_ascii=False, separators=(",", ":"))
            return ToolChunk(content=[TextBlock(text=encoded)], is_last=True)

        return _handler

    for tool_name, spec in runtime_tools.items():
        raw_schema = spec.get("inputSchema")
        if not isinstance(raw_schema, dict) or not raw_schema:
            schema = {"type": "object", "properties": {}}
        elif raw_schema.get("type") in (None, "object") and "properties" not in raw_schema:
            schema = {**raw_schema, "type": "object", "properties": {}}
        else:
            schema = raw_schema
        fn_tool = FunctionTool(
            func=_make_tool_handler(tool_name),
            name=tool_name,
            description=str(spec.get("description") or spec.get("displayName") or tool_name),
            input_schema=schema,
            is_read_only=bool(spec.get("readOnly", True)),
        )
        await toolkit.add_tool(fn_tool)

    agent = _ManagedAgent(
        name=str((scope.resources.get(resource_id) or {}).get("name") or resource_id),
        system_prompt=system_prompt,
        model=as_model,
        toolkit=toolkit,
        react_config=ReActConfig(
            max_iters=max(1, max_steps),
            interruption_raise_cancelled_error=True,
        ),
    )

    user_msg = UserMsg(name="user", content=[TextBlock(text=str(input_text or ""))])
    exceeded_iters = False

    try:
        async with aclosing(agent.reply_stream(user_msg)) as stream:
            async for ev in stream:
                if fatal_tool_error:
                    break
                if terminated_early:
                    break
                if isinstance(ev, ThinkingBlockDeltaEvent):
                    delta = str(ev.delta or "")
                    if delta:
                        thinking_active = True
                        await trace.on_reasoning_delta(reply_id, think_block_id, delta)
                    continue
                if isinstance(ev, ThinkingBlockEndEvent):
                    if thinking_active:
                        await trace.on_reasoning_completed(reply_id, think_block_id)
                        thinking_active = False
                    continue
                if isinstance(ev, TextBlockDeltaEvent):
                    delta = str(ev.delta or "")
                    if delta:
                        if thinking_active:
                            await trace.on_reasoning_completed(reply_id, think_block_id)
                            thinking_active = False
                        if not message_started:
                            if not await _emit_public(
                                "message.started",
                                {"agentId": resource_id, "messageId": reply_id, "blockId": text_block_id},
                            ):
                                break
                            message_started = True
                        if not await _emit_public(
                            "message.delta",
                            {
                                "agentId": resource_id,
                                "messageId": reply_id,
                                "blockId": text_block_id,
                                "delta": delta,
                            },
                        ):
                            break
                        collected_text.append(delta)
                    continue
                if isinstance(ev, ExceedMaxItersEvent):
                    exceeded_iters = True
    finally:
        # 按由内到外顺序关闭所有活跃模型流与 AgentScope 子生成器，杜绝残留到事件循环关闭期
        try:
            await as_model.aclose_active_streams()
        finally:
            await agent.aclose_subgens()

    if terminated_early:
        return None

    if fatal_tool_error:
        raise fatal_tool_error[0]

    # 若 AgentScope 执行了未注册工具导致未进入 _handler，校验 call_order 补齐严格权限拦截
    for cid, cname, _ in as_model.call_order:
        if cname not in runtime_tools:
            raise SessionError(403, "TOOL_NOT_ALLOWED", f"工具未在本次运行快照中授权：{cname}")

    if thinking_active:
        await trace.on_reasoning_completed(reply_id, think_block_id)

    if exceeded_iters:
        await trace.emit_agent_limit()
        raise SessionError(422, "AGENT_MAX_STEPS_EXCEEDED", "智能体执行步数超过上限")

    if message_started:
        await _emit_public(
            "message.completed",
            {"agentId": resource_id, "messageId": reply_id, "blockId": text_block_id},
        )
    elif collected_text:
        await _emit_public(
            "message.started",
            {"agentId": resource_id, "messageId": reply_id, "blockId": text_block_id},
        )
        await _emit_public(
            "message.completed",
            {"agentId": resource_id, "messageId": reply_id, "blockId": text_block_id},
        )
    else:
        await trace.finish_tools("INTERRUPTED")
        raise SessionError(502, "MODEL_OUTPUT_INVALID", "Agent 未产生最终结果")

    return collected_text
