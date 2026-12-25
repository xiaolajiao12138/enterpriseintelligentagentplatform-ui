"""工作流 6 类 AI 节点执行适配器与静态 DAG 校验扩展。

严格对齐 Java 后端 WorkflowEngine.java：
1. 静态校验覆盖全部 12 类节点（6 类纯数据节点 + LLM / AGENT / SKILL / TOOL / KNOWLEDGE / GRAPH 6 类 AI 节点）；
2. 提供 6 类 AI 节点的统一参数装配、权限校验与执行适配器；
3. 提供兼容 service/workflows.py execute_graph 的完整执行入口，便于 integrator 挂载集成。
"""

from __future__ import annotations

import asyncio
import inspect
import json
from typing import Any, Callable

from repository.workflows import NODE_CONFIG
from service.agent_runtime import AgentRuntime, ExecutionScope, validate_runtime_schema
from service.local_session import SessionError
from service.tool_schema import validate_schema
from service.workflows import (
    PURE_TYPES,
    REFERENCE,
    activate,
    as_text,
    condition,
    resolve,
    strings,
    validate_value,
)

AI_NODE_TYPES = frozenset({"LLM", "AGENT", "SKILL", "TOOL", "KNOWLEDGE", "GRAPH"})
ALL_WORKFLOW_TYPES = PURE_TYPES | AI_NODE_TYPES

# 严格对齐 WorkflowEngine.target(cfg) 的目标资源字段查找顺序
RESOURCE_TARGET_KEYS = (
    "resourceId",
    "agentId",
    "modelId",
    "skillId",
    "toolId",
    "knowledgeId",
    "graphId",
)

# 节点配置允许字段白名单（纯数据字段 + AI 节点合法配置字段）
AI_NODE_CONFIG_KEYS = frozenset(
    {
        *NODE_CONFIG.keys(),
        "operator",
        "timeoutSeconds",
        *RESOURCE_TARGET_KEYS,
        "prompt",
        "input",
        "arguments",
        "query",
        "topK",
        "startId",
        "endId",
        "maxDepth",
        "systemPrompt",
        "replyStyle",
        "reasoningEffort",
        "promptVariables",
        "maxSteps",
    }
)


def _invalid(message: str) -> None:
    raise SessionError(400, "VALIDATION_FAILED", message)


def _as_dict(value: Any) -> dict[str, Any]:
    return dict(value) if isinstance(value, dict) else {}


def _as_int(value: Any, fallback: int) -> int:
    if isinstance(value, bool) or value is None:
        return fallback
    if isinstance(value, (int, float)):
        return int(value)
    try:
        return int(str(value).strip())
    except ValueError:
        return fallback


# 按节点类型优先查找的主目标键，避免 SKILL/AGENT 同时配置覆写 modelId 时错取 modelId
TYPE_PRIMARY_TARGET_KEY: dict[str, str] = {
    "AGENT": "agentId",
    "LLM": "modelId",
    "SKILL": "skillId",
    "TOOL": "toolId",
    "KNOWLEDGE": "knowledgeId",
    "GRAPH": "graphId",
}


def extract_node_target(cfg: dict[str, Any] | None, node_type: str | None = None) -> str:
    """按节点类型优先、再按固定优先级提取 AI 节点目标资源 ID。"""
    settings = _as_dict(cfg)
    raw_res = settings.get("resourceId")
    if isinstance(raw_res, str) and raw_res.strip():
        return raw_res.strip()
    if node_type and node_type in TYPE_PRIMARY_TARGET_KEY:
        typed_val = settings.get(TYPE_PRIMARY_TARGET_KEY[node_type])
        if isinstance(typed_val, str) and typed_val.strip():
            return typed_val.strip()
    for key in RESOURCE_TARGET_KEYS:
        val = settings.get(key)
        if isinstance(val, str) and val.strip():
            return val.strip()
    return ""


def collect_workflow_dependencies(config: dict[str, Any]) -> list[str]:
    """提取流程所有 AI 节点引用的目标资源 ID（去重保序，供发布冻结依赖使用）。"""
    deps: list[str] = []
    for node in config.get("nodes") or []:
        if not isinstance(node, dict):
            continue
        node_type = node.get("type")
        if node_type not in AI_NODE_TYPES:
            continue
        cfg = _as_dict(node.get("config"))
        target = extract_node_target(cfg, str(node_type))
        if target and target not in deps:
            deps.append(target)
        # AGENT/SKILL 节点允许通过 config.modelId 额外覆写模型，也纳入依赖
        override_model = cfg.get("modelId")
        if isinstance(override_model, str) and override_model.strip() and override_model.strip() not in deps:
            deps.append(override_model.strip())
    return deps


