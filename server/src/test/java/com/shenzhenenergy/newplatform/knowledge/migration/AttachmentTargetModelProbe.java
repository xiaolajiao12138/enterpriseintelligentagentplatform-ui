package com.shenzhenenergy.newplatform.knowledge.migration;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.shenzhenenergy.newplatform.assets.ResourceService;
import com.shenzhenenergy.newplatform.core.ApiException;
import com.shenzhenenergy.newplatform.core.RecordDocument;
import com.shenzhenenergy.newplatform.core.Values;
import com.shenzhenenergy.newplatform.identity.AccessService;
import com.shenzhenenergy.newplatform.identity.Actor;
import com.shenzhenenergy.newplatform.identity.IdentityService;
import com.shenzhenenergy.newplatform.knowledge.InvestmentProjectAuthorizationClient;
import com.shenzhenenergy.newplatform.knowledge.KnowledgePolicy;
import com.shenzhenenergy.newplatform.knowledge.KnowledgeService;
import com.shenzhenenergy.newplatform.knowledge.ProjectAuthorization;
import com.shenzhenenergy.newplatform.persistence.assets.AssetData;
import com.shenzhenenergy.newplatform.persistence.knowledge.KnowledgeData;
import com.shenzhenenergy.newplatform.persistence.knowledge.KnowledgeMapper;
import com.shenzhenenergy.newplatform.persistence.knowledge.KnowledgeRows.DocumentRow;
import com.shenzhenenergy.newplatform.persistence.knowledge.KnowledgeRows.DocumentVersionRow;
import com.shenzhenenergy.newplatform.persistence.knowledge.KnowledgeRows.Query;
import com.shenzhenenergy.newplatform.persistence.knowledge.migration.AttachmentMapper;
import com.shenzhenenergy.newplatform.persistence.runtime.RuntimeData;
import com.shenzhenenergy.newplatform.persistence.runtime.RuntimeMapper;
import com.shenzhenenergy.newplatform.persistence.runtime.RuntimeRows.ScheduleTriggerRow;
import com.shenzhenenergy.newplatform.persistence.shared.PersistenceSupport;
import com.shenzhenenergy.newplatform.persistence.shared.TransactionMapper;
import com.shenzhenenergy.newplatform.runtime.InternalScheduleHttpClient;
import com.shenzhenenergy.newplatform.runtime.SystemAttachmentSchedules;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.AbstractPlatformTransactionManager;
import org.springframework.transaction.support.DefaultTransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;

import java.lang.reflect.Proxy;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;

/**
 * 当前迁移服务配合内存资源/台账；不访问数据库、业务源、文件或模型。
 */
public final class AttachmentTargetModelProbe {
    private static final String EMBEDDING = "system-attachment-embedding";
    private static final String VISION = "system-attachment-vision";
    private static final Actor ADMIN = new Actor("admin", "管理员", List.of(), List.of(), List.of(), true, Map.of(), "", "");
    private static int checks;

    public static void main(String[] args) {
        emptyAndUnchanged();
        embeddingRequiresFullRebuild();
        visionKeepsRegisteredDocuments();
        ownershipDraftAndLegacy();
        investmentExecutionIdentity();
        fullRebuildCoversPersistedDocuments();
        System.out.println("ATTACHMENT_TARGET_MODELS_PASSED checks=" + checks);
    }

