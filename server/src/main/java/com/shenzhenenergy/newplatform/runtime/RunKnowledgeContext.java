package com.shenzhenenergy.newplatform.runtime;

import com.shenzhenenergy.newplatform.core.ApiException;
import com.shenzhenenergy.newplatform.identity.KnowledgeAuthorization;
import com.shenzhenenergy.newplatform.knowledge.KnowledgePolicy;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 服务端 Run 知识上下文，随现有 result 列持久化，授权集合不对外返回。
 */
record RunKnowledgeContext(KnowledgeAuthorization authorization, String projectId, String resourceId) {
    static final String KEY = "_knowledgeContext";

    static RunKnowledgeContext select(KnowledgeAuthorization authorization,
                                      Map<String, Map<String, Object>> resources, String projectId) {
        if (projectId.isBlank()) return new RunKnowledgeContext(authorization, "", "");
        if (!authorization.allowsProject(projectId))
            throw new ApiException(403, "PROJECT_PERMISSION_DENIED", "当前用户没有该投资项目的知识检索权限");
        String selected = "";
        for (var entry : resources.entrySet()) {
            Map<String, Object> resource = entry.getValue();
            if (!"KNOWLEDGE".equals(UsageService.text(resource, "type"))) continue;
            Map<String, Object> config = AgentExecution.object(resource.get("config"));
            if (KnowledgePolicy.resolve(config) != KnowledgePolicy.INVESTMENT_PROJECT_V1
                    || !projectId.equals(UsageService.text(config, "projectId"))) continue;
            if (!selected.isBlank())
                throw new ApiException(409, "PROJECT_KNOWLEDGE_AMBIGUOUS", "本次运行未能确定唯一项目知识库");
            selected = entry.getKey();
        }
        if (selected.isBlank())
            throw new ApiException(403, "PROJECT_KNOWLEDGE_UNAVAILABLE", "本次运行没有可用的当前项目知识库");
        return new RunKnowledgeContext(authorization, projectId, selected);
    }

    static RunKnowledgeContext fromResult(Object result) {
        Map<String, Object> context = AgentExecution.object(AgentExecution.object(result).get(KEY));
        return new RunKnowledgeContext(KnowledgeAuthorization.from(context.get("authorization")),
                UsageService.text(context, "projectId"), UsageService.text(context, "resourceId"));
    }

    static Map<String, Object> publicResult(Object result) {
        Map<String, Object> visible = new LinkedHashMap<>(AgentExecution.object(result));
        visible.remove(KEY);
        return visible;
    }

    Map<String, Object> data() {
        return Map.of("authorization", authorization.data(), "projectId", projectId, "resourceId", resourceId);
    }
}