def validate_workflow_graph(config: dict[str, Any], *, publish: bool = False) -> tuple[dict[str, dict[str, Any]], dict[str, list[dict[str, Any]]], list[str]]:
    """支持全部 12 类节点的 DAG 静态校验，返回 (by_id, incoming, topo_order)。"""
    nodes = config.get("nodes", [])
    edges = config.get("edges", [])
    if not isinstance(nodes, list) or not isinstance(edges, list):
        _invalid("nodes和edges必须为数组")
    if publish and not nodes:
        _invalid("流程节点不能为空")

    by_id: dict[str, dict[str, Any]] = {}
    for node in nodes:
        if (
            not isinstance(node, dict)
            or not isinstance(node.get("id"), str)
            or not node["id"].strip()
            or node["id"] in by_id
        ):
            _invalid("节点ID为空或重复")
        node_id = node["id"]
        node_type = node.get("type")
        if node_type not in ALL_WORKFLOW_TYPES:
            _invalid("不支持的节点类型：" + str(node_type or ""))

        settings = node.get("config") or {}
        if not isinstance(settings, dict):
            _invalid("节点config必须为对象")
        if node_type in PURE_TYPES:
            unknown = settings.keys() - NODE_CONFIG.keys() - {"operator", "timeoutSeconds"}
            if unknown:
                _invalid("节点包含不支持的配置项：" + ",".join(sorted(map(str, unknown))))
        else:
            unknown = settings.keys() - AI_NODE_CONFIG_KEYS
            if unknown:
                _invalid("AI节点包含不支持的配置项：" + ",".join(sorted(map(str, unknown))))
            if publish and not extract_node_target(settings, str(node_type)):
                _invalid("节点缺少resourceId：" + node_id)

        if "timeoutSeconds" in settings and (
            type(settings["timeoutSeconds"]) is not int
            or not 0 <= settings["timeoutSeconds"] <= 2147483647
        ):
            _invalid("timeoutSeconds 必须为非负整数")
        if node.get("inputMap") is not None and not isinstance(node["inputMap"], dict):
            _invalid("节点输入映射必须为对象")
        by_id[node_id] = node

    incoming: dict[str, list[dict[str, Any]]] = {key: [] for key in by_id}
    outgoing: dict[str, list[dict[str, Any]]] = {key: [] for key in by_id}
    edge_ids: set[str] = set()
    for edge in edges:
        if not isinstance(edge, dict) or any(
            not isinstance(edge.get(k), str) or edge[k] not in by_id for k in ("source", "target")
        ):
            _invalid("连线引用不存在的节点")
        if "id" in edge:
            edge_id = edge["id"]
            if not isinstance(edge_id, str) or not edge_id or edge_id in edge_ids:
                _invalid("连线ID为空或重复")
            edge_ids.add(edge_id)
        incoming[edge["target"]].append(edge)
        outgoing[edge["source"]].append(edge)

    if not publish:
        return by_id, incoming, []

    starts = [key for key, node in by_id.items() if node["type"] == "START"]
    if len(starts) != 1 or not any(node["type"] == "END" for node in nodes):
        _invalid("流程需要一个START和至少一个END")
    start = starts[0]
    if incoming[start]:
        _invalid("START节点不能有入边")

    ready = [key for key in by_id if not incoming[key]]
    degree = {key: len(value) for key, value in incoming.items()}
    order: list[str] = []
    for key in ready:
        order.append(key)
        for edge in outgoing[key]:
            target = edge["target"]
            degree[target] -= 1
            if degree[target] == 0:
                ready.append(target)
    if len(order) != len(nodes):
        _invalid("流程包含循环连线")

    reached: set[str] = set()
    bfs = [start]
    while bfs:
        curr = bfs.pop(0)
        if curr in reached:
            continue
        reached.add(curr)
        for edge in outgoing[curr]:
            bfs.append(edge["target"])
    if len(reached) != len(nodes):
        _invalid("流程存在START不可达节点")

    for key, node in by_id.items():
        if node["type"] != "END" and not outgoing[key]:
            _invalid("非END节点缺少后继")
        for value in strings(node.get("inputMap") or {}):
            for ref in REFERENCE.findall(value):
                if ref.startswith("nodes.") and ref.split(".")[1] not in by_id:
                    _invalid("变量引用不存在的节点：" + ref.split(".")[1])
        settings = node.get("config") or {}
        for name in ("inputSchema", "outputSchema", "resultSchema"):
            validate_schema(settings.get(name), output=True)
    validate_schema(config.get("inputSchema"), output=True)
    return by_id, incoming, order