    private static void emptyAndUnchanged() {
        Fixture fresh = new Fixture("MIMS");
        fresh.newTarget = true;
        fresh.pins.clear();
        equal(0, fresh.run(ADMIN, true, null, false, false, null).failures().size(), "新库正常创建并发布");
        equal(1, fresh.creates, "只登记一个新库");
        equal(1, fresh.publishes, "新库只发布一次");
        equal(2L, fresh.pins.get(EMBEDDING), "新库冻结Embedding");
        equal(2L, fresh.pins.get(VISION), "新库冻结视觉模型");
        Fixture empty = new Fixture("GLOBAL");
        empty.config.put("embeddingModelId", "legacy-embedding");
        empty.config.put("chunkSize", 768);
        var report = empty.run(ADMIN, true, null, false, false, null);
        equal(0, report.failures().size(), "空目标库可接管文件模型");
        equal(EMBEDDING, empty.config.get("embeddingModelId"), "切换目标Embedding ID");
        equal(2L, empty.pins.get(EMBEDDING), "冻结最新模型版本");
        equal(1, empty.updates, "仅更新一次配置");
        equal(1, empty.publishes, "仅发布一次目标库");
        equal(768, empty.config.get("chunkSize"), "切换模型保留其他配置");
        Fixture staleEmpty = new Fixture("GLOBAL");
        staleEmpty.pins.put(EMBEDDING, 1L);
        staleEmpty.run(ADMIN, true, null, false, false, null);
        equal(2L, staleEmpty.pins.get(EMBEDDING), "空库模型同ID新版本重新冻结");
        equal(0, staleEmpty.updates, "只落后版本无需保存相同配置");
        Fixture missingPin = new Fixture("GLOBAL");
        missingPin.pins.remove(EMBEDDING);
        missingPin.run(ADMIN, true, null, false, false, null);
        equal(2L, missingPin.pins.get(EMBEDDING), "旧空库缺少冻结版本也重新发布");
        Fixture unchanged = new Fixture("MIMS");
        unchanged.documents = 4;
        for (int i = 0; i < 10; i++) unchanged.sources.add(unchanged.source("s" + i));
        unchanged.run(ADMIN, true, null, false, false, null);
        unchanged.run(ADMIN, true, null, false, false, null);
        equal(0, unchanged.updates, "同库相同模型不更新");
        equal(0, unchanged.publishes, "同库相同模型不发版");
        equal(2, unchanged.modelReads.get(EMBEDDING), "每轮只校验一次共享Embedding");
        equal(2, unchanged.modelReads.get(VISION), "每轮只校验一次共享视觉模型");
        equal(0, unchanged.countQueries, "模型不变不查文档计数");
        equal(10, unchanged.downloads, "第二轮已登记件全部跳过");
    }

    private static void embeddingRequiresFullRebuild() {
        for (boolean scheduled : List.of(true, false)) {
            Fixture f = stale("GLOBAL");
            var report = f.run(ADMIN, scheduled, null, false, false, null);
            blocked(f, report, "Embedding冻结版本落后");
            equal(1L, f.pins.get(EMBEDDING), "阻断时保留旧冻结版本");
            equal(true, report.failures().stream().anyMatch(row -> row.get("message").contains("rebuild:true")), "给出显式修复参数");
        }
        Fixture oldId = stale("GLOBAL");
        oldId.config.put("embeddingModelId", "legacy-embedding");
        blocked(oldId, oldId.run(ADMIN, true, null, false, false, null), "有文档旧ID不自动接管");
        Fixture realCollector = stale("GLOBAL");
        realCollector.realGlobal = true;
        var actualFailure = realCollector.run(ADMIN, true, null, false, false, null);
        blocked(realCollector, actualFailure, "真实全局采集器只记录一次目标失败");
        equal(true, actualFailure.failures().getFirst().get("message").contains("ATTACHMENT_EMBEDDING_REBUILD_REQUIRED"), "采集器保留可诊断错误码");
        equal(true, actualFailure.failures().getFirst().get("message").contains("rebuild:true"), "采集器保留修复方法");
        Fixture full = stale("GLOBAL");
        var report = full.run(ADMIN, false, null, true, false, null);
        equal(0, report.failures().size(), "显式全量重建可重新冻结");
        equal(2L, full.pins.get(EMBEDDING), "重建使用新冻结模型");
        equal(1, full.publishes, "模型升级只发布一次");
        equal(1, full.rebuilds, "重建原文档");
        equal("original-file", report.items().getFirst().get("fileId"), "重建保留原文件ID");
        equal(1L, report.items().getFirst().get("sourceVersion"), "重建不增长来源版本");
        full.run(ADMIN, false, null, true, false, null);
        equal(1, full.publishes, "失败或重试的同一模型重建不再发版");
        equal(2, full.rebuilds, "显式全量重建可以重试");
        Fixture limited = stale("GLOBAL");
        blocked(limited, limited.run(ADMIN, false, 1, true, false, null), "有界试点不能切换全库Embedding");
        Fixture incremental = stale("MIMS");
        blocked(incremental, incremental.run(ADMIN, false, null, true, true, null), "增量不能切换全库Embedding");
        Fixture window = stale("MIMS");
        blocked(window, window.run(ADMIN, false, null, true, false, "2026-11-01 00:00:00"), "时间窗口不能切换全库Embedding");
        Fixture metal = stale("MIMS");
        equal(0, metal.run(ADMIN, false, null, true, false, null).failures().size(), "MIMS历史全量可切换");
        equal(1, metal.rebuilds, "MIMS显式重建已有件");
        Fixture project = stale("PROJECT");
        equal(0, project.run(ADMIN, false, null, true, false, null).failures().size(), "单项目完整五阶段范围可切换");
        Fixture unprivileged = stale("GLOBAL");
        blocked(unprivileged, unprivileged.run(new Actor("user", "普通用户", List.of(), List.of()), false, null, true, false, null), "非管理员不能接管已有库");
    }

