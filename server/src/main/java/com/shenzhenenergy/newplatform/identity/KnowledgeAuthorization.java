package com.shenzhenenergy.newplatform.identity;

import com.shenzhenenergy.newplatform.core.Values;

import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 本次 Run 对项目知识库的授权快照；外部权限响应只在适配器边界解析，运行记录只保存类型化项目编号。
 */
public record KnowledgeAuthorization(boolean investmentProjectPolicy, Set<String> allowedProjectIds,
                                     Instant evaluatedAt) {
    public KnowledgeAuthorization {
        allowedProjectIds = Set.copyOf(allowedProjectIds == null ? Set.of() : allowedProjectIds);
        if (evaluatedAt == null) throw new IllegalArgumentException("evaluatedAt不能为空");
    }

    public static KnowledgeAuthorization none() {
        return new KnowledgeAuthorization(false, Set.of(), Instant.EPOCH);
    }

    public boolean allowsProject(String projectId) {
        return investmentProjectPolicy && projectId != null && allowedProjectIds.contains(projectId);
    }

    /**
     * 仅用于运行记录持久化；不写入上游响应、凭证或完整权限对象。
     */
    public Map<String, Object> data() {
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("investmentProjectPolicy", investmentProjectPolicy);
        value.put("allowedProjectIds", List.copyOf(allowedProjectIds));
        value.put("evaluatedAt", evaluatedAt.toString());
        return value;
    }

    /**
     * 从内部运行记录恢复；缺失或损坏的旧记录按无项目授权处理，不能扩大权限。
     */
    public static KnowledgeAuthorization from(Object value) {
        if (!(value instanceof Map<?, ?> map)) return none();
        Map<String, Object> normalized = new LinkedHashMap<>();
        map.forEach((key, item) -> normalized.put(String.valueOf(key), item));
        boolean projectPolicy = Values.bool(normalized, "investmentProjectPolicy", false);
        Set<String> projects = new LinkedHashSet<>();
        for (String projectId : Values.strings(normalized, "allowedProjectIds")) {
            if (!projectId.isBlank()) projects.add(projectId);
        }
        String evaluated = Values.text(normalized, "evaluatedAt");
        Instant at;
        try {
            at = evaluated.isBlank() ? Instant.EPOCH : Instant.parse(evaluated);
        } catch (DateTimeParseException error) {
            return none();
        }
        return new KnowledgeAuthorization(projectPolicy, projects, at);
    }
}
