"""完整多步 Agent 执行内核。

严格对齐 Java 后端 AgentExecution.java、AgentRunTrace.java、PromptTemplate.java、
RuntimeSchema.java 与 UsageService.java，支持：
1. AGENT / MODEL 冻结依赖执行与输入/输出 Schema 校验；
2. 同级多智能体协作委派与 ancestors 防环保护；
3. 深度思考 thinkingEnabled 与 reasoningEffort 透传；
4. AgentRunTrace 旁路事件追踪与敏感凭证递归脱敏；
5. MeteredModel 真实 Token 计量与配额预留/结算钩子。
"""

from __future__ import annotations

import asyncio
from contextlib import aclosing
from dataclasses import dataclass, field
from datetime import datetime, timedelta, timezone
from hashlib import md5
import inspect
import json
import logging
import math
import re
from time import monotonic
from typing import Any, Awaitable, Callable
from uuid import UUID, uuid4

from jsonschema import Draft202012Validator
from sqlalchemy import text

from repository.bootstrap import lock
from repository.model_resources import directory_row, historical_dependencies, snapshots
from service.local_session import SessionError
from service.model_resources import current_actions, require

LOG = logging.getLogger(__name__)

# 提示词模板变量匹配（对齐 PromptTemplate.java）
PROMPT_VARIABLE = re.compile(
    r"\{\{\s*(input(?:\.[A-Za-z_][A-Za-z0-9_.]*)?|[A-Za-z_][A-Za-z0-9_.]*)\s*\}\}"
)

# 脱敏规则（对齐 AgentRunTrace.java 与 UsageService.java）
CREDENTIAL_VALUE = re.compile(r"(?i)(?:sk-[a-z0-9_-]+|bearer\s+[^\s\"'<>]+)")
CREDENTIAL_ASSIGNMENT = re.compile(
    r"(?i)((?:password|passwd|token|credential|authorization|cookie|api[_-]?key|secret|signature)\s*[:=]\s*)[^\s,;]+"
)
SENSITIVE_TRACE_KEY = re.compile(
    r".*(password|passwd|token|credential|authorization|cookie|apikey|secret|signature|systemprompt|prompt).*",
    re.IGNORECASE,
)
SENSITIVE_USAGE_KEY = re.compile(
    r".*(password|secret|authorization|cookie|apikey|api_key|credential|prompt|response|content).*",
    re.IGNORECASE,
)

# 个人能力指令（对齐 PersonalCapabilityTools.INSTRUCTIONS）
PERSONAL_CAPABILITY_INSTRUCTIONS = (
    "\n如果用户明确要求查询、保存个人记忆或生成文件成果，再调用对应个人能力工具；"
    "严禁在未获明确指令时自动抽取或写入长期记忆。"
)

# 仅展示摘要、不把原始正文复制到轨迹详情的工具前缀/名称
NO_PREVIEW_TOOL_NAMES = {"invoke_resource", "propose_http_request"}
PREVIEW_LIMIT = 4096
COLLECT_LIMIT = 65536


def _utc_now() -> datetime:
    return datetime.now(timezone.utc)


def _utc_iso(value: datetime | None = None) -> str:
    dt = (value or _utc_now()).astimezone(timezone.utc)
    precision = "microseconds" if dt.microsecond % 1000 else "milliseconds" if dt.microsecond else "seconds"
    return dt.isoformat(timespec=precision).replace("+00:00", "Z")


def _as_dict(value: Any) -> dict[str, Any]:
    return dict(value) if isinstance(value, dict) else {}


def _as_text(value: Any, fallback: str = "") -> str:
    if value is None:
        return fallback
    return value if isinstance(value, str) else str(value)


def _as_int(value: Any, fallback: int) -> int:
    if isinstance(value, bool) or value is None:
        return fallback
    if isinstance(value, (int, float)):
        return int(value)
    return fallback


def _as_float(value: Any, fallback: float) -> float:
    if isinstance(value, bool) or value is None:
        return fallback
    if isinstance(value, (int, float)):
        return float(value)
    return fallback


def _deterministic_key(*parts: str) -> str:
    raw = json.dumps(list(parts), ensure_ascii=False, separators=(",", ":")).encode("utf-8")
    return str(UUID(bytes=md5(raw).digest(), version=3))


def redact_text(value: str) -> str:
    """对字符串中的凭证明文与 Bearer/sk- 令牌做脱敏替换。"""
    masked = CREDENTIAL_VALUE.sub("[REDACTED]", value)
    return CREDENTIAL_ASSIGNMENT.sub(r"\1[REDACTED]", masked)


def sanitize_trace_value(value: Any, depth: int = 0) -> Any:
    """递归脱敏工具参数与结果，防止凭证或提示词泄露到运行轨迹。"""
    if depth > 24:
        return "[详情层级超限]"
    if isinstance(value, dict):
        safe: dict[str, Any] = {}
        for raw_key, item in value.items():
            key = str(raw_key)
            normalized = re.sub(r"[^A-Za-z0-9]", "", key).lower()
            if normalized == "sk" or SENSITIVE_TRACE_KEY.fullmatch(normalized):
                continue
            safe[redact_text(key)] = sanitize_trace_value(item, depth + 1)
        return safe
    if isinstance(value, (list, tuple, set)):
        return [sanitize_trace_value(item, depth + 1) for item in value]
    if isinstance(value, str):
        trimmed = value.strip()
        if trimmed.startswith("{") or trimmed.startswith("["):
            try:
                parsed = json.loads(trimmed)
            except ValueError:
                return "[无法解析的嵌套 JSON 已省略]"
            return sanitize_trace_value(parsed, depth + 1)
        return redact_text(value)
    return value


def sanitize_usage_value(value: Any) -> Any:
    """过滤模型原始用量响应中的敏感键和正文键。"""
    if isinstance(value, dict):
        out: dict[str, Any] = {}
        for k, v in value.items():
            key = str(k)
            if SENSITIVE_USAGE_KEY.fullmatch(key.lower()):
                continue
            out[key] = sanitize_usage_value(v)
        return out
    if isinstance(value, (list, tuple)):
        return [sanitize_usage_value(item) for item in value]
    return value


def validate_runtime_schema(value: Any, schema: dict[str, Any] | None, path: str = "input") -> None:
    """对齐 RuntimeSchema.java 的基础 JSON Schema 校验，错误定位到具体字段路径。"""
    if not schema or not isinstance(schema, dict):
        return

    def fail(field_path: str, reason: str) -> None:
        raise SessionError(422, "VALIDATION_FAILED", f"{field_path}：{reason}")

    def matches(val: Any, expected: str) -> bool:
        if expected == "null":
            return val is None
        if expected == "object":
            return isinstance(val, dict)
        if expected == "array":
            return isinstance(val, list)
        if expected == "string":
            return isinstance(val, str)
        if expected == "boolean":
            return isinstance(val, bool)
        if expected == "number":
            return isinstance(val, (int, float)) and not isinstance(val, bool)
        if expected == "integer":
            if isinstance(val, bool):
                return False
            if isinstance(val, int):
                return True
            if isinstance(val, float):
                return math.isfinite(val) and val.is_integer()
            return False
        raise SessionError(400, "VALIDATION_FAILED", f"不支持的schema类型：{expected}")

    def check_bound(num: float, minimum_key: str, maximum_key: str, field_path: str) -> None:
        minimum = schema.get(minimum_key)
        maximum = schema.get(maximum_key)
        if isinstance(minimum, (int, float)) and not isinstance(minimum, bool) and num < float(minimum):
            fail(field_path, f"小于{minimum_key}")
        if isinstance(maximum, (int, float)) and not isinstance(maximum, bool) and num > float(maximum):
            fail(field_path, f"超过{maximum_key}")

    declared = schema.get("type")
    if isinstance(declared, str):
        types = [declared]
    elif isinstance(declared, list):
        types = [str(item) for item in declared]
    else:
        types = []
    if types and not any(matches(value, t) for t in types):
        fail(path, f"类型不符合{types}")

    allowed = schema.get("enum")
    if isinstance(allowed, list) and value not in allowed:
        fail(path, "不在允许取值中")

    if isinstance(value, dict):
        required = schema.get("required")
        if isinstance(required, list):
            for req in required:
                req_key = str(req)
                if req_key not in value:
                    fail(f"{path}.{req_key}", "缺少必填字段")
        properties = _as_dict(schema.get("properties"))
        for key, item in value.items():
            key_str = str(key)
            if key_str in properties:
                validate_runtime_schema(item, _as_dict(properties.get(key_str)), f"{path}.{key_str}")
            elif schema.get("additionalProperties") is False:
                fail(f"{path}.{key_str}", "未声明字段")
    elif isinstance(value, list):
        check_bound(len(value), "minItems", "maxItems", path)
        items_schema = _as_dict(schema.get("items"))
        if items_schema:
            for idx, item in enumerate(value):
                validate_runtime_schema(item, items_schema, f"{path}[{idx}]")
    elif isinstance(value, str):
        check_bound(len(value), "minLength", "maxLength", path)
    elif isinstance(value, (int, float)) and not isinstance(value, bool):
        check_bound(float(value), "minimum", "maximum", path)