    private static void visionKeepsRegisteredDocuments() {
        for (String oldVision : List.of(VISION, "legacy-vision")) {
            Fixture f = new Fixture("MIMS");
            f.documents = 1;
            f.config.put("visionModelId", oldVision);
            f.pins.put(oldVision, 1L);
            var old = f.source("old");
            var original = receipt("INDEXED");
            f.saved.put(old, original);
            f.sources.add(old);
            f.sources.add(f.source("new"));
            var report = f.run(ADMIN, true, null, false, false, null);
            equal(0, report.failures().size(), "单独视觉变化可以继续增量");
            equal(VISION, f.config.get("visionModelId"), "采用文件视觉模型");
            equal(2L, f.pins.get(VISION), "后续新件冻结最新视觉版本");
            equal(1, f.downloads, "只下载新件");
            equal(0, f.rebuilds, "旧件不自动重做");
            equal(original, f.saved.get(old), "保留旧回执和报告身份");
            equal(true, report.items().getFirst().get("unchanged"), "旧件仍按登记回执跳过");
            f.run(ADMIN, true, null, false, false, null);
            equal(1, f.publishes, "视觉更新后下一轮不重复发布");
        }
        Fixture mixed = new Fixture("MIMS");
        mixed.embeddingId = "explicit-embedding";
        mixed.config.put("embeddingModelId", mixed.embeddingId);
        mixed.pins.put(mixed.embeddingId, 1L);
        mixed.pins.put(VISION, 1L);
        mixed.documents = 1;
        blocked(mixed, mixed.run(ADMIN, true, null, false, false, null), "视觉发布不能顺带升级普通Embedding");
    }

    private static void ownershipDraftAndLegacy() {
        Fixture draft = new Fixture("GLOBAL");
        draft.pins.put(EMBEDDING, 1L);
        draft.draft = true;
        draft.published = new LinkedHashMap<>(draft.current());
        draft.config.put("chunkSize", 456);
        draft.run(ADMIN, false, null, true, false, null);
        equal(0, draft.updates, "不覆盖待处理配置草稿");
        equal(0, draft.publishes, "不代管理员发布草稿");
        equal(0, draft.downloads, "草稿阻断后不处理附件");
        Fixture ownership = new Fixture("PROJECT");
        ownership.config.put("projectId", "another-project");
        ownership.run(ADMIN, false, null, true, false, null);
        equal(0, ownership.publishes, "不修改项目归属");
        Fixture policy = new Fixture("PROJECT");
        policy.config.put("policyResourceId", "another-policy");
        policy.run(ADMIN, false, null, true, false, null);
        equal(0, policy.publishes, "不替换投资策略");
        Fixture disabled = stale("GLOBAL");
        disabled.disabled = true;
        disabled.run(ADMIN, false, null, true, false, null);
        equal(0, disabled.publishes, "不恢复停用知识库");
        Fixture legacy = new Fixture("GLOBAL");
        legacy.embeddingId = "explicit-embedding";
        legacy.config.put("embeddingModelId", legacy.embeddingId);
        legacy.pins.put(legacy.embeddingId, 1L);
        legacy.run(ADMIN, true, null, false, false, null);
        equal(0, legacy.publishes, "显式普通模型不自动升级冻结版本");
        legacy.config.put("embeddingModelId", "another-embedding");
        legacy.run(ADMIN, false, null, true, false, null);
        equal(0, legacy.updates, "显式普通模型保留原ID不一致校验");
    }

