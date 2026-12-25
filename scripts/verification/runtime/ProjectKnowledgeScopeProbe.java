package com.shenzhenenergy.newplatform.runtime;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.shenzhenenergy.newplatform.core.ApiException;
import com.shenzhenenergy.newplatform.identity.AccessService;
import com.shenzhenenergy.newplatform.identity.Actor;
import com.shenzhenenergy.newplatform.identity.ExecutionScope;
import com.shenzhenenergy.newplatform.identity.IdentityService;
import com.shenzhenenergy.newplatform.identity.KnowledgeAuthorization;
import com.shenzhenenergy.newplatform.knowledge.KnowledgeService;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.tool.AgentTool;
import io.agentscope.core.tool.ToolCallParam;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/** 真实统一检索工具与上下文投影；仅知识检索协作者使用内存替身。 */
public final class ProjectKnowledgeScopeProbe {
    private static final Actor ACTOR = new Actor("fixture-user", "合成用户", List.of(), List.of());
    private static final ObjectMapper JSON = new ObjectMapper();
    private static int checks;

    public static void main(String[] args) throws Exception {
        var resources = new LinkedHashMap<String, Map<String, Object>>();
        resources.put("agent", Map.of("type", "AGENT", "config", Map.of()));
        resources.put("knowledge-a", knowledge("项目A", "A"));
        resources.put("knowledge-b", knowledge("项目B", "B"));
        resources.put("ordinary", knowledge("普通资料", ""));
        var authorization = new KnowledgeAuthorization(true, Set.of("A", "B", "C"), Instant.parse("2026-11-22T00:00:00Z"));
        var selected = RunKnowledgeContext.select(authorization, resources, "A");
        equal("knowledge-a", selected.resourceId(), "服务端从冻结依赖解析唯一库");
        equal(Set.of("agent", "knowledge-a", "knowledge-b", "ordinary"), resources.keySet(), "选择不改写冻结依赖");
        rejects("PROJECT_PERMISSION_DENIED", () -> RunKnowledgeContext.select(authorization, resources, "D"));
        rejects("PROJECT_KNOWLEDGE_UNAVAILABLE", () -> RunKnowledgeContext.select(authorization, resources, "C"));
        var duplicate = new LinkedHashMap<>(resources);
        duplicate.put("knowledge-a-copy", knowledge("项目A副本", "A"));
        rejects("PROJECT_KNOWLEDGE_AMBIGUOUS", () -> RunKnowledgeContext.select(authorization, duplicate, "A"));
        equal("", RunKnowledgeContext.select(authorization, resources, "").resourceId(), "未选项目保持原范围");

        // 模拟现有 result JSON 列的往返，不依赖不被 RuntimeData 持久化的顶层字段。
        var restored = RunKnowledgeContext.fromResult(JSON.readValue(JSON.writeValueAsString(Map.of(RunKnowledgeContext.KEY, selected.data())), Map.class));
        equal(selected, restored, "授权集合和项目选择持久化往返");
        equal(Map.of("text", "结果"), RunKnowledgeContext.publicResult(Map.of("text", "结果", RunKnowledgeContext.KEY, selected.data())), "公开结果隐藏完整授权集合");
        equal(KnowledgeAuthorization.none(), RunKnowledgeContext.fromResult(Map.of()).authorization(), "旧Run不凭空授予业务权限");

        try (var knowledge = new SearchSpy()) {
            var agent = new AgentExecution(null, null, knowledge, null, null, null, null, null, null, null, null);
            var scope = new ExecutionScope(ACTOR, "run", "agent", resources, restored.authorization(), restored.resourceId());
            var tool = searchTool(agent, scope);
            equal(Set.of("query", "topK"), AgentExecution.object(tool.getParameters().get("properties")).keySet(), "模型参数仍只有问题和数量");
            var result = search(tool, Map.of("query", "附件", "topK", 5));
            equal(List.of("knowledge-a"), knowledge.searched, "同时授权AB时选择A只调用A库");
            equal("项目A", AgentExecution.object(((List<?>) result.get("items")).getFirst()).get("knowledgeName"), "引用返回当前库名称");
            rejects("VALIDATION_FAILED", () -> search(tool, Map.of("query", "附件", "projectId", "B")));
            rejects("VALIDATION_FAILED", () -> search(tool, Map.of("query", "附件", "resourceId", "knowledge-b")));

            knowledge.searched.clear();
            search(searchTool(agent, new ExecutionScope(ACTOR, "run", "agent", resources, authorization)), Map.of("query", "附件"));
            equal(List.of("knowledge-a", "knowledge-b", "ordinary"), knowledge.searched, "无项目选择沿用已授权全部库");

            knowledge.searched.clear();
            search(searchTool(agent, new ExecutionScope(ACTOR, "run", "agent", resources,
                    new KnowledgeAuthorization(true, Set.of("A"), authorization.evaluatedAt()))), Map.of("query", "附件"));
            equal(List.of("knowledge-a", "ordinary"), knowledge.searched, "无项目选择仍排除业务未授权库");

            knowledge.searched.clear();
            search(searchTool(agent, new ExecutionScope(ACTOR, "run", "agent", resources)), Map.of("query", "附件"));
            equal(List.of("ordinary"), knowledge.searched, "普通资料不依赖投资授权");

            knowledge.searched.clear();knowledge.revoked = true;
            rejects("DEPENDENCY_REVOKED", () -> search(tool, Map.of("query", "附件")));
            equal(List.of("knowledge-a"), knowledge.searched, "当前库撤权失败不回退到其他库");

            var identity = new IdentityService(null, null, null, null, "simulated", "") {
                @Override public Actor current(Actor supplied) { return supplied.withRequest("refreshed"); }
            };
            var fresh = new AccessService(null, null, null, identity).currentScope(scope);
            equal("knowledge-a", fresh.projectKnowledgeResourceId(), "刷新身份保留固定项目库");
            equal(authorization, fresh.knowledgeAuthorization(), "刷新身份保留Run授权快照");
            equal(resources, fresh.resources(), "刷新身份保留冻结依赖");
        }
        System.out.println("PROJECT_KNOWLEDGE_SCOPE_PASSED checks=" + checks + " services=NOT_STARTED database=NOT_CONNECTED models=NOT_CALLED");
    }

