package com.shenzhenenergy.newplatform.knowledge.migration;

import com.shenzhenenergy.newplatform.assets.ResourceService;
import com.shenzhenenergy.newplatform.capabilities.AttachmentModelConnections;
import com.shenzhenenergy.newplatform.core.ApiException;
import com.shenzhenenergy.newplatform.core.Values;
import com.shenzhenenergy.newplatform.identity.Actor;
import com.shenzhenenergy.newplatform.knowledge.KnowledgePolicy;
import com.shenzhenenergy.newplatform.runtime.SystemAttachmentSchedules;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Set;

/**
 * 将内置附件计划映射到已发布、当前可用的知识迁移资源。
 */
@Service
public class AttachmentAutomationResources {
    private final ResourceService resources;
    private final AttachmentModelConnections connections;
    private final String configuredPolicyResourceId;

    public AttachmentAutomationResources(ResourceService resources,
                                         AttachmentModelConnections connections,
                                         @Value("${platform.knowledge.attachment-automation.policy-resource-id:}") String policyResourceId) {
        this.resources = resources;
        this.connections = connections;
        this.configuredPolicyResourceId = policyResourceId;
    }

    public AttachmentMigrationService.Request request(Actor actor, SystemAttachmentSchedules task) {
        if (task == SystemAttachmentSchedules.INVESTMENT) {
            return withDefaults(actor, new AttachmentMigrationService.Request(Set.of("PROJECT", "GLOBAL"), null, null,
                    false, null, null, null, null, false, false));
        }
        if (task == SystemAttachmentSchedules.METAL) {
            return withDefaults(actor, new AttachmentMigrationService.Request(Set.of("MIMS"), null, null,
                    false, null, null, null, null, true, false));
        }
        throw new ApiException(400, "ATTACHMENT_SCHEDULE_UNSUPPORTED", "不支持的附件自动化任务");
    }

    /**
     * 显式迁移仅补空字段；已有模型和策略ID仍交给原迁移服务校验。
     */
    public AttachmentMigrationService.Request withDefaults(Actor actor, AttachmentMigrationService.Request request) {
        Set<String> kinds = request.kinds() == null ? Set.of("PROJECT", "GLOBAL", "MIMS") : request.kinds();
        if (kinds.isEmpty() || kinds.stream().anyMatch(kind -> kind == null || !Set.of("PROJECT", "GLOBAL", "MIMS").contains(kind)))
            throw new ApiException(400, "VALIDATION_FAILED", "kinds 仅支持 PROJECT、GLOBAL、MIMS");
        if (!actor.admin()) throw new ApiException(403, "PERMISSION_DENIED", "仅平台管理员可启动业务附件迁移");
        String policy = request.policyResourceId();
        if (kinds.contains("PROJECT") && blank(policy)) policy = policy(actor);
        String embedding = request.embeddingModelId();
        if (blank(embedding)) embedding = model(actor, AttachmentModelConnections.EMBEDDING_ID);
        String vision = request.visionModelId();
        if (kinds.contains("MIMS") && blank(vision)) vision = model(actor, AttachmentModelConnections.VISION_ID);
        return new AttachmentMigrationService.Request(request.kinds(), request.projectCodes(), request.limitPerKind(),
                request.reconcile(), policy, embedding, vision, request.mimsFrom(), request.incremental(), request.rebuild());
    }

    private String policy(Actor actor) {
        if (!blank(configuredPolicyResourceId)) {
            resources.requireKnowledgePolicy(actor, configuredPolicyResourceId.trim(), KnowledgePolicy.INVESTMENT_PROJECT_V1);
            return configuredPolicyResourceId.trim();
        }
        List<String> matches = resources.list(actor, "TOOL", "USE").stream()
                .filter(resource -> "PUBLISHED".equals(resource.get("status")))
                .filter(resource -> "KNOWLEDGE_POLICY".equals(resource.get("toolKind")))
                .filter(resource -> KnowledgePolicy.INVESTMENT_PROJECT_V1.name().equals(resource.get("policyType")))
                .map(resource -> Values.text(resource, "id")).filter(id -> !id.isBlank()).toList();
        String id = unique(matches, "ATTACHMENT_POLICY_RESOURCE");
        resources.requireKnowledgePolicy(actor, id, KnowledgePolicy.INVESTMENT_PROJECT_V1);
        return id;
    }

    private String model(Actor actor, String id) {
        return resources.ensureAttachmentModel(actor, id, connections.resourceConfig(id));
    }

    private String unique(List<String> matches, String type) {
        if (matches.isEmpty()) throw new ApiException(400, type + "_MISSING", "未找到唯一可用的附件自动化资源");
        if (matches.size() > 1)
            throw new ApiException(400, type + "_AMBIGUOUS", "存在多个可用的附件自动化资源，请配置固定资源ID");
        return matches.getFirst();
    }

    private boolean blank(String value) {
        return value == null || value.isBlank();
    }
}