    private static void fullRebuildCoversPersistedDocuments() {
        Fixture emptyScan = new Fixture("GLOBAL");
        emptyScan.pins.put(EMBEDDING, 1L);
        emptyScan.document("missing", "INDEXED");
        var report = emptyScan.run(ADMIN, false, null, true, false, null);
        equal(1, emptyScan.rebuilds, "上游返回0也重建仍有效的存量文档");
        equal("file-missing", report.items().getFirst().get("fileId"), "存量重建沿用现存fileId");
        equal(1L, report.items().getFirst().get("sourceVersion"), "存量重建不新增来源版本");
        equal("job-missing", emptyScan.receiptJobs.get("missing"), "存量重建更新账本任务回执");
        emptyScan.run(ADMIN, false, null, true, false, null);
        equal(1, emptyScan.rebuilds, "未完成作业重复完整请求不重新投递");
        equal(1, emptyScan.publishes, "续办不重复发布目标库");

        Fixture partial = new Fixture("PROJECT");
        partial.pins.put(EMBEDDING, 1L);
        partial.document("document", "INDEXED");
        partial.document("missing", "INDEXED");
        partial.duplicateListing = true;
        var returned = partial.source("returned");
        partial.sources.add(returned);
        partial.saved.put(returned, receipt("INDEXED"));
        partial.run(ADMIN, false, null, true, false, null);
        equal(2, partial.rebuilds, "本次返回与漏返存量文档各重建一次，集合重复不重复投递");
        equal(1, partial.downloads, "漏返文档直接复用本地文件");

        Fixture running = new Fixture("MIMS");
        running.document("queued", "QUEUED");
        running.document("running", "RUNNING");
        var busy = running.run(ADMIN, false, null, true, false, null);
        equal(0, running.rebuilds, "已有排队或运行作业不重复启动");
        equal(Set.of("QUEUED", "RUNNING"), busy.items().stream().map(item -> Values.text(item, "status")).collect(java.util.stream.Collectors.toSet()), "返回已有作业真实状态");

        Fixture interrupted = new Fixture("PROJECT");
        interrupted.pins.put(EMBEDDING, 1L);
        interrupted.document("kept", "INDEXED");
        interrupted.document("retry", "FAILED");
        interrupted.phaseFailure = true;
        interrupted.failRebuilds.add("retry");
        var first = interrupted.run(ADMIN, false, null, true, false, null);
        equal(2, first.failures().size(), "阶段失败和单文档重建失败均保留");
        equal(1, interrupted.rebuilds, "阶段清单失败仍覆盖其他有效存量");
        interrupted.phaseFailure = false;
        interrupted.failRebuilds.clear();
        var retry = interrupted.run(ADMIN, false, null, true, false, null);
        equal(0, retry.failures().size(), "下一次完整重建可恢复漏项");
        equal(2, interrupted.rebuilds, "只补投失败文档，处理中成功件不重复投递");
        equal(1, interrupted.publishes, "阶段失败后续办不再切换模型版本");

        for (boolean scheduled : List.of(true, false)) {
            Fixture automatic = new Fixture("MIMS");
            automatic.document("old", "INDEXED");
            automatic.pins.put(VISION, 1L);
            automatic.run(ADMIN, scheduled, null, false, false, null);
            equal(0, automatic.rebuilds, "非显式重建或仅视觉更新不重做历史件");
        }
        Fixture rotatedKey = new Fixture("GLOBAL");
        rotatedKey.document("old", "INDEXED");
        rotatedKey.run(ADMIN, true, null, false, false, null);
        equal(0, rotatedKey.rebuilds, "模型版本不变的密钥轮换不重建历史件");
        Fixture retired = new Fixture("GLOBAL");
        retired.document("retired", "INDEXED");
        retired.retired.add("retired");
        retired.run(ADMIN, false, null, true, false, null);
        equal(0, retired.rebuilds, "已明确撤回的全局文档不重新投递");
    }