def build_node_arguments(
    cfg: dict[str, Any],
    mapped: dict[str, Any],
    variables: dict[str, Any],
) -> dict[str, Any]:
    """严格对齐 WorkflowEngine.arguments(cfg, mapped, vars) 的参数合并顺序。"""
    out: dict[str, Any] = {}
    raw_args = cfg.get("arguments")
    if raw_args is not None:
        resolved_args = resolve(raw_args, variables)
        if isinstance(resolved_args, dict):
            out.update(resolved_args)
    for field_name in ("query", "input", "topK", "startId", "endId", "maxDepth"):
        if field_name in cfg:
            out[field_name] = resolve(cfg[field_name], variables)
    out.update(mapped)
    return out


class WorkflowAINodeAdapter:
    """工作流 6 类 AI 节点执行适配器。"""

    def __init__(
        self,
        *,
        agent_runtime: AgentRuntime | None = None,
        capability_invoker: Callable[[ExecutionScope, str, dict[str, Any], Callable | None], Any] | None = None,
        knowledge_search: Callable[[ExecutionScope, str, str, int], Any] | None = None,
        graph_query: Callable[[ExecutionScope, str, dict[str, Any]], Any] | None = None,
        access_checker: Callable[[ExecutionScope, str], None] | None = None,
    ) -> None:
        self.agent_runtime = agent_runtime
        self.capability_invoker = capability_invoker
        self.knowledge_search = knowledge_search
        self.graph_query = graph_query
        self.access_checker = access_checker

    def _require_use(self, scope: ExecutionScope, target_id: str) -> dict[str, Any]:
        if not target_id:
            raise SessionError(400, "VALIDATION_FAILED", "节点缺少目标resourceId")
        if target_id not in scope.resources:
            raise SessionError(403, "PERMISSION_DENIED", f"资源未授权或不在运行快照中：{target_id}")
        if self.access_checker is not None:
            self.access_checker(scope, target_id)
        return scope.resources[target_id]

    async def execute_node(
        self,
        node: dict[str, Any],
        mapped: dict[str, Any],
        variables: dict[str, Any],
        initial_input: Any,
        scope: ExecutionScope,
        emit_event: Callable[[str, dict[str, Any]], Any] | None = None,
    ) -> Any:
        """分发执行 LLM / AGENT / SKILL / TOOL / KNOWLEDGE / GRAPH 节点。"""
        node_id = str(node["id"])
        node_type = str(node["type"])
        cfg = _as_dict(node.get("config"))
        target = extract_node_target(cfg, node_type)

        async def _node_events(kind: str, payload: dict[str, Any]) -> None:
            if emit_event is None:
                return
            enriched = {**payload, "nodeId": node_id}
            res = emit_event(kind, enriched)
            if inspect.isawaitable(res):
                await res

        if node_type == "TOOL":
            await asyncio.to_thread(self._require_use, scope, target)
            if self.capability_invoker is None:
                raise SessionError(503, "CAPABILITY_UNAVAILABLE", "工具能力执行服务未配置")
            args = build_node_arguments(cfg, mapped, variables)
            result = self.capability_invoker(scope, target, args, _node_events)
            return await result if inspect.isawaitable(result) else result

        if node_type == "KNOWLEDGE":
            await asyncio.to_thread(self._require_use, scope, target)
            if self.knowledge_search is None:
                raise SessionError(503, "SEARCH_UNAVAILABLE", "知识库检索服务未配置")
            args = build_node_arguments(cfg, mapped, variables)
            fallback_query = as_text(args.get("input", initial_input))
            query = str(args.get("query") or fallback_query).strip()
            if not query:
                raise SessionError(400, "VALIDATION_FAILED", "知识库检索query不能为空")
            top_k = max(1, min(50, _as_int(args.get("topK"), 5)))
            result = self.knowledge_search(scope, target, query, top_k)
            return await result if inspect.isawaitable(result) else result

        if node_type == "GRAPH":
            await asyncio.to_thread(self._require_use, scope, target)
            if self.graph_query is None:
                raise SessionError(503, "GRAPH_UNAVAILABLE", "知识图谱查询服务未配置")
            args = build_node_arguments(cfg, mapped, variables)
            result = self.graph_query(scope, target, args)
            return await result if inspect.isawaitable(result) else result

        if node_type in ("LLM", "AGENT", "SKILL"):
            target_resource = await asyncio.to_thread(self._require_use, scope, target)
            if self.agent_runtime is None:
                raise SessionError(503, "MODEL_UNAVAILABLE", "Agent 执行引擎未配置")
            raw_prompt = cfg.get("prompt", cfg.get("input", mapped))
            prompt_text = as_text(resolve(raw_prompt, variables))
            overrides: dict[str, Any] = {}
            if "modelId" in cfg and cfg["modelId"] is not None:
                overrides["modelId"] = cfg["modelId"]
            if "outputSchema" in cfg and cfg["outputSchema"] is not None:
                overrides["outputSchema"] = cfg["outputSchema"]
            if node_type == "SKILL":
                skill_name = str(target_resource.get("name") or target)
                prompt_text = f"请先通过原生 Skill 工具加载并遵循绑定 Skill：{skill_name}。\n{prompt_text}"
            return await self.agent_runtime.execute_configured(
                scope,
                target,
                f"{scope.run_id}:{node_id}",
                prompt_text,
                single_step=(node_type == "LLM"),
                overrides=overrides,
                events=_node_events,
            )

        raise SessionError(400, "VALIDATION_FAILED", f"未知流程节点类型：{node_type}")


