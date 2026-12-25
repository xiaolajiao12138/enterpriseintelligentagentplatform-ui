package com.shenzhenenergy.newplatform.runtime;

import com.shenzhenenergy.newplatform.core.ApiException;
import java.util.*;

public record CreationPlan(String resourceType, List<CreationPlan.Step> steps, List<String> missing, Map<String, String> sources) {
    public static final Set<String> TYPES = Set.of("AGENT", "TOOL", "KNOWLEDGE", "SKILL", "SCHEDULE", "HTTP_REQUEST");
    public record Step(String stepKey, String operationKind, String resourceType, Map<String, Object> payload, List<String> dependsOn) {}

    public static CreationPlan parse(Map<String, Object> value) {
        if (!Set.of("resourceType", "steps", "missing", "sources").containsAll(value.keySet())) throw invalid("提案含未声明字段");
        String type = UsageService.text(value, "resourceType");
        if (!TYPES.contains(type) || !(value.get("steps") instanceof List<?> entries) || entries.isEmpty()) throw invalid("提案需要合法类型和创建步骤");
        var steps = new ArrayList<Step>();
        var keys = new HashSet<String>();
        for (Object entry : entries) {
            var item = AgentExecution.object(entry);
            if (!Set.of("stepKey", "operationKind", "resourceType", "payload", "dependsOn").containsAll(item.keySet())) throw invalid("步骤含未声明字段");
            String key = UsageService.text(item, "stepKey"), operation = UsageService.text(item, "operationKind"), resource = UsageService.text(item, "resourceType");
            var dependencies = UsageService.strings(item.get("dependsOn"));
            if (!key.matches("[A-Za-z0-9_-]{1,120}") || keys.contains(key) || !keys.containsAll(dependencies) || !TYPES.contains(resource)) throw invalid("步骤标识或依赖顺序无效");
            if (!(item.get("payload") instanceof Map<?, ?>)) throw invalid("步骤需要结构化参数");
            if (!Set.of("CREATE_RESOURCE", "IMPORT_SKILL", "ATTACH_KNOWLEDGE", "SAVE_SCHEDULE").contains(operation)
                    || ("SAVE_SCHEDULE".equals(operation) != "SCHEDULE".equals(resource))
                    || ("IMPORT_SKILL".equals(operation) && !"SKILL".equals(resource))
                    || ("ATTACH_KNOWLEDGE".equals(operation) && !"KNOWLEDGE".equals(resource))) throw invalid("步骤操作与资源类型不匹配");
            keys.add(key);
            steps.add(new Step(key, operation, resource, new LinkedHashMap<>(AgentExecution.object(item.get("payload"))), dependencies));
        }
        var sources = new LinkedHashMap<String, String>();
        AgentExecution.object(value.get("sources")).forEach((key, source) -> sources.put(key, Objects.toString(source, "")));
        return new CreationPlan(type, List.copyOf(steps), UsageService.strings(value.get("missing")), sources);
    }

    public Map<String, Object> asMap() {
        return Map.of("resourceType", resourceType, "steps", steps.stream().map(step -> Map.of("stepKey", step.stepKey(), "operationKind", step.operationKind(),
                "resourceType", step.resourceType(), "payload", step.payload(), "dependsOn", step.dependsOn())).toList(), "missing", missing, "sources", sources);
    }
    private static ApiException invalid(String message) { return new ApiException(422, "CREATION_PLAN_INVALID", message); }
}