    private static Fixture stale(String kind) {
        Fixture f = new Fixture(kind);
        f.documents = 1;
        f.pins.put(EMBEDDING, 1L);
        var source = f.source("existing");
        f.sources.add(source);
        f.saved.put(source, receipt("INDEXED"));
        return f;
    }

    private static void investmentExecutionIdentity() {
        Fixture f = new Fixture("PROJECT");
        f.newTarget = true;
        var scope = new ProjectAuthorization(Set.of(f.projectId), Instant.now());
        var projectUsers = new ArrayList<String>();
        var authorization = new InvestmentProjectAuthorizationClient(null, null, "0", "1") {
            @Override
            public ProjectAuthorization list(Actor actor) {
                projectUsers.add(actor.userId());
                return scope;
            }

            @Override
            public ProjectAuthorization listForScheduledInvestment() {
                projectUsers.add("v_liyu");
                return scope;
            }
        };
        var identity = new IdentityService(null, null, null, null, "simulated", "") {
            @Override
            public Actor freshActor(String userId) {
                equal(ADMIN.userId(), userId, "按持久化发起人刷新身份");
                return ADMIN;
            }

            @Override
            public Actor localAdministrator() {
                return new Actor("star", "系统管理员", List.of(), List.of(), List.of(), true, Map.of(), "", "");
            }
        };
        var resources = new AttachmentAutomationResources(null, null, "") {
            @Override
            public AttachmentMigrationService.Request request(Actor actor, SystemAttachmentSchedules task) {
                equal(SystemAttachmentSchedules.INVESTMENT, task, "固定投资计划");
                return f.projectRequest();
            }
        };
        var row = new ScheduleTriggerRow();
        f.support.initialize(row);
        row.id = "fixture-investment-manual";
        row.ownerPrincipalId = ADMIN.userId();
        row.scheduleId = SystemAttachmentSchedules.INVESTMENT.id();
        row.targetType = "HTTP";
        row.manual = true;
        RuntimeMapper mapper = (RuntimeMapper) Proxy.newProxyInstance(RuntimeMapper.class.getClassLoader(),
                new Class<?>[]{RuntimeMapper.class},
                (proxy, method, args) -> method.getName().equals("findScheduleTrigger") ? row : List.of());
        var runtime = new RuntimeData(mapper, f.support, null);
        var calls = new InternalScheduleHttpClient(new StandardEnvironment(), new ObjectMapper()) {
            @Override
            public void consume(String id, String triggerId, String ticket) {
                equal(row.scheduleId, id, "票据绑定投资计划");
                equal(row.id, triggerId, "票据绑定触发记录");
            }
        };
        var controller = new AttachmentAutomationController(calls, identity, resources, f.service, null, null,
                runtime, authorization);
        equal(true, controller.execute(row.scheduleId, row.id, "fixture-ticket").block().successful(), "人工同步成功");
        equal("admin", f.createdOwner, "人工首次建库归发起人");
        equal(scope, f.createdScope, "建库复用服务端查到的项目授权");
        f.newTarget = false;
        row.id = "fixture-investment-scheduled";
        row.manual = false;
        row.ownerPrincipalId = "star";
        equal(true, controller.execute(row.scheduleId, row.id, "fixture-ticket").block().successful(), "定时同步成功");
        equal(List.of("admin", "v_liyu"), projectUsers, "手动和定时分别查询规定主体且每轮只查一次");
        equal(1, f.creates, "定时继续复用原有项目知识库");
        equal("admin", f.createdOwner, "定时同步保留原库归属");
        f.sources.add(f.source("new"));
        equal(0, f.service.runScheduled(ADMIN, f.projectRequest(), true, () -> scope).failures().size(), "授权项目新件可入库");
        equal(scope, f.ingestScope, "入库复用已确认的项目授权");
        equal(true, f.timedIndex, "定时项目新件把执行来源传递到入库");
    }

    private static void blocked(Fixture f, AttachmentMigrationService.Report report, String label) {
        equal(1, report.failures().size(), label + "仅记录一条明确失败");
        equal(0, f.updates, label + "不改配置");
        equal(0, f.publishes, label + "不发版");
        equal(0, f.downloads, label + "不下载");
        equal(0, f.ingests, label + "不登记附件");
        equal(0, f.rebuilds, label + "不重建旧件");
    }