    private static Map<String, Object> knowledge(String name, String projectId) {
        return Map.of("type", "KNOWLEDGE", "name", name, "config", projectId.isBlank() ? Map.of()
                : Map.of("policyType", "INVESTMENT_PROJECT_V1", "policyResourceId", "policy", "projectId", projectId));
    }

    private static AgentTool searchTool(AgentExecution agent, ExecutionScope scope) throws Exception {
        var constructor = Class.forName(AgentExecution.class.getName() + "$KnowledgeSearchTool")
                .getDeclaredConstructor(AgentExecution.class, ExecutionScope.class);
        constructor.setAccessible(true);
        return (AgentTool) constructor.newInstance(agent, scope);
    }

    private static Map<String, Object> search(AgentTool tool, Map<String, Object> input) throws Exception {
        var result = tool.callAsync(ToolCallParam.builder().input(input).build()).block(Duration.ofSeconds(5));
        return JSON.readValue(((TextBlock) Objects.requireNonNull(result).getOutput().getFirst()).getText(), Map.class);
    }

    private static void equal(Object expected, Object actual, String label) {
        if (!Objects.equals(expected, actual)) throw new AssertionError(label + " expected=" + expected + " actual=" + actual);
        checks++;System.out.println("PASS " + label);
    }

    private static void rejects(String code, Checked action) throws Exception {
        try { action.run(); } catch (ApiException error) { equal(code, error.code(), "拒绝路径 " + code); return; }
        throw new AssertionError("应拒绝 " + code);
    }

    @FunctionalInterface private interface Checked { void run() throws Exception; }

    private static final class SearchSpy extends KnowledgeService implements AutoCloseable {
        private final List<String> searched = new ArrayList<>();
        private boolean revoked;
        SearchSpy() { super(null, null, null, null, null, null, null, null, null, null, 1, 1, null, null); }
        @Override public Map<String, Object> search(ExecutionScope scope, String resourceId, String query, int topK) {
            searched.add(resourceId);
            if (revoked) throw new ApiException(403, "DEPENDENCY_REVOKED", "合成撤权");
            return Map.of("items", List.of(Map.of("id", resourceId, "text", "合成附件", "score", 1)), "mode", "KEYWORD");
        }
    }
}
