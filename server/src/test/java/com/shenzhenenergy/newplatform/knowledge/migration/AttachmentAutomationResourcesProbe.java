package com.shenzhenenergy.newplatform.knowledge.migration;

import com.shenzhenenergy.newplatform.assets.ResourceService;
import com.shenzhenenergy.newplatform.capabilities.AttachmentModelConnections;
import com.shenzhenenergy.newplatform.core.ApiException;
import com.shenzhenenergy.newplatform.identity.Actor;
import com.shenzhenenergy.newplatform.knowledge.KnowledgePolicy;
import com.shenzhenenergy.newplatform.runtime.SystemAttachmentSchedules;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * YAML仅提供专用模型，目录只用于既有投资策略；不连接数据库或外部模型。
 */
public final class AttachmentAutomationResourcesProbe {
    private static final Actor ACTOR = new Actor("admin", "管理员", List.of(), List.of(), List.of(), true, Map.of(), "", "");
    private static int checks;

    public static void main(String[] args) {
        fixedResourcesAndTaskBoundaries();
        policyResolution();
        missingYamlDoesNotSelectOrdinaryModels();
        explicitMigrationDefaults();
        invalidKindsBeforeRegistration();
        keyRotationKeepsResourceConfig();
        System.out.println("ATTACHMENT_AUTOMATION_RESOURCES_PASSED checks=" + checks);
    }

    private static void fixedResourcesAndTaskBoundaries() {
        var catalog = new Catalog(List.of(policy("policy")));
        var service = service(catalog, connections("fixture-key", ""), "");
        var investment = service.request(ACTOR, SystemAttachmentSchedules.INVESTMENT);
        equal(AttachmentModelConnections.EMBEDDING_ID, investment.embeddingModelId(), "投资固定嵌入模型");
        equal("policy", investment.policyResourceId(), "唯一既有投资策略");
        equal(null, investment.visionModelId(), "投资不需要视觉");
        equal(false, investment.reconcile(), "投资关闭reconcile");
        equal(false, investment.rebuild(), "投资关闭自动重建");
        equal(null, investment.limitPerKind(), "投资不限额");
        equal(List.of(AttachmentModelConnections.EMBEDDING_ID), catalog.ensured, "不完整视觉配置不影响投资");
        equal(List.of("TOOL:USE"), catalog.listed, "不检索普通模型目录");
        var metalCatalog = new Catalog(List.of());
        var metal = service(metalCatalog, connections("fixture-key", "vision-model"), "")
                .request(ACTOR, SystemAttachmentSchedules.METAL);
        equal(AttachmentModelConnections.VISION_ID, metal.visionModelId(), "金属固定视觉模型");
        equal(true, metal.incremental(), "金属启用增量");
        equal(false, metal.rebuild(), "金属关闭自动重建");
        equal(null, metal.policyResourceId(), "金属不解析策略");
        equal(List.of(), metalCatalog.checkedPolicies, "金属不加载投资策略");
        equal(List.of(AttachmentModelConnections.EMBEDDING_ID, AttachmentModelConnections.VISION_ID), metalCatalog.ensured, "金属仅注册所需模型");
    }

    private static void policyResolution() {
        var selected = new Catalog(List.of(policy("p1"), policy("p2")));
        var request = service(selected, connections("", ""), " p2 ").request(ACTOR, SystemAttachmentSchedules.INVESTMENT);
        equal("p2", request.policyResourceId(), "策略ID覆盖唯一解析");
        code("ATTACHMENT_POLICY_RESOURCE_AMBIGUOUS", () -> service(selected, connections("", ""), "")
                .request(ACTOR, SystemAttachmentSchedules.INVESTMENT));
        var missing = new Catalog(List.of());
        code("ATTACHMENT_POLICY_RESOURCE_MISSING", () -> service(missing, connections("", ""), "")
                .request(ACTOR, SystemAttachmentSchedules.INVESTMENT));
        equal(List.of(), missing.ensured, "策略缺失时不注册模型");
    }

    private static void missingYamlDoesNotSelectOrdinaryModels() {
        var catalog = new Catalog(List.of(policy("policy"), Map.of("id", "ordinary-embedding", "type", "MODEL",
                "status", "PUBLISHED", "capabilities", List.of("EMBEDDING"))));
        var empty = new AttachmentModelConnections("", "", "", "", "", "", 16384);
        code("ATTACHMENT_EMBEDDING_CONFIG_MISSING", () -> service(catalog, empty, "").request(ACTOR, SystemAttachmentSchedules.INVESTMENT));
        equal(List.of("TOOL:USE"), catalog.listed, "无YAML时也不挑选普通模型");
        equal(List.of(), catalog.ensured, "连接缺失不创建资源");
    }