    private static Map<String, Object> receipt(String status) {
        return Map.of("status", status, "fileId", "original-file", "documentId", "document", "sourceVersion", 1L, "jobId", "job");
    }

    private static void equal(Object expected, Object actual, String label) {
        checks++;
        if (!Objects.equals(expected, actual))
            throw new AssertionError(label + " expected=" + expected + " actual=" + actual);
    }

    private static final class Fixture {
        final String kind;
        final String projectId;
        final Map<String, Object> config = new LinkedHashMap<>();
        final Map<String, Object> pins = new LinkedHashMap<>(Map.of(EMBEDDING, 2L, VISION, 2L));
        final List<AttachmentSource> sources = new ArrayList<>();
        final Map<AttachmentSource, Map<String, Object>> saved = new HashMap<>();
        final Map<String, Integer> modelReads = new HashMap<>();
        final Map<String, DocumentRow> stored = new LinkedHashMap<>();
        final Map<String, DocumentVersionRow> storedVersions = new HashMap<>();
        final Map<String, String> receiptJobs = new HashMap<>();
        final Set<String> failRebuilds = new java.util.HashSet<>();
        final Set<String> retired = new java.util.HashSet<>();
        final PersistenceSupport support;
        final AttachmentMigrationService service;
        String embeddingId = EMBEDDING;
        String createdOwner;
        ProjectAuthorization createdScope, ingestScope;
        boolean timedIndex;
        Map<String, Object> published;
        int documents, countQueries, downloads, ingests, rebuilds, updates, publishes, creates;
        long recordVersion = 1, version = 1;
        boolean draft, disabled, newTarget, duplicateListing, phaseFailure, realGlobal;