def build_ai_node_executor(
    *,
    agent_runtime: AgentRuntime | None = None,
    capability_invoker: Callable[[ExecutionScope, str, dict[str, Any], Callable | None], Any] | None = None,
    knowledge_search: Callable[[ExecutionScope, str, str, int], Any] | None = None,
    graph_query: Callable[[ExecutionScope, str, dict[str, Any]], Any] | None = None,
    access_checker: Callable[[ExecutionScope, str], None] | None = None,
) -> WorkflowAINodeAdapter:
    """工厂函数：构造供 workflows.py 挂载使用的 6 类 AI 节点执行适配器。"""
    return WorkflowAINodeAdapter(
        agent_runtime=agent_runtime,
        capability_invoker=capability_invoker,
        knowledge_search=knowledge_search,
        graph_query=graph_query,
        access_checker=access_checker,
    )


async def execute_ai_node(
    adapter: WorkflowAINodeAdapter,
    node: dict[str, Any],
    mapped: dict[str, Any],
    variables: dict[str, Any],
    initial_input: Any,
    scope: ExecutionScope,
    emit_event: Callable[[str, dict[str, Any]], Any] | None = None,
) -> Any:
    """单节点执行快捷入口（供 workflows.py 按节点分发调用）。"""
    return await adapter.execute_node(node, mapped, variables, initial_input, scope, emit_event=emit_event)