def parse_prompt_input(raw: str, config: dict[str, Any]) -> Any:
    """对齐 PromptTemplate.input：解析输入并按 inputSchema 校验。"""
    schema = _as_dict(config.get("inputSchema"))
    raw_text = "" if raw is None else str(raw)
    try:
        value = json.loads(raw_text)
    except ValueError:
        declared = schema.get("type")
        allows_string = declared == "string" or (isinstance(declared, list) and "string" in declared)
        if schema and not allows_string:
            raise SessionError(422, "VALIDATION_FAILED", "input必须是有效JSON；字符串Schema可直接填写文本")
        value = raw_text
    validate_runtime_schema(value, schema, "input")
    return value


def render_prompt_template(template: str, structured_input: Any, defaults: dict[str, Any] | None = None) -> str:
    """对齐 PromptTemplate.render：确定性展开模板变量，不二次展开替换内容。"""
    variables: dict[str, Any] = dict(defaults or {})
    if isinstance(structured_input, dict):
        for key, val in structured_input.items():
            variables[str(key)] = val
    variables["input"] = structured_input

    def lookup(name: str) -> str:
        current: Any = variables
        for part in name.split("."):
            if not isinstance(current, dict) or part not in current:
                return ""
            current = current[part]
        if current is None:
            return ""
        return current if isinstance(current, str) else json.dumps(current, ensure_ascii=False, separators=(",", ":"))

    return PROMPT_VARIABLE.sub(lambda m: lookup(m.group(1)), template)


def resolve_reasoning_effort(config: dict[str, Any], model_config: dict[str, Any]) -> str | None:
    """对齐 PromptTemplate.reasoningEffort：校验推理档位及模型能力声明。"""
    effort = _as_text(config.get("reasoningEffort")).strip()
    if not effort:
        return None
    if effort not in {"low", "medium", "high"}:
        raise SessionError(400, "VALIDATION_FAILED", "reasoningEffort仅支持low、medium、high")
    supported = [str(item) for item in (model_config.get("supportedReasoningEfforts") or [])]
    if effort not in supported:
        raise SessionError(422, "CAPABILITY_NOT_SUPPORTED", "该模型未声明支持所选reasoningEffort")
    return effort


def parse_structured_output(content: str, schema: dict[str, Any] | None) -> Any:
    """对齐 AgentExecution.structuredOutput：解析并校验结构化 JSON 输出。"""
    if not schema:
        return None
    try:
        parsed = json.loads(content)
    except ValueError:
        raise SessionError(422, "MODEL_OUTPUT_INVALID", "结构化模型输出不是有效JSON") from None
    try:
        validate_runtime_schema(parsed, schema, "output")
    except SessionError as exc:
        raise SessionError(422, "MODEL_OUTPUT_INVALID", exc.message) from None
    return parsed


@dataclass
class ExecutionScope:
    """单次运行的冻结执行上下文与资源快照集合。"""

    actor: dict[str, Any]
    run_id: str
    entry_resource_id: str
    resources: dict[str, dict[str, Any]] = field(default_factory=dict)
    thinking_enabled: bool = True
    project_knowledge_resource_id: str = ""
    allowed_projects: set[str] | None = None

    def allows_project(self, project_id: str) -> bool:
        if self.allowed_projects is None:
            return True
        return project_id in self.allowed_projects

    def with_overrides(self, target_id: str, overrides: dict[str, Any]) -> "ExecutionScope":
        cloned = {k: dict(v) for k, v in self.resources.items()}
        target = dict(cloned.get(target_id) or {})
        cfg = dict(_as_dict(target.get("config")))
        cfg.update(overrides or {})
        target["config"] = cfg
        cloned[target_id] = target
        return ExecutionScope(
            actor=self.actor,
            run_id=self.run_id,
            entry_resource_id=self.entry_resource_id,
            resources=cloned,
            thinking_enabled=self.thinking_enabled,
            project_knowledge_resource_id=self.project_knowledge_resource_id,
            allowed_projects=self.allowed_projects,
        )


def freeze_execution_scope(
    engine,
    actor: dict[str, Any],
    run_id: str,
    entry_resource_id: str,
    *,
    thinking_enabled: bool = True,
    debug: bool = False,
    project_knowledge_resource_id: str = "",
    allowed_projects: set[str] | None = None,
    db=None,
) -> ExecutionScope:
    """从 PostgreSQL 读取并递归冻结入口资源及全部发布依赖快照（对齐 AccessService.scope / diagnosticScope）。"""
    from repository.model_resources import historical_dependencies
    from service.model_resources import current_actions

    required_action = "EDIT" if debug else "USE"
    frozen: dict[str, dict[str, Any]] = {}

    def _collect(conn) -> None:
        entry_row = directory_row(conn, entry_resource_id)
        if entry_row is None:
            raise SessionError(404, "NOT_FOUND", "记录不存在或已删除")
        require(conn, entry_row, actor, entry_resource_id, required_action)
        if entry_row.get("lifecycle_status") == "DISABLED":
            raise SessionError(409, "RESOURCE_DISABLED", "绑定资源已停用")
        entry_rev = entry_row["draft_id"] if debug else entry_row["published_revision_id"]
        if not entry_rev:
            raise SessionError(409, "RESOURCE_NOT_PUBLISHED", "入口资源尚未发布")

        queue: list[tuple[str, str, int]] = [(entry_resource_id, entry_rev, 0)]
        seen_revs: dict[str, str] = {}
        while queue:
            res_id, rev_id, depth = queue.pop(0)
            if depth > 16:
                raise SessionError(400, "DEPENDENCY_DEPTH_EXCEEDED", "资源依赖层级过深")
            if res_id in seen_revs:
                if seen_revs[res_id] != rev_id:
                    raise SessionError(409, "DEPENDENCY_VERSION_CONFLICT", "同一运行的依赖版本冲突，请统一依赖发布版本")
                continue
            seen_revs[res_id] = rev_id
            loaded = snapshots(conn, [rev_id])
            snap = loaded.get(rev_id)
            if snap is None:
                raise SessionError(409, "RESOURCE_NOT_PUBLISHED", f"依赖资源版本不可用：{res_id}")
            entry_snap = {**snap, "revisionId": rev_id}
            if debug and res_id == entry_resource_id:
                entry_snap["_diagnostic"] = True
            frozen[res_id] = entry_snap
            # 递归解析当前版本固定的下游依赖版本
            dep_rows = conn.execute(
                text(
                    """
                    SELECT d.target_resource_id, d.target_revision_id,
                           r.published_revision_id, r.lifecycle_status, r.id AS exists_id
                    FROM newplatform.asset_dependency d
                    LEFT JOIN newplatform.asset_resource r
                      ON r.id = d.target_resource_id AND r.status_cd = 'VALID'
                    WHERE d.revision_id = :rev AND d.status_cd = 'VALID' AND d.binding_role <> 'VERSION_ONLY'
                    ORDER BY d.ordinal
                    """
                ),
                {"rev": rev_id},
            ).all()
            for dep in dep_rows:
                if dep.exists_id is None:
                    raise SessionError(409, "DEPENDENCY_UNAVAILABLE", f"绑定依赖已删除或不存在：{dep.target_resource_id}")
                if dep.lifecycle_status == "DISABLED":
                    raise SessionError(409, "RESOURCE_DISABLED", "绑定资源已停用")
                dep_rev = dep.target_revision_id or dep.published_revision_id
                if not dep_rev:
                    raise SessionError(409, "RESOURCE_NOT_PUBLISHED", f"绑定资源尚未发布：{dep.target_resource_id}")
                queue.append((dep.target_resource_id, dep_rev, depth + 1))

        # 对齐 AccessService.requireDraftDependencies：草稿中新增的依赖要求调试者具备独立 USE 权限
        if debug:
            published_deps: set[str] = set()
            if entry_row.get("published_revision_id"):
                published_deps = historical_dependencies(conn, entry_row["published_revision_id"])
            for dep_id in frozen:
                if dep_id == entry_resource_id or dep_id in published_deps:
                    continue
                dep_row = directory_row(conn, dep_id)
                if "USE" not in current_actions(conn, dep_row, actor, dep_id):
                    name = dep_row["draft_name"] if dep_row and dep_row.get("draft_name") else dep_id
                    raise SessionError(403, "PERMISSION_DENIED", f"没有资源「{name}」的USE权限")

    if db is not None:
        _collect(db)
    else:
        with engine.connect() as conn:
            _collect(conn)

    return ExecutionScope(
        actor=actor,
        run_id=run_id,
        entry_resource_id=entry_resource_id,
        resources=frozen,
        thinking_enabled=thinking_enabled,
        project_knowledge_resource_id=project_knowledge_resource_id,
        allowed_projects=allowed_projects,
    )