        Fixture(String kind) {
            this.kind = kind;
            this.projectId = "PROJECT".equals(kind) ? "project" : "";
            config.put("embeddingModelId", EMBEDDING);
            if ("MIMS".equals(kind)) config.put("visionModelId", VISION);
            if ("PROJECT".equals(kind))
                config.putAll(Map.of("projectId", projectId, "policyType", "INVESTMENT_PROJECT_V1", "policyResourceId", "policy"));
            var resources = new ResourceService(null, null, null, null, null, null, null, null) {
                public Map<String, Object> get(Actor actor, String id) {
                    if (!id.equals("kb")) {
                        modelReads.merge(id, 1, Integer::sum);
                        return Map.of("id", id, "type", "MODEL", "status", "PUBLISHED", "publishedVersion", 2L,
                                "config", Map.of("capabilities", List.of("EMBEDDING", "VISION")));
                    }
                    return current();
                }

                public KnowledgePolicy requireKnowledgePolicy(Actor actor, String id, KnowledgePolicy policy) {
                    return policy;
                }

                public Map<String, Object> create(Actor actor, Map<String, Object> body) {
                    creates++;
                    createdOwner = actor.userId();
                    version = 0;
                    config.clear();
                    config.putAll(Values.object(body, "config"));
                    return current();
                }

                @Override
                public Map<String, Object> create(Actor actor, Map<String, Object> body, ProjectAuthorization scope) {
                    createdScope = scope;
                    return create(actor, body);
                }

                public Map<String, Object> update(Actor actor, String id, Map<String, Object> body) {
                    updates++;
                    equal(recordVersion, body.get("recordVersion"), "更新使用当前记录版本");
                    if (body.containsKey("config")) {
                        config.clear();
                        config.putAll(Values.object(body, "config"));
                    }
                    recordVersion++;
                    return current();
                }

                public Map<String, Object> publish(Actor actor, String id, Long expectedVersion) {
                    equal(recordVersion, expectedVersion, "只发布本次核验过的草稿");
                    publishes++;
                    version++;
                    recordVersion++;
                    for (String field : List.of("embeddingModelId", "visionModelId"))
                        if (config.containsKey(field)) pins.put(Values.text(config, field), 2L);
                    return current();
                }
            };
            var assets = new AssetData(null, null, null, null, null, null, null, null, null, null, null, null,
                    null, null, null, null, null, null, null, null, null, null, null) {
                public RecordDocument getResourceVersion(String id) {
                    return new RecordDocument("resource-version", id, "admin", "kb", published, 1L, "", "");
                }
            };
            var locks = (TransactionMapper) Proxy.newProxyInstance(TransactionMapper.class.getClassLoader(), new Class<?>[]{TransactionMapper.class}, (proxy, method, arguments) -> null);
            support = new PersistenceSupport(new ObjectMapper(), locks, new TransactionTemplate(new NoopTransactions()));
            var mapper = (KnowledgeMapper) Proxy.newProxyInstance(KnowledgeMapper.class.getClassLoader(), new Class<?>[]{KnowledgeMapper.class}, (proxy, method, arguments) -> {
                if (method.getName().equals("countDocuments")) {
                    equal("kb", ((Query) arguments[0]).resourceId, "仅统计当前目标库");
                    countQueries++;
                    return (long) documents;
                }
                if (method.getName().equals("listDocuments")) {
                    equal("kb", ((Query) arguments[0]).resourceId, "存量查询限定当前库");
                    var rows = new ArrayList<>(stored.values());
                    if (duplicateListing) rows.addAll(stored.values());
                    return rows;
                }
                if (method.getName().equals("findDocument")) return stored.get(arguments[0]);
                if (method.getName().equals("findDocumentVersionByNumber"))
                    return storedVersions.get(arguments[0] + ":" + arguments[1]);
                throw new AssertionError("非预期知识查询: " + method.getName());
            });
            var data = new KnowledgeData(mapper, support, null);
            var indexer = new KnowledgeService(null, null, null, null, null, null, null, null, null, null, 1, 1, null, null) {
                public Map<String, Object> retryDocument(Actor actor, String resourceId, String documentId) {
                    if (failRebuilds.contains(documentId))
                        throw new ApiException(503, "SYNTHETIC_INDEX_FAILURE", "合成提交失败");
                    var row = stored.get(documentId);
                    equal(false, Set.of("QUEUED", "RUNNING").contains(row.documentStatus), "不得重复启动未完成作业");
                    rebuilds++;
                    row.documentStatus = "QUEUED";
                    row.latestJobId = "job-" + documentId;
                    return Map.of("id", row.latestJobId);
                }
            };
            var receipts = (AttachmentMapper) Proxy.newProxyInstance(AttachmentMapper.class.getClassLoader(), new Class<?>[]{AttachmentMapper.class}, (proxy, method, arguments) -> {
                if (method.getName().equals("updateJob")) {
                    receiptJobs.put((String) arguments[1], (String) arguments[3]);
                    equal(1L, arguments[2], "仅同步当前来源版本的作业回执");
                    return 1;
                }
                if (method.getName().equals("retiredGlobal")) return retired.contains(arguments[1]);
                throw new AssertionError("非预期台账查询: " + method.getName());
            });
            var access = new AccessService(null, null, null, null) {
                public void require(Actor actor, String id, String action) {
                    equal("EDIT", action, "存量重建要求编辑权限");
                }
            };
            var ledger = new AttachmentLedger(receipts, support, null, indexer, data, access) {
                public String target(String kind, String key, Supplier<String> create) {
                    return newTarget ? create.get() : "kb";
                }

                public String cursor(String kind, String key) {
                    return "2026-11-01 00:00:00";
                }

                public Optional<Map<String, Object>> registered(Actor actor, String id, AttachmentSource source) {
                    return Optional.ofNullable(saved.get(source));
                }

                public Optional<String> conditionalEtag(String id, AttachmentSource source) {
                    return Optional.empty();
                }

                public Map<String, Object> ingestScheduled(Actor actor, String id, AttachmentSource source, byte[] bytes, String etag) {
                    return ingest(actor, id, source, bytes, etag, false);
                }

                @Override
                Map<String, Object> ingestScheduled(Actor actor, String id, AttachmentSource source, byte[] bytes,
                                                    String etag, ProjectAuthorization scope, boolean timedInvestment) {
                    ingestScope = scope;
                    timedIndex = timedInvestment;
                    return ingestScheduled(actor, id, source, bytes, etag);
                }

                public Map<String, Object> ingest(Actor actor, String id, AttachmentSource source, byte[] bytes, String etag, boolean rebuild) {
                    ingests++;
                    return saved.computeIfAbsent(source, ignored -> receipt("INDEXED"));
                }

                public Map<String, Object> resume(Actor actor, String id, AttachmentSource source, boolean rebuild) {
                    if (rebuild) rebuilds++;
                    return saved.get(source);
                }
            };
            var gims = new GimsAttachmentCollector(null, 100) {
                public void projects(Set<String> codes, boolean reconcile, MigrationSink sink) {
                    deliver(sink);
                }

                @Override
                void projects(Set<String> codes, boolean reconcile, ProjectAuthorization scope, MigrationSink sink) {
                    if (scope.allows(projectId)) deliver(sink);
                }

                public void global(MigrationSink sink) {
                    if (realGlobal) super.global(sink);
                    else deliver(sink);
                }
            };
            var mims = new MimsAttachmentCollector(null) {
                public ScanResult scan(String from, MigrationSink sink) {
                    deliver(sink);
                    return new ScanResult(true, null);
                }
            };
            var audit = new AttachmentIndexAudit(null, null) {
                public boolean incomplete(String id, String document, long version) {
                    return false;
                }
            };
            service = new AttachmentMigrationService(gims, mims, ledger, audit, resources, assets, data, 100);
        }