    private static void explicitMigrationDefaults() {
        var catalog = new Catalog(List.of(policy("policy")));
        var empty = new AttachmentModelConnections("", "", "", "", "", "", 16384);
        var explicit = new AttachmentMigrationService.Request(Set.of("PROJECT", "MIMS"), Set.of("project-a"), 2,
                true, "legacy-policy", "legacy-embedding", "legacy-vision", "2026-11-01 00:00:00", true, true);
        equal(explicit, service(catalog, empty, "").withDefaults(ACTOR, explicit), "完整显式旧请求不依赖YAML");
        equal(List.of(), catalog.ensured, "显式ID不注册模型");
        equal(List.of(), catalog.checkedPolicies, "显式策略留给迁移服务校验");
        var mixed = new AttachmentMigrationService.Request(Set.of("MIMS"), null, null, false, null,
                "legacy-embedding", null, null, true, false);
        var result = service(catalog, connections("", "vision-model"), "").withDefaults(ACTOR, mixed);
        equal("legacy-embedding", result.embeddingModelId(), "混合请求保留显式嵌入模型");
        equal(AttachmentModelConnections.VISION_ID, result.visionModelId(), "只补缺失视觉模型");
        equal(List.of(AttachmentModelConnections.VISION_ID), catalog.ensured, "混合请求仅注册缺项");
        var globalCatalog = new Catalog(List.of());
        var global = new AttachmentMigrationService.Request(Set.of("GLOBAL"), null, null, false, null, null, null, null, false, false);
        var globalResult = service(globalCatalog, connections("", ""), "").withDefaults(ACTOR, global);
        equal(null, globalResult.policyResourceId(), "仅GLOBAL无需项目策略");
        equal(List.of(), globalCatalog.checkedPolicies, "仅GLOBAL不查项目策略");
        var allCatalog = new Catalog(List.of(policy("all-policy")));
        var all = new AttachmentMigrationService.Request(null, null, null, false, null, null, null, null, false, false);
        var allResult = service(allCatalog, connections("", "vision-model"), "").withDefaults(ACTOR, all);
        equal(null, allResult.kinds(), "null kinds保留原全来源语义");
        equal("all-policy", allResult.policyResourceId(), "全来源默认选择既有策略");
    }

    private static void invalidKindsBeforeRegistration() {
        var catalog = new Catalog(List.of());
        var service = service(catalog, connections("", "vision-model"), "");
        for (var kinds : List.of(Set.<String>of(), Set.of("UNSUPPORTED"))) {
            var request = new AttachmentMigrationService.Request(kinds, null, null, false, null, null, null, null, false, false);
            code("VALIDATION_FAILED", () -> service.withDefaults(ACTOR, request));
        }
        equal(List.of(), catalog.ensured, "非法kinds不注册模型");
        equal(List.of(), catalog.listed, "非法kinds不查询资源");
        var ordinary = new Actor("ordinary", "普通用户", List.of(), List.of());
        code("PERMISSION_DENIED", () -> service.request(ordinary, SystemAttachmentSchedules.METAL));
        equal(List.of(), catalog.ensured, "非管理员不注册模型");
    }

    private static void keyRotationKeepsResourceConfig() {
        var first = connections("synthetic-first-key", "vision-model");
        var second = connections("synthetic-second-key", "vision-model");
        for (String id : List.of(AttachmentModelConnections.EMBEDDING_ID, AttachmentModelConnections.VISION_ID)) {
            equal(first.resourceConfig(id), second.resourceConfig(id), "仅轮换key不改变可持久化配置");
            equal(false, first.resourceConfig(id).toString().contains("synthetic-first-key"), "非秘密配置无明文key");
        }
    }

    private static AttachmentModelConnections connections(String key, String visionModel) {
        return new AttachmentModelConnections("https://embedding.invalid/v1/embeddings", "embedding-model", key,
                "https://vision.invalid/v1/chat/completions", visionModel, "", 16384);
    }

    private static AttachmentAutomationResources service(Catalog catalog, AttachmentModelConnections connections, String policy) {
        return new AttachmentAutomationResources(catalog, connections, policy);
    }

    private static Map<String, Object> policy(String id) {
        return Map.of("id", id, "type", "TOOL", "status", "PUBLISHED", "toolKind", "KNOWLEDGE_POLICY",
                "policyType", "INVESTMENT_PROJECT_V1");
    }

    private static void code(String expected, Runnable action) {
        try {
            action.run();
            throw new AssertionError("expected " + expected);
        } catch (ApiException error) {
            equal(expected, error.code(), "业务错误码");}
    }

    private static void equal(Object expected, Object actual, String label) {
        checks++;
        if (!java.util.Objects.equals(expected, actual))
            throw new AssertionError(label + " expected=" + expected + " actual=" + actual);}

    private static final class Catalog extends ResourceService {
        final List<Map<String, Object>> values;
        final List<String> listed = new ArrayList<>();
        final List<String> ensured = new ArrayList<>();
        final List<KnowledgePolicy> checkedPolicies = new ArrayList<>();

        Catalog(List<Map<String, Object>> values) {
            super(null, null, null, null, null, null, null, null);
            this.values = values;
        }

        public List<Map<String, Object>> list(Actor actor, String type, String action) {
            listed.add(type + ":" + action);
            return values.stream().filter(value -> type.equals(value.get("type"))).toList();
        }

        public String ensureAttachmentModel(Actor actor, String id, Map<String, Object> config) {
            ensured.add(id);
            return id;
        }

        public KnowledgePolicy requireKnowledgePolicy(Actor actor, String id, KnowledgePolicy expected){
            checkedPolicies.add(expected);
            if (values.stream().noneMatch(value -> id.equals(value.get("id")) && expected.name().equals(value.get("policyType"))))
                throw new ApiException(400, "VALIDATION_FAILED", "policy invalid");
            return expected;
        }
    }
}