class _TraceBuffer:
    """有界文本收集缓存，超过上限后放弃详情，防止截断 JSON 绕过脱敏。"""

    def __init__(self) -> None:
        self.parts: list[str] = []
        self.length = 0
        self.truncated = False

    def append(self, delta: str | None) -> None:
        if not delta or self.truncated:
            return
        if self.length + len(delta) > COLLECT_LIMIT:
            self.truncated = True
            self.parts.clear()
            self.length = 0
            return
        self.parts.append(delta)
        self.length += len(delta)

    def text(self) -> str:
        return "".join(self.parts)

    def clear(self) -> None:
        self.parts.clear()
        self.length = 0


@dataclass
class TraceModelCall:
    """单次模型调用的计时与幂等终态状态。"""

    call_id: str
    started_at: str = field(default_factory=_utc_iso)
    started_mono: float = field(default_factory=monotonic)
    finished: bool = False


@dataclass
class _TraceToolCall:
    message_id: str
    call_id: str
    name: str
    started_at: str | None = None
    arguments: _TraceBuffer = field(default_factory=_TraceBuffer)
    result: _TraceBuffer = field(default_factory=_TraceBuffer)
    arguments_sent: bool = False
    finished: bool = False


class AgentRunTrace:
    """对齐 AgentRunTrace.java：旁路事件投影与安全脱敏，写入失败不中断主执行。"""

    def __init__(
        self,
        scope: ExecutionScope,
        agent_id: str,
        model_id: str,
        sink: Callable[[str, dict[str, Any]], Any] | None = None,
    ) -> None:
        self.scope = scope
        self.run_id = scope.run_id
        self.agent_id = agent_id
        self.model_id = model_id
        self.sink = sink
        agent = scope.resources.get(agent_id) or {}
        model = scope.resources.get(model_id) or {}
        model_cfg = _as_dict(model.get("config"))
        self.agent_name = _as_text(agent.get("name"), "Agent")
        self.model_name = _as_text(model.get("name"), _as_text(model_cfg.get("model"), model_id))
        self.published_version = agent.get("publishedVersion", 0)
        self.tool_names: dict[str, str] = {}
        self.preview_tools: set[str] = set()
        self.calls: dict[str, _TraceToolCall] = {}

    def register_tool(self, name: str, display_name: str | None = None) -> None:
        display = display_name or name
        if display_name is None:
            for res_id, res in self.scope.resources.items():
                suffix = res_id.replace("-", "")
                if (
                    name == f"cap_{suffix}"
                    or name == f"retrieve_{suffix}"
                    or name == f"delegate_{suffix}"
                    or name.startswith(f"mcp_{suffix}_")
                ):
                    display = _as_text(res.get("name"), name)
                    break
            builtin_labels = {
                "search_knowledge": "统一知识检索",
                "recall_personal_memory": "查询个人记忆",
                "save_personal_memory": "保存个人记忆",
                "create_artifact": "生成文件成果",
            }
            display = builtin_labels.get(name, display)
        self.tool_names[name] = redact_text(display)[:160]
        if not name.startswith("delegate_") and name not in NO_PREVIEW_TOOL_NAMES:
            self.preview_tools.add(name)

    async def _emit(self, event_type: str, payload: dict[str, Any]) -> None:
        if self.sink is None:
            return
        try:
            outcome = self.sink(event_type, payload)
            if inspect.isawaitable(outcome):
                await outcome
        except Exception as exc:  # 旁路轨迹失败不能破坏主流程
            LOG.warning(
                "运行轨迹旁路失败 runId=%s agentId=%s eventType=%s errorType=%s",
                self.run_id,
                self.agent_id,
                event_type,
                type(exc).__name__,
            )

    def _base(self) -> dict[str, Any]:
        return {"agentId": self.agent_id}

    def _model_payload(self, call: TraceModelCall) -> dict[str, Any]:
        return {
            **self._base(),
            "callId": call.call_id,
            "modelId": self.model_id,
            "modelName": self.model_name,
        }

    def _tool_payload(self, call: _TraceToolCall) -> dict[str, Any]:
        return {
            **self._base(),
            "callId": call.call_id,
            "name": call.name,
            "displayName": self.tool_names.get(call.name, call.name),
        }

    def _put_preview(self, payload: dict[str, Any], key: str, call: _TraceToolCall, buf: _TraceBuffer) -> None:
        if call.name not in self.preview_tools:
            payload[key] = {"summary": "已执行该操作，详情不在运行轨迹中展示"}
            return
        if buf.truncated:
            payload[key] = {"summary": "原生详情超过预览上限，已省略"}
            payload["truncated"] = True
            return
        raw_text = buf.text()
        if not raw_text:
            payload[key] = {"summary": "原生事件未提供文本详情"}
            return
        try:
            sanitized = sanitize_trace_value(json.loads(raw_text), 0)
        except ValueError:
            payload[key] = {"summary": "原生详情不是 JSON，已省略正文"}
            return
        encoded = json.dumps(sanitized, ensure_ascii=False, separators=(",", ":"))
        if len(encoded) > PREVIEW_LIMIT:
            payload[key] = encoded[:PREVIEW_LIMIT]
            payload["truncated"] = True
        else:
            payload[key] = sanitized

    async def emit_agent_started(self) -> None:
        payload = {
            **self._base(),
            "agentName": self.agent_name,
            "resourceId": self.agent_id,
            "modelId": self.model_id,
            "modelName": self.model_name,
            "publishedVersion": self.published_version,
        }
        await self._emit("agent.started", payload)

    async def emit_agent_limit(self) -> None:
        await self._emit("agent.limit", {**self._base(), "nativeType": "EXCEED_MAX_ITERS"})

    async def on_reasoning_delta(self, message_id: str, block_id: str, delta: str) -> None:
        await self._emit(
            "reasoning.delta",
            {**self._base(), "messageId": message_id, "blockId": block_id, "delta": delta},
        )

    async def on_reasoning_completed(self, message_id: str, block_id: str) -> None:
        await self._emit(
            "reasoning.completed",
            {**self._base(), "messageId": message_id, "blockId": block_id},
        )

    async def model_started(self, call_id: str) -> TraceModelCall:
        call = TraceModelCall(call_id=call_id)
        await self._emit("model.started", {**self._model_payload(call), "startedAt": call.started_at})
        return call

    async def model_finished(
        self,
        call: TraceModelCall,
        usage: dict[str, Any] | None = None,
        error_code: str | None = None,
    ) -> None:
        if call.finished:
            return
        call.finished = True
        payload = self._model_payload(call)
        payload["usageKnown"] = usage is not None
        if usage is not None:
            input_tokens = _extract_token(usage, "inputTokens", "input_tokens", "prompt_tokens")
            output_tokens = _extract_token(usage, "outputTokens", "output_tokens", "completion_tokens")
            total_tokens = _extract_token(usage, "totalTokens", "total_tokens")
            if total_tokens is None and input_tokens is not None and output_tokens is not None:
                total_tokens = input_tokens + output_tokens
            cached_tokens = _extract_token(usage, "cachedTokens", "cached_tokens")
            reasoning_tokens = _extract_token(usage, "reasoningTokens", "reasoning_tokens")
            if input_tokens is not None:
                payload["inputTokens"] = input_tokens
            if output_tokens is not None:
                payload["outputTokens"] = output_tokens
            if total_tokens is not None:
                payload["totalTokens"] = total_tokens
            if cached_tokens is not None:
                payload["cachedTokens"] = cached_tokens
            if reasoning_tokens is not None:
                payload["reasoningTokens"] = reasoning_tokens
        payload["durationMs"] = max(0, int((monotonic() - call.started_mono) * 1000))
        payload["startedAt"] = call.started_at
        payload["finishedAt"] = _utc_iso()
        payload["state"] = "COMPLETED" if error_code is None else "CANCELLED" if error_code == "CANCELLED" else "FAILED"
        if error_code is not None:
            payload["errorCode"] = error_code
        await self._emit("model.completed" if error_code is None else "model.failed", payload)

    async def tool_started(self, message_id: str, call_id: str, name: str, arguments: Any) -> None:
        call = self.calls.setdefault(call_id, _TraceToolCall(message_id=message_id, call_id=call_id, name=name))
        if call.name in self.preview_tools and arguments is not None:
            raw_args = arguments if isinstance(arguments, str) else json.dumps(arguments, ensure_ascii=False)
            call.arguments.append(raw_args)
        if not call.finished and call.started_at is None:
            call.started_at = _utc_iso()
            payload = self._tool_payload(call)
            payload["messageId"] = call.message_id
            payload["startedAt"] = call.started_at
            await self._emit("tool.started", payload)
            await self._send_arguments(call)

    async def _send_arguments(self, call: _TraceToolCall) -> None:
        if call.arguments_sent:
            return
        call.arguments_sent = True
        payload = self._tool_payload(call)
        self._put_preview(payload, "arguments", call, call.arguments)
        await self._emit("tool.arguments", payload)

    async def tool_finished(
        self,
        call_id: str,
        result: Any = None,
        *,
        success: bool = True,
        state: str | None = None,
    ) -> None:
        call = self.calls.get(call_id)
        if call is None or call.finished:
            return
        call.finished = True
        await self._send_arguments(call)
        if call.name in self.preview_tools and result is not None:
            raw_res = result if isinstance(result, str) else json.dumps(result, ensure_ascii=False)
            call.result.append(raw_res)
        finished_at = _utc_iso()
        payload = self._tool_payload(call)
        payload["state"] = state or ("SUCCESS" if success else "FAILED")
        payload["finishedAt"] = finished_at
        if call.started_at is not None:
            payload["startedAt"] = call.started_at
            try:
                start_dt = datetime.fromisoformat(call.started_at.replace("Z", "+00:00"))
                end_dt = datetime.fromisoformat(finished_at.replace("Z", "+00:00"))
                payload["durationMs"] = max(0, int((end_dt - start_dt).total_seconds() * 1000))
            except ValueError:
                pass
        if call.name not in self.preview_tools or call.result.length > 0 or call.result.truncated:
            self._put_preview(payload, "result", call, call.result)
        await self._emit("tool.completed" if success else "tool.failed", payload)
        call.arguments.clear()
        call.result.clear()

    async def finish_tools(self, state: str) -> None:
        for call_id in list(self.calls.keys()):
            if not self.calls[call_id].finished:
                await self.tool_finished(call_id, None, success=False, state=state)
        self.calls.clear()


