package com.shenzhenenergy.newplatform.runtime;

import com.shenzhenenergy.newplatform.assets.ResourceService;
import com.shenzhenenergy.newplatform.capabilities.CapabilityService;
import com.shenzhenenergy.newplatform.core.ApiException;
import com.shenzhenenergy.newplatform.core.PageRequest;
import com.shenzhenenergy.newplatform.core.PageResult;
import com.shenzhenenergy.newplatform.identity.AccessService;
import com.shenzhenenergy.newplatform.identity.ExecutionScope;
import com.shenzhenenergy.newplatform.knowledge.KnowledgePolicy;
import com.shenzhenenergy.newplatform.knowledge.KnowledgePolicyService;
import com.shenzhenenergy.newplatform.knowledge.KnowledgeService;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolResultState;
import io.agentscope.core.tool.AgentTool;
import io.agentscope.core.tool.ToolCallParam;
import io.agentscope.core.util.JsonUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeoutException;
import java.util.function.BiConsumer;

/**
 * 默认聊天按需发现和使用当前用户的发布资源。
 */
@Service
final class DefaultChatResources {
    static final String LOOKUP = "lookup_chat_resources";
    static final String INVOKE = "invoke_chat_resource";
    private static final Logger LOG = LoggerFactory.getLogger(DefaultChatResources.class);
    private static final int PAGE_SIZE = 20;
    private static final List<String> ALLOWED_TYPES = List.of("AGENT", "TOOL", "SCRIPT", "MCP", "KNOWLEDGE", "GRAPH", "SKILL");
    private static final Map<String, Object> RESOURCE_ID = Map.of(
            "type", "string", "minLength", 1, "maxLength", 160,
            "description", "原样使用本轮 lookup_chat_resources 返回的完整 resourceId");
    private static final Map<String, Object> LOOKUP_SCHEMA = Map.of(
            "type", "object", "additionalProperties", false, "properties", Map.of(
                    "type", Map.of("type", "string", "enum", ALLOWED_TYPES),
                    "query", Map.of("type", "string", "maxLength", 160, "description", "输入资源名称或关键词"),
                    "page", Map.of("type", "integer", "minimum", 1, "maximum", Integer.MAX_VALUE / PAGE_SIZE),
                    "resourceId", RESOURCE_ID));
    private static final Map<String, Object> INVOKE_SCHEMA = Map.of(
            "type", "object", "additionalProperties", false, "required", List.of("resourceId"), "properties", Map.of(
                    "resourceId", RESOURCE_ID,
                    "input", Map.of("type", "string", "description", "任务文本。按输入 Schema 执行时传入序列化后的 JSON。"),
                    "arguments", Map.of("type", "object", "description", "业务工具、脚本、MCP、知识库或图谱的参数。"),
                    "toolName", Map.of("type", "string", "description", "调用 MCP 时填写已发布且允许的工具名。")));

    private static final Map<String, Object> KNOWLEDGE_ARGUMENTS = Map.of(
            "type", "object", "required", List.of("query"), "properties", Map.of(
                    "query", Map.of("type", "string", "description", "要检索的问题或关键词"),
                    "topK", Map.of("type", "integer", "minimum", 1, "maximum", 50, "default", 5)));
    private static final Map<String, Object> GRAPH_ARGUMENTS = Map.of(
            "type", "object", "properties", Map.of(
                    "query", Map.of("type", "string", "description", "实体或关系的关键词"),
                    "startId", Map.of("type", "string", "description", "邻接或路径探索的起点实体ID"),
                    "endId", Map.of("type", "string", "description", "路径探索的终点实体ID"),
                    "maxDepth", Map.of("type", "integer", "minimum", 0, "maximum", 8, "default", 2),
                    "limit", Map.of("type", "integer", "minimum", 1, "maximum", 1000, "default", 200)));

    private final AccessService access;
    private final ResourceService resources;
    private final CapabilityService capabilities;
    private final KnowledgeService knowledge;
    private final KnowledgePolicyService policies;
    private final AgentExecution agents;

    DefaultChatResources(AccessService access, ResourceService resources, CapabilityService capabilities,
                         KnowledgeService knowledge, KnowledgePolicyService policies, AgentExecution agents) {
        this.access = access;
        this.resources = resources;
        this.capabilities = capabilities;
        this.knowledge = knowledge;
        this.policies = policies;
        this.agents = agents;
    }