        Map<String, Object> current() {
            return Map.of("id", "kb", "name", "PROJECT".equals(kind) ? "项目（project）" : kind,
                    "status", disabled ? "DISABLED" : "PUBLISHED", "publishedVersion", version, "recordVersion", recordVersion,
                    "config", new LinkedHashMap<>(config), "bindingVersions", new LinkedHashMap<>(pins), "hasUnpublishedChanges", draft);
        }

        AttachmentSource source(String id) {
            return new AttachmentSource(kind, projectId, "PROJECT".equals(kind) ? "项目" : kind, null,
                    "", "", id, "/" + id, "synthetic", id + ".txt", "2026-11-22 11:00:00");
        }

        void deliver(MigrationSink sink) {
            try {
                sink.target(kind, projectId, "PROJECT".equals(kind) ? "项目" : kind);
            } catch (ApiException ex) {
                sink.failure(kind, "TARGET", ex.code() + " " + ex.getMessage());
                return;
            }
            if (phaseFailure) {
                sink.failure(kind, "stage:1", "合成阶段清单失败");
                return;
            }
            for (var source : sources)
                sink.accept(source, etag -> {
                    downloads++;
                    return new MigrationDownload(new byte[]{1}, "", false);
                });
        }

        void document(String id, String status) {
            var row = new DocumentRow();
            support.initialize(row);
            row.id = id;
            row.knowledgeResourceId = "kb";
            row.ownerPrincipalId = "admin";
            row.sourceVersion = 1L;
            row.documentStatus = status;
            row.latestJobId = "original-job-" + id;
            row.name = id + ".txt";
            stored.put(id, row);
            var version = new DocumentVersionRow();
            support.initialize(version);
            version.id = id + ":1";
            version.documentId = id;
            version.sourceVersion = 1L;
            version.fileId = "file-" + id;
            version.knowledgeResourceId = "kb";
            storedVersions.put(version.id, version);
            documents = stored.size();
        }

        AttachmentMigrationService.Report run(Actor actor, boolean scheduled, Integer limit, boolean rebuild, boolean incremental, String from) {
            var request = new AttachmentMigrationService.Request(Set.of(kind), "PROJECT".equals(kind) ? Set.of(projectId) : null,
                    limit, false, "PROJECT".equals(kind) ? "policy" : null, embeddingId, VISION, from, incremental, rebuild);
            return scheduled ? service.runScheduled(actor, request) : service.run(actor, request);
        }

        AttachmentMigrationService.Request projectRequest() {
            return new AttachmentMigrationService.Request(Set.of("PROJECT"), null, null, false,
                    "policy", embeddingId, null, null, false, false);
        }
    }

    private static final class NoopTransactions extends AbstractPlatformTransactionManager {
        protected Object doGetTransaction() {
            return new Object();
        }

        protected void doBegin(Object transaction, TransactionDefinition definition) {
        }

        protected void doCommit(DefaultTransactionStatus status) {
        }

        protected void doRollback(DefaultTransactionStatus status) {
        }
    }
}