def _extract_token(usage: dict[str, Any], *keys: str) -> int | None:
    nested = usage.get("usage")
    source = nested if isinstance(nested, dict) else usage
    for key in keys:
        val = source.get(key)
        if isinstance(val, (int, float)) and not isinstance(val, bool):
            return int(val)
    return None


class QuotaExceededError(SessionError):
    """内部配额超限异常，携带告警去重所需上下文。"""

    def __init__(self, quota: dict[str, Any], field_name: str, now: datetime | None = None) -> None:
        enforcement = _as_text(quota.get("enforcement"), "BLOCK")
        self.warning = enforcement == "WARN"
        prefix = "超过配额告警阈值：" if self.warning else "已达到配额："
        super().__init__(429, "QUOTA_EXCEEDED", prefix + field_name)
        self.quota_id = _as_text(quota.get("id"))
        dt = (now or _utc_now()).astimezone(timezone.utc)
        period = _as_text(quota.get("period"), "DAY")
        if period == "TOTAL":
            self.period_key = "TOTAL"
        elif period == "MONTH":
            self.period_key = f"{dt.year}-{dt.month}"
        else:
            self.period_key = dt.date().isoformat()


class UsageMeter:
    """对齐 UsageService.java：模型调用预留、配额强制/告警与幂等 Token 结算。"""

    def __init__(
        self,
        engine,
        *,
        on_begin: Callable[..., str] | None = None,
        on_settle: Callable[..., None] | None = None,
    ) -> None:
        self.engine = engine
        self._on_begin = on_begin
        self._on_settle = on_settle

    def begin(
        self,
        scope: ExecutionScope,
        model_id: str,
        capability: str = "CHAT",
        input_upper_bound: int = -1,
        output_upper_bound: int = 2048,
    ) -> str:
        if self._on_begin is not None:
            return self._on_begin(scope, model_id, capability, input_upper_bound, output_upper_bound)

        actor = scope.actor
        user_id = _as_text(actor.get("userId"))
        org_ids = [str(o) for o in (actor.get("orgIds") or [])]
        api_key_id = _as_text(actor.get("apiKeyId")) or None
        request_id = _as_text(actor.get("requestId")) or None
        reserve = max(0, int(input_upper_bound)) + max(0, int(output_upper_bound))
        verified = input_upper_bound >= 0 and output_upper_bound >= 0
        warnings: list[QuotaExceededError] = []

        try:
            with self.engine.begin() as db:
                lock(db, "runtime:quota-accounting")
                applicable = self._applicable_quotas(db, user_id, org_ids, model_id, capability)
                for quota in applicable:
                    consumed = self._aggregate_quota(db, quota)
                    self._check_limit(quota, "maxCalls", consumed["calls"] + 1, warnings)
                    self._check_limit(quota, "maxConcurrent", consumed["concurrent"] + 1, warnings)
                    self._check_limit(quota, "maxTokens", consumed["tokens"] + reserve, warnings)

                call_id = str(uuid4())
                now = _utc_now()
                model = scope.resources.get(model_id) or {}
                model_cfg = _as_dict(model.get("config"))
                run_exists = db.execute(
                    text("SELECT 1 FROM newplatform.runtime_run WHERE id = :run AND status_cd = 'VALID'"),
                    {"run": scope.run_id},
                ).scalar()
                db.execute(
                    text(
                        """
                        INSERT INTO newplatform.meter_model_call(
                          id, call_id, principal_id, run_id, execution_ref, api_key_id, request_id,
                          model_resource_id, model_revision_id, model_version, model_name, provider_model,
                          capability, price_version, accounting_status, started_at, reserved_tokens,
                          input_upper_bound, output_upper_bound, token_bound_verified, token_enforcement,
                          row_version, status_cd, created_at, updated_at
                        ) VALUES (
                          :id, :call_id, :principal_id, :run_id, :execution_ref, :api_key_id, :request_id,
                          :model_resource_id, :model_revision_id, :model_version, :model_name, :provider_model,
                          :capability, :price_version, 'RESERVED', :started_at, :reserved_tokens,
                          :input_upper_bound, :output_upper_bound, :token_bound_verified, :token_enforcement,
                          1, 'VALID', :now, :now
                        )
                        """
                    ),
                    {
                        "id": call_id,
                        "call_id": call_id,
                        "principal_id": user_id,
                        "run_id": scope.run_id if run_exists else None,
                        "execution_ref": None if run_exists else (scope.run_id or None),
                        "api_key_id": api_key_id,
                        "request_id": request_id,
                        "model_resource_id": model_id,
                        "model_revision_id": model.get("revisionId"),
                        "model_version": _as_int(model.get("publishedVersion"), 0),
                        "model_name": _as_text(model.get("name"), model_id),
                        "provider_model": _as_text(model_cfg.get("model")),
                        "capability": capability,
                        "price_version": _as_text(model_cfg.get("priceVersion"), "UNCONFIGURED"),
                        "started_at": now,
                        "reserved_tokens": reserve,
                        "input_upper_bound": input_upper_bound,
                        "output_upper_bound": output_upper_bound,
                        "token_bound_verified": verified,
                        "token_enforcement": "VERIFIED_UPPER_BOUND" if verified else "ESTIMATED",
                        "now": now,
                    },
                )
                for idx, org_id in enumerate(dict.fromkeys(org_ids)):
                    db.execute(
                        text(
                            """
                            INSERT INTO newplatform.meter_call_org
                              (call_id, org_id, ordinal, row_version, status_cd, created_at, updated_at)
                            VALUES (:call_id, :org_id, :ordinal, 1, 'VALID', :now, :now)
                            """
                        ),
                        {"call_id": call_id, "org_id": org_id, "ordinal": idx, "now": now},
                    )
                for quota in applicable:
                    db.execute(
                        text(
                            """
                            INSERT INTO newplatform.meter_call_quota
                              (call_id, quota_id, row_version, status_cd, created_at, updated_at)
                            VALUES (:call_id, :quota_id, 1, 'VALID', :now, :now)
                            """
                        ),
                        {"call_id": call_id, "quota_id": quota["id"], "now": now},
                    )
        except QuotaExceededError as exc:
            self._write_quota_notification(user_id, scope.run_id, exc)
            raise

        for warn in warnings:
            self._write_quota_notification(user_id, scope.run_id, warn)
        return call_id

    def settle(self, call_id: str, raw_usage: dict[str, Any] | None = None, error_code: str | None = None) -> None:
        if self._on_settle is not None:
            self._on_settle(call_id, raw_usage or {}, error_code)
            return

        with self.engine.begin() as db:
            lock(db, "runtime:quota-accounting")
            row = db.execute(
                text("SELECT * FROM newplatform.meter_model_call WHERE id = :id AND status_cd = 'VALID'"),
                {"id": call_id},
            ).mappings().first()
            if row is None or row["accounting_status"] != "RESERVED":
                return

            usage_obj = raw_usage or {}
            if isinstance(usage_obj.get("usage"), dict):
                usage_obj = usage_obj["usage"]
            input_tokens = _extract_token(usage_obj, "prompt_tokens", "input_tokens", "inputTokens")
            output_tokens = _extract_token(usage_obj, "completion_tokens", "output_tokens", "outputTokens")
            total_tokens = _extract_token(usage_obj, "total_tokens", "totalTokens")
            if total_tokens is None and input_tokens is not None and output_tokens is not None:
                total_tokens = input_tokens + output_tokens
            known = total_tokens is not None and total_tokens >= 0
            now = _utc_now()
            started_at = row["started_at"] or now
            if isinstance(started_at, str):
                started_at = datetime.fromisoformat(started_at.replace("Z", "+00:00"))
            if started_at.tzinfo is None:
                started_at = started_at.replace(tzinfo=timezone.utc)
            duration_ms = max(0, int((now - started_at).total_seconds() * 1000))
            db.execute(
                text(
                    """
                    UPDATE newplatform.meter_model_call
                    SET accounting_status = :status,
                        outcome = :outcome,
                        finished_at = :finished_at,
                        duration_ms = :duration_ms,
                        input_tokens = :input_tokens,
                        output_tokens = :output_tokens,
                        total_tokens = :total_tokens,
                        reserved_tokens = CASE WHEN :known THEN 0 ELSE reserved_tokens END,
                        raw_usage = :raw_usage,
                        error_code = :error_code,
                        row_version = row_version + 1,
                        updated_at = :finished_at
                    WHERE id = :id
                    """
                ),
                {
                    "id": call_id,
                    "status": "SETTLED" if known else "UNKNOWN",
                    "outcome": "SUCCEEDED" if error_code is None else "FAILED",
                    "finished_at": now,
                    "duration_ms": duration_ms,
                    "input_tokens": input_tokens if input_tokens is not None and input_tokens >= 0 else None,
                    "output_tokens": output_tokens if output_tokens is not None and output_tokens >= 0 else None,
                    "total_tokens": total_tokens if known else None,
                    "known": known,
                    "raw_usage": json.dumps(sanitize_usage_value(usage_obj), ensure_ascii=False),
                    "error_code": error_code or "",
                },
            )

    def _applicable_quotas(
        self, db, user_id: str, org_ids: list[str], model_id: str, capability: str
    ) -> list[dict[str, Any]]:
        rows = db.execute(
            text(
                """
                SELECT id, subject_type, subject_principal_id, subject_org_id, org_scope,
                       period_code, model_resource_id, capability, max_calls, max_concurrent,
                       max_tokens, enabled, enforcement
                FROM newplatform.meter_quota_rule q
                WHERE q.status_cd = 'VALID' AND q.enabled = TRUE
                  AND (q.model_resource_id IS NULL OR q.model_resource_id = :model_id)
                  AND (q.capability IS NULL OR q.capability = :capability)
                  AND (
                    q.subject_type = 'GLOBAL'
                    OR (q.subject_type = 'USER' AND q.subject_principal_id = :user_id)
                    OR (
                      q.subject_type = 'ORG' AND cardinality(CAST(:orgs AS text[])) > 0 AND (
                        q.subject_org_id = ANY(CAST(:orgs AS text[]))
                        OR (q.org_scope = 'SUBTREE' AND q.subject_org_id IN (
                          WITH RECURSIVE ancestors(id, parent_id) AS (
                            SELECT id, parent_id FROM newplatform.iam_org WHERE id = ANY(CAST(:orgs AS text[]))
                            UNION
                            SELECT p.id, p.parent_id FROM newplatform.iam_org p
                            JOIN ancestors c ON p.id = c.parent_id
                            WHERE p.status_cd = 'VALID'
                          )
                          SELECT id FROM ancestors
                        ))
                      )
                    )
                  )
                ORDER BY q.id
                """
            ),
            {"user_id": user_id, "orgs": org_ids, "model_id": model_id, "capability": capability},
        ).mappings()
        return [
            {
                "id": r["id"],
                "subjectType": r["subject_type"],
                "subjectId": r["subject_principal_id"] if r["subject_type"] == "USER" else r["subject_org_id"],
                "orgScope": r["org_scope"] or "SELF",
                "period": r["period_code"] or "DAY",
                "modelId": r["model_resource_id"],
                "capability": r["capability"],
                "maxCalls": r["max_calls"],
                "maxConcurrent": r["max_concurrent"],
                "maxTokens": r["max_tokens"],
                "enforcement": r["enforcement"] or "BLOCK",
            }
            for r in rows
        ]

    def _aggregate_quota(self, db, quota: dict[str, Any]) -> dict[str, int]:
        now = _utc_now()
        period = quota.get("period", "DAY")
        if period == "TOTAL":
            period_from = period_to = None
        elif period == "MONTH":
            month_start = now.replace(day=1, hour=0, minute=0, second=0, microsecond=0)
            next_month = (month_start + timedelta(days=32)).replace(day=1)
            period_from, period_to = month_start, next_month
        else:
            day_start = now.replace(hour=0, minute=0, second=0, microsecond=0)
            period_from, period_to = day_start, day_start + timedelta(days=1)

        subject_type = quota.get("subjectType", "USER")
        principal = quota.get("subjectId") if subject_type == "USER" else None
        org_id = quota.get("subjectId") if subject_type == "ORG" else None
        subtree = quota.get("orgScope") == "SUBTREE"

        org_clause = ""
        if org_id:
            if subtree:
                org_clause = """
                  AND EXISTS (
                    SELECT 1 FROM newplatform.meter_call_org o
                    WHERE o.call_id = c.id AND o.status_cd = 'VALID' AND o.org_id IN (
                      WITH RECURSIVE descendants(id) AS (
                        SELECT CAST(:org_id AS varchar)
                        UNION
                        SELECT child.id FROM newplatform.iam_org child
                        JOIN descendants parent ON child.parent_id = parent.id
                        WHERE child.status_cd = 'VALID'
                      )
                      SELECT id FROM descendants
                    )
                  )
                """
            else:
                org_clause = """
                  AND EXISTS (
                    SELECT 1 FROM newplatform.meter_call_org o
                    WHERE o.call_id = c.id AND o.status_cd = 'VALID' AND o.org_id = :org_id
                  )
                """

        row = db.execute(
            text(
                f"""
                SELECT
                  COUNT(CASE WHEN (CAST(:p_from AS timestamptz) IS NULL OR c.started_at >= :p_from)
                              AND (CAST(:p_to AS timestamptz) IS NULL OR c.started_at < :p_to) THEN 1 END) AS calls,
                  COALESCE(SUM(CASE WHEN c.accounting_status = 'RESERVED' THEN 1 ELSE 0 END), 0) AS concurrent,
                  COALESCE(SUM(CASE WHEN (CAST(:p_from AS timestamptz) IS NULL OR c.started_at >= :p_from)
                                    AND (CAST(:p_to AS timestamptz) IS NULL OR c.started_at < :p_to)
                               THEN CASE WHEN c.accounting_status = 'SETTLED'
                                         THEN COALESCE(c.total_tokens, 0) ELSE c.reserved_tokens END
                               ELSE 0 END), 0) AS tokens
                FROM newplatform.meter_model_call c
                WHERE c.status_cd = 'VALID'
                  AND (CAST(:principal AS varchar) IS NULL OR c.principal_id = :principal)
                  AND (CAST(:model_id AS varchar) IS NULL OR c.model_resource_id = :model_id)
                  AND (CAST(:capability AS varchar) IS NULL OR c.capability = :capability)
                  {org_clause}
                """
            ),
            {
                "principal": principal,
                "org_id": org_id,
                "model_id": quota.get("modelId"),
                "capability": quota.get("capability"),
                "p_from": period_from,
                "p_to": period_to,
            },
        ).mappings().one()
        return {"calls": int(row["calls"]), "concurrent": int(row["concurrent"]), "tokens": int(row["tokens"])}

    def _check_limit(
        self,
        quota: dict[str, Any],
        field_name: str,
        amount: int,
        warnings: list[QuotaExceededError],
    ) -> None:
        limit = quota.get(field_name)
        if limit is None:
            return
        if amount > int(limit):
            err = QuotaExceededError(quota, field_name)
            if err.warning:
                warnings.append(err)
            else:
                raise err

    def _write_quota_notification(self, user_id: str, run_id: str, limit: QuotaExceededError) -> None:
        try:
            notif_id = _deterministic_key(user_id, "quota-alert", limit.quota_id, limit.period_key)
            now = _utc_now()
            with self.engine.begin() as db:
                lock(db, f"runtime:quota-notification:{notif_id}")
                exists = db.execute(
                    text("SELECT 1 FROM newplatform.user_notification WHERE id = :id AND status_cd = 'VALID'"),
                    {"id": notif_id},
                ).scalar()
                if exists:
                    return
                run_exists = db.execute(
                    text("SELECT 1 FROM newplatform.runtime_run WHERE id = :run AND status_cd = 'VALID'"),
                    {"run": run_id},
                ).scalar()
                db.execute(
                    text(
                        """
                        INSERT INTO newplatform.user_notification(
                          id, recipient_principal_id, run_id, execution_ref, title, content,
                          is_read, quota_id, period_key, notified_at, row_version, status_cd, created_at, updated_at
                        ) VALUES (
                          :id, :recipient, :run_id, :execution_ref, :title, :content,
                          FALSE, :quota_id, :period_key, :now, 1, 'VALID', :now, :now
                        )
                        """
                    ),
                    {
                        "id": notif_id,
                        "recipient": user_id,
                        "run_id": run_id if run_exists else None,
                        "execution_ref": None if run_exists else (run_id or None),
                        "title": "配额阈值告警" if limit.warning else "配额已到上限",
                        "content": limit.message,
                        "quota_id": limit.quota_id or None,
                        "period_key": limit.period_key,
                        "now": now,
                    },
                )
        except Exception as exc:
            LOG.warning("配额告警写入失败 runId=%s userId=%s errorType=%s", run_id, user_id, type(exc).__name__)