    private static Map<String, Object> summary(Map<String, Object> source) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("resourceId", source.get("id"));
        for (String key : List.of("type", "name", "description", "publishedVersion", "toolKind")) {
            if (source.containsKey(key)) item.put(key, source.get(key));
        }
        return item;
    }

    private static ToolResultBlock result(Map<String, Object> value, ToolResultState state) {
        return ToolResultBlock.text(JsonUtils.getJsonCodec().toJson(value)).withState(state);
    }

    private static long elapsed(long start) {
        return (System.nanoTime() - start) / 1_000_000;
    }

    List<AgentTool> tools(ExecutionScope run, BiConsumer<String, Map<String, Object>> events) {
        return List.of(
                tool(run, LOOKUP, "按名称或关键词查找当前用户可使用的已发布资源。结果中的 resourceId 可用于查详情和调用。",
                        LOOKUP_SCHEMA, true, (current, call) -> Mono.just(lookup(current, call.getInput()))),
                tool(run, INVOKE, "使用本轮查到的完整 resourceId 实际委派智能体、查询知识或图谱、调用工具、脚本、MCP 和 Skill。",
                        INVOKE_SCHEMA, false, (current, call) -> invoke(current, call, events)));
    }

    private Map<String, Object> lookup(ExecutionScope run, Map<String, Object> input) {
        String id = UsageService.text(input, "resourceId");
        if (!id.isBlank()) {
            ExecutionScope target = callableScope(run, id);
            Map<String, Object> snapshot = target.resources().get(id);
            Map<String, Object> config = AgentExecution.object(snapshot.get("config"));
            Map<String, Object> detail = summary(snapshot);
            switch (UsageService.text(snapshot, "type")) {
                case "AGENT" -> detail.put("inputSchema", AgentExecution.object(config.get("inputSchema")));
                case "TOOL", "SCRIPT", "MCP" -> detail.put("tools", capabilities.invocationParameters(target, id));
                case "KNOWLEDGE" -> detail.put("argumentsSchema", KNOWLEDGE_ARGUMENTS);
                case "GRAPH" -> detail.put("argumentsSchema", GRAPH_ARGUMENTS);
                default -> {
                }
            }
            return detail;
        }
        String type = UsageService.text(input, "type");
        String query = UsageService.text(input, "query");
        int page = (int) UsageService.num(input, "page", 1);
        var request = new ResourceService.CatalogRequest(type, "USE", null, query, "PUBLISHED",
                null, null, null, null, null, null, null, null, null, null, null);
        var result = (PageResult<?>) resources.list(run.actor(), request, new PageRequest(page, PAGE_SIZE),
                ALLOWED_TYPES, KnowledgePolicy.RESOURCE_KIND);
        var items = result.items().stream().map(AgentExecution::object)
                .filter(item -> UsageService.strings(item.get("actions")).contains("USE"))
                .map(DefaultChatResources::summary).toList();
        return Map.of("items", items, "total", result.total(), "page", result.page(), "totalPages", result.totalPages());
    }

    private ExecutionScope callableScope(ExecutionScope run, String id) {
        ExecutionScope target = access.scope(run.actor(), run.runId(), id);
        Map<String, Object> resource = target.resources().get(id);
        String type = UsageService.text(resource, "type");
        if (!ALLOWED_TYPES.contains(type)) {
            throw new ApiException(422, "RESOURCE_NOT_CALLABLE", "该资源类型不供默认 Agent 查询或调用");
        }
        if ("TOOL".equals(type) && KnowledgePolicy.RESOURCE_KIND.equals(AgentExecution.object(resource.get("config")).get("kind"))) {
            throw new ApiException(422, "POLICY_RESOURCE_ONLY", "知识权限策略只能用于知识库绑定");
        }
        return target;
    }

    private Mono<Map<String, Object>> invoke(ExecutionScope run, ToolCallParam call,
                                             BiConsumer<String, Map<String, Object>> events) {
        Map<String, Object> input = call.getInput();
        String id = UsageService.text(input, "resourceId");
        ExecutionScope snapshot = callableScope(run, id);
        String type = UsageService.text(snapshot.resources().get(id), "type");
        Map<String, Object> arguments = AgentExecution.object(input.get("arguments"));
        String task = UsageService.text(input, "input");

        ExecutionScope target = new ExecutionScope(run.actor(), run.runId(), id, snapshot.resources(),
                policies.forRun(run.actor(), snapshot.resources()), "", run.thinkingEnabled());
        return switch (type) {
            case "AGENT", "SKILL" ->
                    agents.executeChatResource(run, target, task, call.getToolUseBlock().getId(), events);
            case "TOOL", "SCRIPT" -> Mono.just(capabilities.invoke(target, id, arguments, events));
            case "MCP" -> Mono.just(capabilities.invoke(target, id,
                    Map.of("toolName", UsageService.text(input, "toolName"), "arguments", arguments), events));
            case "KNOWLEDGE" -> Mono.just(knowledge.search(target, id, UsageService.text(arguments, "query"),
                    (int) UsageService.num(arguments, "topK", 5)));
            case "GRAPH" -> Mono.just(knowledge.graphQuery(target, id, arguments));
            default -> Mono.error(new ApiException(422, "RESOURCE_NOT_CALLABLE", "默认聊天不能直接调用该类型的资源"));
        };
    }

    private AgentTool tool(ExecutionScope run, String name, String description, Map<String, Object> schema,
                           boolean readOnly, ResourceCall work) {
        return new AgentTool() {
            @Override
            public String getName() {
                return name;
            }

            @Override
            public String getDescription() {
                return description;
            }

            @Override
            public Map<String, Object> getParameters() {
                return schema;
            }

            @Override
            public boolean isReadOnly() {
                return readOnly;
            }

            @Override
            public Mono<ToolResultBlock> callAsync(ToolCallParam call) {
                return Mono.defer(() -> {
                    long started = System.nanoTime();
                    String callId = call.getToolUseBlock().getId();
                    String logCallId = callId.replaceAll("[\\p{Cntrl}]", "");
                    Map<String, Object> input = call.getInput();
                    return Mono.defer(() -> {
                        RuntimeSchema.validate(input, schema, "input");
                        ExecutionScope current = access.currentScope(run);
                        access.requireUse(current, current.entryResourceId());
                        return work.apply(current, call);
                    }).map(result -> {
                        LOG.info("default_chat_resource tool={} status=SUCCEEDED runId={} requestId={} callId={} elapsedMs={}",
                                name, run.runId(), run.actor().requestId(), logCallId, elapsed(started));
                        return result(result, ToolResultState.SUCCESS);
                    }).onErrorResume(Exception.class, error -> {
                        String code = error instanceof ApiException api ? api.code()
                                : error instanceof TimeoutException ? "RESOURCE_CALL_TIMEOUT" : "RESOURCE_CALL_FAILED";
                        LOG.warn("default_chat_resource tool={} status=FAILED runId={} requestId={} callId={} errorCode={} errorType={} elapsedMs={}",
                                name, run.runId(), run.actor().requestId(), logCallId, code, error.getClass().getSimpleName(), elapsed(started));
                        String message = switch (code) {
                            case "VALIDATION_FAILED", "CAPABILITY_NOT_SUPPORTED", "RESOURCE_NOT_CALLABLE",
                                 "POLICY_RESOURCE_ONLY" -> error.getMessage();
                            case "PERMISSION_DENIED" ->
                                    "无法使用该资源 ID。按资源名称重新查询，只在查到其他 resourceId 时重试。";
                            case "CONTENT_NOT_FOUND" -> "已发布资源缺少正文，请资源维护者恢复正文。";
                            case "RESOURCE_NOT_PUBLISHED" -> "资源或其依赖尚未发布。";
                            case "RESOURCE_DISABLED", "DEPENDENCY_UNAVAILABLE" -> "资源或其发布依赖已停用或不存在。";
                            case "RESOURCE_CALL_TIMEOUT", "TIMEOUT" -> "资源调用超时。";
                            default -> "资源操作失败，请按错误码排查。";
                        };
                        return Mono.just(result(Map.of("code", code, "message", message), ToolResultState.ERROR));
                    }).map(result -> result.withIdAndName(callId, name));
                }).subscribeOn(Schedulers.boundedElastic());
            }
        };
    }

    @FunctionalInterface
    private interface ResourceCall {
        Mono<Map<String, Object>> apply(ExecutionScope run, ToolCallParam call);
    }
}