async def execute_workflow_graph(
    config: dict[str, Any],
    message: str,
    emit: Callable[..., Awaitable[bool]],
    *,
    previous: dict[str, Any] | None = None,
    responses: dict[str, Any] | None = None,
    scope: ExecutionScope | None = None,
    ai_adapter: WorkflowAINodeAdapter | None = None,
    emit_sub_event: Callable[[str, dict[str, Any]], Any] | None = None,
) -> dict[str, Any] | None:
    """支持纯数据 + 6 类 AI 节点的完整工作流执行器（签名兼容 workflows.execute_graph）。"""
    by_id, incoming, order = validate_workflow_graph(config, publish=True)
    try:
        data = json.loads(message)
    except ValueError:
        data = {"text": message}
    validate_value(data, config.get("inputSchema"))
    validate_runtime_schema(data, config.get("inputSchema"), "input")

    responses = responses or {}
    state = {
        key: value
        for key, value in (previous or {}).items()
        if value["status"] in ("COMPLETED", "SKIPPED")
        or (value["status"] == "WAITING_INPUT" and key not in responses)
    }
    results = {
        key: value["output"]
        for key, value in state.items()
        if value["status"] == "COMPLETED" and by_id[key]["type"] == "END"
    }
    context = config.get("contextVariables") or {}
    raw_parallel = config.get("maxParallel")
    try:
        parallel = max(1, min(16, int(raw_parallel))) if raw_parallel is not None else 4
    except (TypeError, ValueError, OverflowError):
        _invalid("maxParallel 必须为整数")
    capacity = asyncio.Semaphore(parallel)

    async def execute_node(key: str, active: list[dict[str, Any]], variables: dict[str, Any]) -> bool:
        async with capacity:
            node = by_id[key]
            kind = node["type"]
            cfg = node.get("config") or {}
            mapped = resolve(node.get("inputMap") or {}, variables)
            if not mapped:
                mapped = {
                    "input": data,
                    **{edge["source"]: state[edge["source"]]["output"] for edge in active},
                }
            validate_value(mapped, cfg.get("inputSchema"))
            started = {"status": "RUNNING", "input": mapped}
            if not await emit("node.started", {"nodeId": key, "nodeType": kind}, kind, started):
                return False
            if kind == "HUMAN" and key not in responses:
                waiting = {**started, "status": "WAITING_INPUT"}
                if not await emit("interaction.required", {"nodeId": key, **cfg}, kind, waiting):
                    return False
                state[key] = waiting
                return True
            try:
                if kind == "START":
                    output = data
                elif kind == "END":
                    output = mapped["input"] if set(mapped) == {"input"} else mapped
                elif kind in ("PARALLEL", "JOIN"):
                    output = mapped
                elif kind == "HUMAN":
                    output = responses[key]
                elif kind == "CONDITION":
                    branch = condition(cfg.get("expression", cfg), variables)
                    output = {"branch": branch, "value": branch}
                elif kind in AI_NODE_TYPES:
                    if ai_adapter is None or scope is None:
                        raise SessionError(503, "AI_NODE_UNCONFIGURED", f"工作流 AI 节点未装配执行上下文：{kind}")
                    output = await ai_adapter.execute_node(
                        node, mapped, variables, data, scope, emit_event=emit_sub_event
                    )
                else:
                    raise SessionError(400, "VALIDATION_FAILED", f"未知流程节点类型：{kind}")
                validate_value(output, cfg.get("resultSchema"))
            except SessionError as exc:
                await emit(
                    "node.failed",
                    {"nodeId": key, "errorType": "ApiException", "errorCode": exc.code},
                    kind,
                    {**started, "status": "FAILED", "errorCode": exc.code, "errorType": "ApiException"},
                )
                raise
            except Exception as exc:
                await emit(
                    "node.failed",
                    {"nodeId": key, "errorType": type(exc).__name__},
                    kind,
                    {**started, "status": "FAILED", "errorCode": "WORKFLOW_NODE_FAILED", "errorType": type(exc).__name__},
                )
                raise

            complete = {**started, "status": "COMPLETED", "output": output}
            if not await emit("node.completed", {"nodeId": key, "nodeType": kind, "output": output}, kind, complete):
                return False
            state[key] = complete
            if kind == "END":
                results[key] = output
            return True

    while any(state.get(key, {}).get("status") not in ("COMPLETED", "SKIPPED") for key in order):
        runnable = []
        skipped_any = False
        for key in order:
            if key in state or any(
                state.get(edge["source"], {}).get("status") not in ("COMPLETED", "SKIPPED")
                for edge in incoming[key]
            ):
                continue
            variables = {"input": data, "nodes": dict(state), "context": context}
            active = [edge for edge in incoming[key] if activate(edge, state, variables)]
            kind = by_id[key]["type"]
            if kind == "START" or active:
                runnable.append((key, active, variables))
            else:
                state[key] = {"status": "SKIPPED"}
                skipped_any = True
                if not await emit("node.skipped", {"nodeId": key}, kind, state[key]):
                    return None
        if not runnable:
            if skipped_any:
                continue
            if any(value["status"] == "WAITING_INPUT" for value in state.values()):
                return None
            raise SessionError(422, "WORKFLOW_DEADLOCK", "流程存在无法到达的节点或未满足的汇合")

        tasks = [asyncio.create_task(execute_node(key, active, variables)) for key, active, variables in runnable]
        try:
            if not all(await asyncio.gather(*tasks)):
                return None
        finally:
            for task in tasks:
                if not task.done():
                    task.cancel()
            await asyncio.gather(*tasks, return_exceptions=True)

    if len(results) == 1:
        output = next(iter(results.values()))
        return output if isinstance(output, dict) else {"value": output, "text": as_text(output)}
    return {key: results[key] for key in order if key in results}