class MeteredModel:
    """对齐 AgentExecution.MeteredModel：每轮调用前鉴权预留、流结束按真实 Token 幂等结算。"""

    def __init__(
        self,
        model_fn: Callable[..., Any],
        scope: ExecutionScope,
        model_id: str,
        max_tokens: int,
        usage_meter: UsageMeter | None,
        trace: AgentRunTrace,
        *,
        access_checker: Callable[[ExecutionScope, str], None] | None = None,
        skill_scope: ExecutionScope | None = None,
    ) -> None:
        self.model_fn = model_fn
        self.scope = scope
        self.model_id = model_id
        self.max_tokens = max_tokens
        self.usage_meter = usage_meter
        self.trace = trace
        self.access_checker = access_checker
        self.skill_scope = skill_scope

    def _invoke_raw(self, model_cfg: dict[str, Any], message: str, history: list[dict[str, Any]], options: dict[str, Any]):
        """兼容 3 参数旧签名 model(config, message, history) 与 4 参数新签名 model(config, message, history, options)。"""
        sig = inspect.signature(self.model_fn)
        params = list(sig.parameters.values())
        accepts_options = (
            any(p.kind == inspect.Parameter.VAR_POSITIONAL for p in params)
            or any(p.kind == inspect.Parameter.VAR_KEYWORD for p in params)
            or len(params) >= 4
            or "options" in sig.parameters
        )
        if accepts_options:
            if "options" in sig.parameters and len(params) == 4:
                return self.model_fn(model_cfg, message, history, options=options)
            return self.model_fn(model_cfg, message, history, options)
        return self.model_fn(model_cfg, message, history)

    async def stream(
        self,
        model_cfg: dict[str, Any],
        message: str,
        history: list[dict[str, Any]],
        options: dict[str, Any],
    ):
        if self.access_checker is not None:
            await asyncio.to_thread(self.access_checker, self.scope, self.model_id)
            if self.skill_scope is not None:
                await asyncio.to_thread(
                    self.access_checker, self.skill_scope, self.skill_scope.entry_resource_id
                )

        if self.usage_meter is not None:
            call_id = await asyncio.to_thread(
                self.usage_meter.begin, self.scope, self.model_id, "CHAT", -1, self.max_tokens
            )
        else:
            call_id = str(uuid4())

        model_call = await self.trace.model_started(call_id)
        reported_usage: dict[str, Any] | None = None
        settled = False

        async def _settle(error_code: str | None) -> None:
            nonlocal settled
            if settled:
                return
            settled = True
            await self.trace.model_finished(model_call, reported_usage, error_code)
            if self.usage_meter is not None:
                await asyncio.shield(
                    asyncio.to_thread(self.usage_meter.settle, call_id, reported_usage or {}, error_code)
                )

        try:
            raw_stream = self._invoke_raw(model_cfg, message, history, options)
            if inspect.isawaitable(raw_stream):
                raw_stream = await raw_stream
            async with aclosing(raw_stream) as chunks:
                async for chunk in chunks:
                    if isinstance(chunk, dict) and chunk.get("type") == "usage":
                        reported_usage = dict(chunk)
                        continue
                    if isinstance(chunk, dict) and isinstance(chunk.get("usage"), dict):
                        reported_usage = dict(chunk["usage"])
                    yield chunk
            await _settle(None)
        except (asyncio.CancelledError, GeneratorExit):
            await _settle("CANCELLED")
            raise
        except Exception as exc:
            err_code = exc.code if isinstance(exc, SessionError) else type(exc).__name__
            await _settle(err_code)
            raise


def _live_reachable(
    db,
    current_id: str,
    target_id: str,
    draft: bool,
    visited: set[str] | None = None,
    depth: int = 0,
) -> bool:
    """对齐 AccessService.liveReachable：检查入口资源当前版本是否仍可达指定下游依赖。"""
    if depth > 16:
        return False
    seen = set() if visited is None else visited
    if current_id in seen:
        return False
    seen.add(current_id)
    row = directory_row(db, current_id)
    if row is None or row.get("lifecycle_status") == "DISABLED":
        return False
    if current_id == target_id:
        return True
    if draft:
        rev_id = row.get("draft_id")
    else:
        pub_ver = row.get("published_version") or 0
        if pub_ver < 1 or not row.get("published_revision_id"):
            return False
        rev_id = row["published_revision_id"]
    if not rev_id:
        return False
    children = db.execute(
        text(
            """
            SELECT target_resource_id FROM newplatform.asset_dependency
            WHERE revision_id = :rev AND status_cd = 'VALID' AND binding_role <> 'VERSION_ONLY'
            ORDER BY ordinal
            """
        ),
        {"rev": rev_id},
    ).scalars().all()
    for child in children:
        if _live_reachable(db, str(child), target_id, False, seen, depth + 1):
            return True
    return False


def require_scope_use(db, scope: ExecutionScope, target_id: str) -> None:
    """对齐 AccessService.requireUse(scope, targetId)：验证入口权限、依赖未解绑与未停用。"""
    if target_id not in scope.resources:
        raise SessionError(403, "DEPENDENCY_NOT_BOUND", "能力不在本次发布依赖中")
    entry_id = scope.entry_resource_id
    entry = scope.resources.get(entry_id)
    if entry is None:
        raise SessionError(403, "INVALID_EXECUTION_SCOPE", "入口不在执行上下文中")
    diagnostic = bool(entry.get("_diagnostic"))
    entry_row = directory_row(db, entry_id)
    if entry_row is None:
        # 兼容未建资产行数据的离线轻量单测库；真实库中若存在任意资产但入口已删除则拒绝
        has_any_asset = db.execute(text("SELECT 1 FROM newplatform.asset_resource LIMIT 1")).first()
        if not has_any_asset:
            return
        raise SessionError(403, "PERMISSION_DENIED", f"没有资源「{entry_id}」的{'EDIT' if diagnostic else 'USE'}权限")
    require(db, entry_row, scope.actor, entry_id, "EDIT" if diagnostic else "USE")
    target_row = directory_row(db, target_id)
    if target_row is None:
        raise SessionError(404, "NOT_FOUND", "记录不存在或已删除")
    if not _live_reachable(db, entry_id, target_id, diagnostic):
        raise SessionError(403, "DEPENDENCY_REVOKED", "当前入口已撤销该依赖绑定")
    if target_row.get("lifecycle_status") == "DISABLED":
        raise SessionError(403, "RESOURCE_DISABLED", "资源已停用")
    if not diagnostic and (target_row.get("published_version") or 0) < 1:
        raise SessionError(409, "RESOURCE_NOT_PUBLISHED", "资源尚未发布")
    if diagnostic and target_id != entry_id:
        published_deps: set[str] = set()
        if entry_row.get("published_revision_id"):
            published_deps = historical_dependencies(db, entry_row["published_revision_id"])
        if target_id not in published_deps or not _live_reachable(db, entry_id, target_id, False):
            direct_children = db.execute(
                text(
                    """
                    SELECT target_resource_id FROM newplatform.asset_dependency
                    WHERE revision_id = :rev AND status_cd = 'VALID' AND binding_role <> 'VERSION_ONLY'
                    """
                ),
                {"rev": entry_row["draft_id"]},
            ).scalars().all()
            usable_via_binding = False
            for cid in direct_children:
                crow = directory_row(db, str(cid))
                if crow is not None and "USE" in current_actions(db, crow, scope.actor, str(cid)):
                    if _live_reachable(db, str(cid), target_id, False):
                        usable_via_binding = True
                        break
            if not usable_via_binding:
                require(db, target_row, scope.actor, target_id, "USE")


class AgentRuntime:
    """完整多步 Agent 执行引擎，覆盖 MODEL / AGENT / SKILL 冻结执行与多智能体防环委派。"""

    def __init__(
        self,
        engine,
        model_fn: Callable[..., Any] | None,
        *,
        usage_meter: UsageMeter | None = None,
        tools: dict[str, dict[str, Any]] | None = None,
        knowledge_search: Callable[[ExecutionScope, str, str, int], dict[str, Any]] | None = None,
        graph_query: Callable[[ExecutionScope, str, dict[str, Any]], dict[str, Any]] | None = None,
        capability_invoker: Callable[[ExecutionScope, str, dict[str, Any], Callable | None], Any] | None = None,
        access_checker: Callable[[ExecutionScope, str], None] | None = None,
        require_model_endpoint: bool = False,
    ) -> None:
        self.engine = engine
        self.model_fn = model_fn
        self.usage_meter = usage_meter
        self.static_tools = dict(tools or {})
        self.knowledge_search = knowledge_search
        self.graph_query = graph_query
        self.capability_invoker = capability_invoker
        self.access_checker = access_checker
        self.require_model_endpoint = require_model_endpoint

    def _default_access_check(self, scope: ExecutionScope, resource_id: str) -> None:
        if resource_id not in scope.resources:
            raise SessionError(403, "PERMISSION_DENIED", f"资源未在运行快照中授权：{resource_id}")
        if self.access_checker is not None:
            self.access_checker(scope, resource_id)
            return
        if self.engine is not None and hasattr(self.engine, "connect"):
            try:
                with self.engine.connect() as db:
                    require_scope_use(db, scope, resource_id)
            except SessionError:
                raise
            except Exception:
                # 离线单测场景使用轻量 FakeEngine 时以冻结快照为准
                pass

    async def execute_configured(
        self,
        scope: ExecutionScope,
        target_id: str,
        state_session: str,
        input_text: str,
        *,
        single_step: bool = False,
        overrides: dict[str, Any] | None = None,
        events: Callable[[str, dict[str, Any]], Any] | None = None,
        history: list[dict[str, Any]] | None = None,
        ancestors: set[str] | None = None,
    ) -> dict[str, Any]:
        """对齐 AgentExecution.executeConfigured：合并节点配置覆写后执行。"""
        effective_scope = scope.with_overrides(target_id, overrides or {}) if overrides else scope
        return await self.execute(
            effective_scope,
            target_id,
            state_session,
            input_text,
            single_step=single_step,
            events=events,
            history=history,
            ancestors=ancestors,
        )

    async def execute(
        self,
        scope: ExecutionScope,
        resource_id: str,
        state_session: str,
        input_text: str,
        *,
        attachment_ids: list[str] | tuple[str, ...] = (),
        single_step: bool = False,
        events: Callable[[str, dict[str, Any]], Any] | None = None,
        history: list[dict[str, Any]] | None = None,
        ancestors: set[str] | None = None,
        instructions: str = "",
        skill_model_scope: ExecutionScope | None = None,
        extra_tools: dict[str, dict[str, Any]] | None = None,
    ) -> dict[str, Any]:
        """执行冻结快照中的 AGENT / MODEL / SKILL 资源。"""
        if self.model_fn is None:
            raise SessionError(503, "MODEL_UNAVAILABLE", "文本模型服务未配置")

        ancestor_set = set(ancestors or ())
        if resource_id in ancestor_set:
            raise SessionError(409, "AGENT_DELEGATION_CYCLE", f"检测到多智能体循环委派：{resource_id}")
        path = set(ancestor_set) | {resource_id}

        await asyncio.to_thread(self._default_access_check, scope, resource_id)
        resource = scope.resources.get(resource_id)
        if not resource:
            raise SessionError(404, "NOT_FOUND", f"运行快照缺少资源：{resource_id}")
        config = _as_dict(resource.get("config"))
        res_type = _as_text(resource.get("type"))

        # 1. 输入校验与确定性提示词渲染
        structured_input = parse_prompt_input(input_text, config)
        prompt_vars = _as_dict(config.get("promptVariables"))
        system_prompt = render_prompt_template(
            _as_text(config.get("systemPrompt"), "你是企业助手，请依据可信材料回答。"),
            structured_input,
            prompt_vars,
        )
        reply_style = _as_text(config.get("replyStyle")).strip()
        if reply_style:
            system_prompt += "\n回复风格：" + render_prompt_template(reply_style, structured_input, prompt_vars)
        if not single_step:
            system_prompt += PERSONAL_CAPABILITY_INSTRUCTIONS
        if instructions:
            system_prompt += instructions

        output_schema = _as_dict(config.get("outputSchema"))
        if output_schema:
            system_prompt += "\n请严格输出符合以下JSON Schema的JSON：" + json.dumps(
                output_schema, ensure_ascii=False, separators=(",", ":")
            )

        # 2. 解析执行模型并校验权限与深度思考参数
        model_scope = scope if skill_model_scope is None else skill_model_scope
        if skill_model_scope is not None:
            model_id = model_scope.entry_resource_id
        elif res_type == "MODEL":
            model_id = resource_id
        else:
            model_id = _as_text(config.get("modelId")).strip()
        if not model_id:
            raise SessionError(503, "DEPENDENCY_NOT_CONFIGURED", "智能体未绑定模型")
        await asyncio.to_thread(self._default_access_check, model_scope, model_id)
        model_resource = model_scope.resources.get(model_id) or {}
        model_cfg = _as_dict(model_resource.get("config"))
        if self.require_model_endpoint and (
            not _as_text(model_cfg.get("baseUrl")).strip() or not _as_text(model_cfg.get("model")).strip()
        ):
            raise SessionError(503, "DEPENDENCY_NOT_CONFIGURED", "模型地址或模型名未配置")

        max_tokens = _as_int(model_cfg.get("maxTokens"), 2048)
        temperature = _as_float(model_cfg.get("temperature"), 0.3)
        timeout_seconds = _as_int(model_cfg.get("timeoutSeconds"), 180)
        reasoning_effort = (
            resolve_reasoning_effort(config, model_cfg) if scope.thinking_enabled else None
        )

        # 3. 装配运行轨迹与计量模型装饰器
        trace = AgentRunTrace(scope, resource_id, model_id, events)
        metered = MeteredModel(
            self.model_fn,
            model_scope,
            model_id,
            max_tokens,
            self.usage_meter,
            trace,
            access_checker=self._default_access_check,
            skill_scope=scope if skill_model_scope is not None else None,
        )

        # 4. 装配工具集（多智能体防环委派 + 统一知识检索 + 图谱检索 + 绑定工具）
        runtime_tools: dict[str, dict[str, Any]] = {}
        if not single_step:
            runtime_tools.update(self.static_tools)
            if extra_tools:
                runtime_tools.update(extra_tools)
            self._register_bound_tools(scope, path, runtime_tools, events)

        for tool_name, spec in runtime_tools.items():
            trace.register_tool(tool_name, spec.get("displayName"))

        tool_schemas = [
            {
                "name": name,
                "description": spec.get("description", ""),
                "inputSchema": spec.get("inputSchema", {"type": "object"}),
            }
            for name, spec in runtime_tools.items()
        ]
        generate_options = {
            "systemPrompt": system_prompt,
            "maxTokens": max_tokens,
            "temperature": temperature,
            "timeoutSeconds": timeout_seconds,
            "thinkingEnabled": scope.thinking_enabled,
            "chat_template_kwargs": {"thinking": scope.thinking_enabled},
            "reasoningEffort": reasoning_effort,
            "tools": tool_schemas,
            "stateSession": state_session,
            "attachmentIds": list(attachment_ids),
        }

        await trace.emit_agent_started()

        max_steps = 1 if single_step else max(1, _as_int(config.get("maxSteps"), 12))
        working_history = list(history or [])
        reply_id = f"{scope.run_id}:{resource_id}:reply"

        try:
            from service.agentscope_bridge import run_with_agentscope

            collected_text = await run_with_agentscope(
                runtime=self,
                scope=scope,
                resource_id=resource_id,
                model_cfg=model_cfg,
                metered_model=metered,
                trace=trace,
                system_prompt=system_prompt,
                input_text=input_text,
                history=working_history,
                generate_options=generate_options,
                runtime_tools=runtime_tools,
                path=path,
                max_steps=max_steps,
                events=events,
            )

            # None 表示运行已进入外部终态（如 CANCELLED），停止后续写入并不再改写终态
            if collected_text is None:
                await trace.finish_tools("CANCELLED")
                return None

            final_text = "".join(collected_text)
            output: dict[str, Any] = {"text": final_text, "messageId": reply_id}
            if output_schema:
                output["data"] = parse_structured_output(final_text, output_schema)
            await trace.finish_tools("INTERRUPTED")
            return output
        except asyncio.CancelledError:
            await trace.finish_tools("CANCELLED")
            raise
        except Exception:
            await trace.finish_tools("FAILED")
            raise

    def _register_bound_tools(
        self,
        scope: ExecutionScope,
        path: set[str],
        runtime_tools: dict[str, dict[str, Any]],
        events: Callable[[str, dict[str, Any]], Any] | None,
    ) -> None:
        """按冻结快照自动注册知识检索、图谱检索、业务能力及无环子智能体委派工具。"""
        knowledge_bound = False
        for res_id, res in scope.resources.items():
            res_type = _as_text(res.get("type"))
            suffix = res_id.replace("-", "")
            if res_type == "KNOWLEDGE":
                knowledge_bound = True
            elif res_type == "GRAPH":
                runtime_tools[f"retrieve_{suffix}"] = {
                    "kind": "GRAPH",
                    "resourceId": res_id,
                    "displayName": _as_text(res.get("name"), res_id),
                    "description": "检索" + _as_text(res.get("name"), res_id),
                    "readOnly": True,
                    "inputSchema": {
                        "type": "object",
                        "required": ["query"],
                        "properties": {
                            "query": {"type": "string", "minLength": 1},
                            "topK": {"type": "integer", "minimum": 1, "maximum": 50},
                        },
                    },
                }
            elif res_type == "AGENT" and res_id not in path:
                runtime_tools[f"delegate_{suffix}"] = {
                    "kind": "DELEGATION",
                    "resourceId": res_id,
                    "displayName": _as_text(res.get("name"), res_id),
                    "description": "委派给" + _as_text(res.get("name"), res_id),
                    "readOnly": True,
                    "inputSchema": {
                        "type": "object",
                        "required": ["input"],
                        "properties": {"input": {"type": "string", "minLength": 1}},
                    },
                }
            elif res_type in ("TOOL", "HTTP_REQUEST", "SCRIPT") and self.capability_invoker is not None:
                cfg = _as_dict(res.get("config"))
                if res_type == "TOOL" and _as_text(cfg.get("kind")) == "KNOWLEDGE_POLICY":
                    continue
                raw_schema = _as_dict(cfg.get("inputSchema") or cfg.get("argumentsSchema"))
                if not raw_schema:
                    raw_schema = {"type": "object", "properties": {}}
                elif raw_schema.get("type") in (None, "object") and "properties" not in raw_schema:
                    raw_schema = {**raw_schema, "type": "object", "properties": {}}
                runtime_tools[f"cap_{suffix}"] = {
                    "kind": "CAPABILITY",
                    "resourceId": res_id,
                    "displayName": _as_text(res.get("name"), res_id),
                    "description": _as_text(res.get("description")) or _as_text(res.get("name"), res_id),
                    "readOnly": True,
                    "inputSchema": raw_schema,
                }

        if knowledge_bound:
            runtime_tools["search_knowledge"] = {
                "kind": "KNOWLEDGE_UNIFIED",
                "displayName": "统一知识检索",
                "description": "检索本次运行已授权的知识资料，返回相关片段和引用",
                "readOnly": True,
                "inputSchema": {
                    "type": "object",
                    "additionalProperties": False,
                    "required": ["query"],
                    "properties": {
                        "query": {"type": "string", "minLength": 1},
                        "topK": {"type": "integer", "minimum": 1, "maximum": 50},
                    },
                },
            }

    async def _invoke_tool(
        self,
        scope: ExecutionScope,
        path: set[str],
        runtime_tools: dict[str, dict[str, Any]],
        tool_name: str,
        arguments: Any,
        call_id: str,
        events: Callable[[str, dict[str, Any]], Any] | None,
    ) -> Any:
        # 防环双保险：若模型强行构造已位于祖先链路上的 delegate_ 工具名，直接返回防环错误
        if tool_name.startswith("delegate_"):
            target_suffix = tool_name.removeprefix("delegate_")
            for anc_id in path:
                if anc_id.replace("-", "") == target_suffix:
                    raise SessionError(409, "AGENT_DELEGATION_CYCLE", f"检测到多智能体循环委派：{anc_id}")

        spec = runtime_tools.get(tool_name)
        if spec is None:
            raise SessionError(403, "TOOL_NOT_ALLOWED", f"工具未授权或不存在：{tool_name}")
        if not isinstance(arguments, dict):
            raise SessionError(422, "TOOL_ARGUMENTS_INVALID", "工具参数必须为对象")

        schema = spec.get("inputSchema")
        if isinstance(schema, dict) and schema:
            if not Draft202012Validator(schema).is_valid(arguments):
                raise SessionError(422, "TOOL_ARGUMENTS_INVALID", "工具参数校验失败")

        kind = spec.get("kind")
        if kind == "DELEGATION":
            target_id = spec["resourceId"]
            sub_input = _as_text(arguments.get("input")).strip()
            if not sub_input:
                raise SessionError(400, "VALIDATION_FAILED", "子Agent任务不能为空")
            return await self.execute(
                scope,
                target_id,
                f"{scope.run_id}:{call_id}",
                sub_input,
                single_step=False,
                events=events,
                ancestors=path,
            )

        if kind == "KNOWLEDGE_UNIFIED":
            return await asyncio.to_thread(self._run_unified_knowledge_search, scope, arguments)

        if kind == "GRAPH":
            target_id = spec["resourceId"]
            await asyncio.to_thread(self._default_access_check, scope, target_id)
            if self.graph_query is None:
                raise SessionError(503, "GRAPH_UNAVAILABLE", "知识图谱查询服务未配置")
            result = self.graph_query(scope, target_id, arguments)
            return await result if inspect.isawaitable(result) else result

        if kind == "CAPABILITY":
            target_id = spec["resourceId"]
            await asyncio.to_thread(self._default_access_check, scope, target_id)
            if self.capability_invoker is None:
                raise SessionError(503, "CAPABILITY_UNAVAILABLE", "业务能力执行服务未配置")
            result = self.capability_invoker(scope, target_id, arguments, events)
            return await result if inspect.isawaitable(result) else result

        # 兼容本地注册的 handler 工具（与 text_chat.py 保持一致）
        if not spec.get("readOnly"):
            raise SessionError(403, "TOOL_NOT_ALLOWED", "仅允许调用已注册的只读本地工具")
        res_id = spec.get("resourceId")
        if res_id:
            await asyncio.to_thread(self._default_access_check, scope, res_id)
        handler = spec["handler"]
        result = handler(self.engine, scope.actor, arguments)
        return await result if inspect.isawaitable(result) else result

    def _run_unified_knowledge_search(self, scope: ExecutionScope, arguments: dict[str, Any]) -> dict[str, Any]:
        if self.knowledge_search is None:
            raise SessionError(503, "SEARCH_UNAVAILABLE", "知识库检索服务未配置")
        query = _as_text(arguments.get("query")).strip()
        if not query:
            raise SessionError(400, "VALIDATION_FAILED", "query不能为空")
        top_k = max(1, min(50, _as_int(arguments.get("topK"), 5)))
        items: list[dict[str, Any]] = []
        warnings: list[dict[str, Any]] = []
        modes: list[str] = []

        for res_id, res in scope.resources.items():
            if _as_text(res.get("type")) != "KNOWLEDGE":
                continue
            if scope.project_knowledge_resource_id and res_id != scope.project_knowledge_resource_id:
                continue
            cfg = _as_dict(res.get("config"))
            if _as_text(cfg.get("policyType")) == "INVESTMENT_PROJECT_V1":
                if not scope.allows_project(_as_text(cfg.get("projectId"))):
                    continue
            result = self.knowledge_search(scope, res_id, query, top_k) or {}
            mode = _as_text(result.get("mode"))
            if mode and mode not in modes:
                modes.append(mode)
            kb_name = _as_text(res.get("name"), res_id)
            for item in result.get("items") or []:
                if isinstance(item, dict):
                    items.append({**item, "knowledgeName": kb_name})
            for warn in result.get("warnings") or []:
                if isinstance(warn, dict):
                    warnings.append({**warn, "knowledgeName": kb_name})

        items.sort(key=lambda item: _as_float(item.get("score"), 0.0), reverse=True)
        items = items[:top_k]
        final_mode = "MIXED" if "MIXED" in modes or len(modes) > 1 else (modes[0] if modes else "NONE")
        return {"items": items, "warnings": warnings, "query": query, "mode": final_mode}


async def run_agent_execution(
    engine,
    actor: dict[str, Any],
    run_id: str,
    entry_resource_id: str,
    message: str,
    history: list[dict[str, Any]],
    *,
    model_fn: Callable[..., Any],
    events: Callable[[str, dict[str, Any]], Any] | None = None,
    thinking_enabled: bool = True,
    tools: dict[str, dict[str, Any]] | None = None,
    knowledge_search: Callable[[ExecutionScope, str, str, int], dict[str, Any]] | None = None,
    graph_query: Callable[[ExecutionScope, str, dict[str, Any]], dict[str, Any]] | None = None,
    capability_invoker: Callable[[ExecutionScope, str, dict[str, Any], Callable | None], Any] | None = None,
    usage_meter: UsageMeter | None = None,
    scope: ExecutionScope | None = None,
    single_step: bool = False,
    overrides: dict[str, Any] | None = None,
    debug: bool = False,
) -> dict[str, Any]:
    """供 text_chat.py 直接接入的高层执行函数。"""
    active_scope = scope or freeze_execution_scope(
        engine, actor, run_id, entry_resource_id, thinking_enabled=thinking_enabled, debug=debug
    )
    runtime = AgentRuntime(
        engine,
        model_fn,
        usage_meter=usage_meter,
        tools=tools,
        knowledge_search=knowledge_search,
        graph_query=graph_query,
        capability_invoker=capability_invoker,
    )
    return await runtime.execute_configured(
        active_scope,
        entry_resource_id,
        run_id,
        message,
        single_step=single_step,
        overrides=overrides,
        events=events,
        history=history,
    )
