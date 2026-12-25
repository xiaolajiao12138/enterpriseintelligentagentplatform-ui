package com.shenzhenenergy.newplatform.knowledge.migration;

import com.shenzhenenergy.newplatform.assets.ResourceService;
import com.shenzhenenergy.newplatform.capabilities.AttachmentModelConnections;
import com.shenzhenenergy.newplatform.core.ApiException;
import com.shenzhenenergy.newplatform.core.Values;
import com.shenzhenenergy.newplatform.identity.Actor;
import com.shenzhenenergy.newplatform.knowledge.KnowledgePolicy;
import com.shenzhenenergy.newplatform.knowledge.ProjectAuthorization;
import com.shenzhenenergy.newplatform.persistence.assets.AssetData;
import com.shenzhenenergy.newplatform.persistence.knowledge.KnowledgeData;
import com.shenzhenenergy.newplatform.persistence.knowledge.KnowledgeRows.Query;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.web.reactive.function.client.WebClientResponseException;

import java.sql.SQLException;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * 使用现有资源发布和知识入库流程；持久来源回执是中断续办的依据。
 */
@Service
public class AttachmentMigrationService {
    private static final Logger log = LoggerFactory.getLogger(AttachmentMigrationService.class);
    private static final Set<String> KINDS = Set.of("PROJECT", "GLOBAL", "MIMS");
    private static final DateTimeFormatter MIMS_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private final GimsAttachmentCollector gims;
    private final MimsAttachmentCollector mims;
    private final AttachmentLedger ledger;
    private final AttachmentIndexAudit indexes;
    private final ResourceService assets;
    private final AssetData assetData;
    private final KnowledgeData knowledge;
    private final int maxOutstanding;

    public AttachmentMigrationService(GimsAttachmentCollector gims, MimsAttachmentCollector mims,
                                      AttachmentLedger ledger, AttachmentIndexAudit indexes, ResourceService assets,
                                      AssetData assetData, KnowledgeData knowledge,
                                      @Value("${platform.knowledge.workers:2}") int workers) {
        this.gims = gims;
        this.mims = mims;
        this.ledger = ledger;
        this.indexes = indexes;
        this.assets = assets;
        this.assetData = assetData;
        this.knowledge = knowledge;
        this.maxOutstanding = Math.max(1, workers);
    }

    private static String reason(RuntimeException ex) {
        return ex instanceof ApiException api ? api.code() + " " + api.getMessage() : ex.getClass().getSimpleName();
    }

    private static ApiException invalid(String message) {
        return new ApiException(400, "VALIDATION_FAILED", message);
    }

    public Report run(Actor actor, Request request) {
        return run(actor, request, false, false, null);
    }

    /**
     * 内置任务无论定时或手动触发，均只采集未登记的来源版本，不承担重试或索引修复。
     */
    public Report runScheduled(Actor actor, Request request) {
        return runScheduled(actor, request, false, null);
    }

    Report runScheduled(Actor actor, Request request, boolean timedInvestment, Supplier<ProjectAuthorization> authorizeProjects) {
        if (request.rebuild()) throw invalid("内置同步任务不支持重建，请使用显式迁移修复入口");
        return run(actor, request, true, timedInvestment, authorizeProjects);
    }

    private Report run(Actor actor, Request request, boolean scheduled, boolean timedInvestment,
                       Supplier<ProjectAuthorization> authorizeProjects) {
        Set<String> selected = request.kinds() == null ? KINDS : request.kinds();
        if (selected.isEmpty() || !KINDS.containsAll(selected)) throw invalid("kinds 仅支持 PROJECT、GLOBAL、MIMS");
        if (request.limitPerKind() != null && request.limitPerKind() < 1) throw invalid("limitPerKind 必须为正整数");
        if (request.projectCodes() != null && request.projectCodes().stream().anyMatch(code -> code == null || code.isBlank()))
            throw invalid("projectCodes 中含空编码");
        long embeddingVersion = requireModel(actor, request.embeddingModelId(), "EMBEDDING");
        if (selected.contains("PROJECT")) {
            if (request.policyResourceId() == null || request.policyResourceId().isBlank())
                throw invalid("投资项目迁移须指定已发布的项目策略资源");
            assets.requireKnowledgePolicy(actor, request.policyResourceId(), KnowledgePolicy.INVESTMENT_PROJECT_V1);
        }
        long visionVersion = selected.contains("MIMS") ? requireModel(actor, request.visionModelId(), "VISION") : 0;

        Batch batch = new Batch(actor, request, scheduled, timedInvestment, embeddingVersion, visionVersion);
        if (selected.contains("PROJECT")) {
            if (scheduled) log.info("附件同步开始采集 triggerId={} kind=PROJECT", actor.requestId());
            if (authorizeProjects == null) {
                gims.projects(request.projectCodes(), request.reconcile(), batch);
            } else {
                String entryPoint = timedInvestment ? "scheduler" : "manual";
                long started = System.nanoTime();
                try {
                    batch.projectScope = authorizeProjects.get();
                } catch (RuntimeException error) {
                    batch.failure("PROJECT", "AUTHORIZATION", reason(error), "PROJECT_AUTHORIZATION_FAILED entryPoint="
                            + entryPoint + " elapsedMs=" + TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started), error);
                }
                if (batch.projectScope != null) {
                    log.info("附件同步项目授权 triggerId={} entryPoint={} projects={} elapsedMs={}", actor.requestId(), entryPoint,
                            batch.projectScope.allowedProjectIds().size(), TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started));
                    if (!batch.projectScope.allowedProjectIds().isEmpty())
                        gims.projects(request.projectCodes(), request.reconcile(), batch.projectScope, batch);
                }
            }
        }
        if (selected.contains("GLOBAL")) {
            if (scheduled) log.info("附件同步开始采集 triggerId={} kind=GLOBAL", actor.requestId());
            gims.global(batch);
        }
        if (selected.contains("MIMS")) {
            if (scheduled) log.info("附件同步开始采集 triggerId={} kind=MIMS", actor.requestId());
            String from = request.mimsFrom();
            if ((from == null || from.isBlank()) && request.incremental()) {
                String watermark = ledger.cursor("MIMS", "");
                if (watermark != null && !watermark.isBlank())
                    from = LocalDateTime.parse(watermark, MIMS_TIME).minusSeconds(120).format(MIMS_TIME);
            }
            // 只有从原水位或历史起点完成整轮，才推进默认增量水位。显式时间窗口互相独立。
            try {
                var scan = mims.scan(from, batch);
                if (scan.complete() && request.limitPerKind() == null
                        && (request.mimsFrom() == null || request.mimsFrom().isBlank())
                        && batch.failures.stream().noneMatch(row -> "MIMS".equals(row.get("kind")))
                        && scan.maximumCreatedTime() != null && !scan.maximumCreatedTime().isBlank())
                    ledger.advanceCursor("MIMS", "", scan.maximumCreatedTime());
            } catch (RuntimeException ex) {
                batch.failure("MIMS", "SCAN", reason(ex), "MIMS_SCAN_FAILED", ex);
            }
        }
        batch.rebuildExisting();
        return new Report(List.copyOf(batch.targets.values()), batch.items, batch.counts, batch.failures, batch.skipped);
    }

    private long requireModel(Actor actor, String id, String capability) {
        if (id == null || id.isBlank()) throw invalid("需指定已发布的 " + capability + " 模型资源");
        var resource = assets.get(actor, id);
        if (!"MODEL".equals(resource.get("type")) || !"PUBLISHED".equals(resource.get("status"))
                || !Values.strings(Values.object(resource, "config"), "capabilities").contains(capability))
            throw invalid("模型资源须已发布且支持 " + capability);
        return Values.number(resource, "publishedVersion", 0);
    }

    public record Request(Set<String> kinds, Set<String> projectCodes, Integer limitPerKind,
                          Boolean reconcile, String policyResourceId, String embeddingModelId,
                          String visionModelId, String mimsFrom, Boolean incremental, Boolean rebuild) {
        public Request {
            reconcile = Boolean.TRUE.equals(reconcile);
            incremental = Boolean.TRUE.equals(incremental);
            rebuild = Boolean.TRUE.equals(rebuild);
        }
    }

    public record Report(List<Map<String, Object>> targets, List<Map<String, Object>> items,
                         Map<String, Integer> counts, List<Map<String, String>> failures,
                         List<Map<String, String>> skipped) {
    }

    private final class Batch implements MigrationSink {
        final Actor actor;
        final Request request;
        final boolean scheduled;
        final boolean timedInvestment;
        final long embeddingVersion;
        final long visionVersion;
        final Map<String, Map<String, Object>> targets = new LinkedHashMap<>();
        final List<Map<String, Object>> items = new ArrayList<>();
        final Map<String, Integer> counts = new LinkedHashMap<>();
        final List<Map<String, String>> failures = new ArrayList<>();
        final List<Map<String, String>> skipped = new ArrayList<>();
        final Set<String> outstanding = new LinkedHashSet<>();
        final Set<String> audited = new LinkedHashSet<>();
        final Set<String> completeRebuilds = new LinkedHashSet<>();
        ProjectAuthorization projectScope;

        Batch(Actor actor, Request request, boolean scheduled, boolean timedInvestment, long embeddingVersion, long visionVersion) {
            this.actor = actor;
            this.request = request;
            this.scheduled = scheduled;
            this.timedInvestment = timedInvestment;
            this.embeddingVersion = embeddingVersion;
            this.visionVersion = visionVersion;
        }

        @Override
        public void target(String kind, String projectId, String projectName) {
            String name = "PROJECT".equals(kind) ? projectName + "（" + projectId + "）" : projectName;
            String scope = kind + "/" + projectId;
            if (targets.containsKey(scope)) return;
            var config = new LinkedHashMap<String, Object>();
            config.put("embeddingModelId", request.embeddingModelId());
            if ("PROJECT".equals(kind)) {
                config.put("projectId", projectId);
                config.put("policyType", KnowledgePolicy.INVESTMENT_PROJECT_V1.name());
                config.put("policyResourceId", request.policyResourceId());
            }
            if ("MIMS".equals(kind)) config.put("visionModelId", request.visionModelId());
            ProjectAuthorization authorization = "PROJECT".equals(kind) ? projectScope : null;
            var body = Map.<String, Object>of("type", "KNOWLEDGE", "name", name, "config", config);
            String id = ledger.target(kind, projectId, () -> Values.text(authorization == null
                    ? assets.create(actor, body) : assets.create(actor, body, authorization), "id"));
            var current = assets.get(actor, id);
            if ("DISABLED".equals(current.get("status"))) throw invalid("目标知识库已停用");
            var saved = Values.object(current, "config");
            boolean fileEmbedding = AttachmentModelConnections.EMBEDDING_ID.equals(request.embeddingModelId());
            boolean fileVision = "MIMS".equals(kind) && AttachmentModelConnections.VISION_ID.equals(request.visionModelId());
            for (var entry : config.entrySet())
                if (!(fileEmbedding && "embeddingModelId".equals(entry.getKey()))
                        && !(fileVision && "visionModelId".equals(entry.getKey()))
                        && !entry.getValue().equals(saved.get(entry.getKey())))
                    throw invalid("本次迁移参数与已登记目标库的 " + entry.getKey() + " 不一致");
            long version = Values.number(current, "publishedVersion", 0);
            if (version > 0 && Values.bool(current, "hasUnpublishedChanges", false)) {
                // 管理员在目标库上保存的模型或其他草稿设置不随迁移发布。
                var published = assetData.getResourceVersion(id + ":" + version).data();
                for (String field : List.of("description", "ownerOrgId", "category", "tags", "emoji",
                        "versionNotes", "config", "bindings", "explicitBindings"))
                    if (!java.util.Objects.equals(current.get(field), published.get(field)))
                        throw invalid("目标知识库有待发布的配置，请先处理该库草稿");
            }
            var pinned = Values.object(current, "bindingVersions");
            boolean embeddingChanged = fileEmbedding && (!request.embeddingModelId().equals(saved.get("embeddingModelId"))
                    || Values.number(pinned, request.embeddingModelId(), 0) != embeddingVersion);
            boolean visionChanged = fileVision && (!request.visionModelId().equals(saved.get("visionModelId"))
                    || Values.number(pinned, request.visionModelId(), 0) != visionVersion);
            // 视觉更新也会重新冻结依赖，不能顺带把混用的普通Embedding升级后留下旧向量。
            if (visionChanged && !fileEmbedding && version > 0
                    && Values.number(pinned, request.embeddingModelId(), 0) != embeddingVersion)
                embeddingChanged = true;
            boolean fullRebuild = !scheduled && actor.admin() && request.rebuild() && request.limitPerKind() == null
                    && (!"MIMS".equals(kind) || !request.incremental()
                    && (request.mimsFrom() == null || request.mimsFrom().isBlank()));
            if (embeddingChanged && version > 0) {
                var query = new Query();
                query.resourceId = id;
                if (knowledge.countDocuments(query) > 0 && !fullRebuild) {
                    String message = "目标知识库 " + id + " 的Embedding绑定或冻结版本已变化；已有文档保持原模型和索引。"
                            + "请由平台管理员通过显式迁移入口设置 rebuild:true，移除 limitPerKind；"
                            + "MIMS还须移除 mimsFrom 并设置 incremental:false，执行该库全量重建";
                    throw new ApiException(409, "ATTACHMENT_EMBEDDING_REBUILD_REQUIRED", message);
                }
            }
            boolean renamed = !name.equals(current.get("name"));
            var changes = new LinkedHashMap<String, Object>();
            if (renamed) changes.put("name", name);
            if (fileEmbedding && !request.embeddingModelId().equals(saved.get("embeddingModelId"))
                    || fileVision && !request.visionModelId().equals(saved.get("visionModelId"))) {
                var updated = new LinkedHashMap<>(saved);
                updated.putAll(config);
                changes.put("config", updated);
            }
            if (!changes.isEmpty()) {
                changes.put("recordVersion", current.get("recordVersion"));
                current = authorization == null ? assets.update(actor, id, changes)
                        : assets.update(actor, id, changes, authorization);
            }
            if (version == 0 || renamed || embeddingChanged || visionChanged || Values.bool(current, "hasUnpublishedChanges", false))
                assets.publish(actor, id, Values.number(current, "recordVersion", 0));
            targets.put(scope, Map.of("kind", kind, "projectId", projectId, "name", name, "resourceId", id));
            if (fullRebuild && (fileEmbedding || fileVision)) completeRebuilds.add(scope);
        }

        /**
         * 完整重建覆盖本次清单未返回的有效文档；清单缺项或阶段失败不代表历史来源撤回。
         */
        void rebuildExisting() {
            for (String scope : completeRebuilds) {
                var target = targets.get(scope);
                String rid = Values.text(target, "resourceId");
                String kind = Values.text(target, "kind");
                for (var doc : knowledge.documentsByResource(rid)) {
                    long version = Values.number(doc.data(), "sourceVersion", 1);
                    if (!audited.add(doc.id() + "/" + version) || ledger.retiredGlobal(rid, doc.id(), version))
                        continue;
                    var item = new LinkedHashMap<String, Object>();
                    item.put("kind", kind);
                    item.put("resourceId", rid);
                    item.put("projectId", Values.text(target, "projectId"));
                    item.put("fileName", Values.text(doc.data(), "name"));
                    item.put("documentId", doc.id());
                    item.put("fileId", Values.text(doc.data(), "fileId"));
                    item.put("sourceVersion", version);
                    item.put("existingDocument", true);
                    try {
                        awaitCapacity();
                        var receipt = ledger.rebuildExisting(actor, rid, doc.id());
                        item.putAll(receipt);
                        if (Set.of("QUEUED", "RUNNING").contains(Values.text(receipt, "status")))
                            outstanding.add(Values.text(receipt, "jobId"));
                    } catch (RuntimeException ex) {
                        item.put("status", "FAILED");
                        failure(kind, doc.id(), reason(ex));
                    }
                    items.add(item);
                }
            }
        }

        @Override
        public void accept(AttachmentSource source, Function<String, MigrationDownload> fetch) {
            if (full(source.kind())) return;
            int scanned = counts.merge(source.kind(), 1, Integer::sum);
            if (scheduled && (scanned == 1 || scanned % 100 == 0))
                log.info("附件同步采集进度 triggerId={} kind={} scanned={}", actor.requestId(), source.kind(), scanned);
            var target = targets.get(source.kind() + "/" + source.projectId());
            var item = new LinkedHashMap<String, Object>();
            item.put("kind", source.kind());
            item.put("fileName", source.fileName());
            item.put("projectId", source.projectId());
            item.put("stageCode", source.stageCode());
            item.put("stageName", source.stageName());
            item.put("nodeName", source.nodeName());
            item.put("category", source.category());
            try {
                if (target == null) throw invalid("附件的目标库尚未登记");
                String rid = Values.text(target, "resourceId");
                item.put("resourceId", rid);
                if (scheduled) {
                    var registered = ledger.registered(actor, rid, source);
                    if (registered.isPresent()) {
                        item.putAll(registered.get());
                        item.put("unchanged", true);
                        skipped(source.kind(), source.category(), source.fileName(), "来源版本已登记，未重复处理");
                        if ("MISSING".equals(Values.text(registered.get(), "status")))
                            failure(source.kind(), source.fileName(), "已登记来源状态为 MISSING，请通过显式迁移入口修复",
                                    "REGISTERED_SOURCE_MISSING scanned=" + scanned);
                        items.add(item);
                        return;
                    }
                }
                awaitCapacity();
                if (scheduled)
                    log.info("附件同步读取附件 triggerId={} kind={} resourceId={} scanned={}",
                            actor.requestId(), source.kind(), rid, scanned);
                String etag = ledger.conditionalEtag(rid, source).orElse("");
                var download = fetch.apply(etag);
                Map<String, Object> receipt;
                if (download.notModified()) {
                    if (etag.isBlank()) throw invalid("来源在无条件下载时返回 304");
                    receipt = scheduled ? ledger.resumeScheduled(actor, rid, source)
                            : ledger.resume(actor, rid, source, false);
                } else if (!scheduled) {
                    receipt = ledger.ingest(actor, rid, source, download.bytes(), download.etag(), false);
                } else if ("PROJECT".equals(source.kind()) && projectScope != null) {
                    receipt = ledger.ingestScheduled(actor, rid, source, download.bytes(), download.etag(), projectScope, timedInvestment);
                } else {
                    receipt = ledger.ingestScheduled(actor, rid, source, download.bytes(), download.etag());
                }
                String docId = Values.text(receipt, "documentId");
                long version = Values.number(receipt, "sourceVersion", 0);
                String status = Values.text(receipt, "status");
                if (!scheduled && audited.add(docId + "/" + version) && ("INDEXED".equals(status) || "NO_FACTS".equals(status))
                        && (request.rebuild() || indexes.incomplete(rid, docId, version)))
                    receipt = ledger.resume(actor, rid, source, true);
                item.putAll(receipt);
                if (scheduled && "MISSING".equals(Values.text(receipt, "status")))
                    failure(source.kind(), source.fileName(), "已登记来源状态为 MISSING，请通过显式迁移入口修复",
                            "REGISTERED_SOURCE_MISSING scanned=" + scanned);
                String jobStatus = Values.text(receipt, "status");
                if (Set.of("QUEUED", "RUNNING").contains(jobStatus)) {
                    String jobId = Values.text(receipt, "jobId");
                    outstanding.add(jobId);
                    if (scheduled)
                        log.info("附件同步登记入库任务 triggerId={} kind={} resourceId={} documentId={} jobId={} status={}",
                                actor.requestId(), source.kind(), rid, docId, jobId, jobStatus);
                }
            } catch (RuntimeException ex) {
                item.put("status", "FAILED");
                failure(source.kind(), source.fileName(), reason(ex), "ATTACHMENT_PROCESSING_FAILED scanned=" + scanned, ex);
            }
            items.add(item);
        }

        // 全量扫描共用平台索引线程池，逐步释放名额，避免正常大批量提交耗尽队列。
        private void awaitCapacity() {
            boolean waitingLogged = false;
            while (outstanding.size() >= maxOutstanding) {
                outstanding.removeIf(id -> knowledge.findJob(id).map(j ->
                        !Set.of("QUEUED", "RUNNING").contains(Values.text(j.data(), "status"))).orElse(true));
                if (outstanding.size() >= maxOutstanding) {
                    if (scheduled && !waitingLogged) {
                        log.info("附件同步等待入库名额 triggerId={} jobIds={}", actor.requestId(), outstanding);
                        waitingLogged = true;
                    }
                    try {
                        Thread.sleep(300);
                    } catch (InterruptedException ex) {
                        Thread.currentThread().interrupt();
                        throw new ApiException(503, "MIGRATION_INTERRUPTED", "采集被中断，已登记附件可续办");
                    }
                }
            }
        }

        @Override
        public void withdraw(AttachmentSource source) {
            var target = targets.get(source.kind() + "/" + source.projectId());
            if (target == null) throw invalid("撤回来源的目标库尚未登记");
            ledger.withdraw(actor, Values.text(target, "resourceId"), source);
            skipped(source.kind(), source.category(), source.fileName(), "来源已撤回");
        }

        @Override
        public boolean full(String kind) {
            return request.limitPerKind() != null && counts.getOrDefault(kind, 0) >= request.limitPerKind();
        }

        @Override
        public void skipped(String kind, String scope, String name, String reason) {
            skipped.add(Map.of("kind", kind, "scope", scope, "fileName", name == null ? "" : name, "reason", reason));
        }

        @Override
        public void failure(String kind, String scope, String message) {
            failures.add(Map.of("kind", kind, "scope", scope, "message", message));
        }

        @Override
        public void failure(String kind, String scope, String message, String diagnostic, RuntimeException error) {
            failure(kind, scope, message);
            if (!scheduled) return;
            String errorCode = error instanceof ApiException api ? api.code() : null;
            String errorType = null;
            String sqlState = null;
            Integer httpStatus = null;
            for (Throwable cause = error; cause != null; cause = cause.getCause()) {
                errorType = cause.getClass().getSimpleName();
                if (cause instanceof SQLException sql) sqlState = sql.getSQLState();
                if (cause instanceof WebClientResponseException http) httpStatus = http.getStatusCode().value();
            }
            log.warn("附件同步采集失败 triggerId={} kind={} reason={} errorCode={} errorType={} sqlState={} httpStatus={}",
                    actor.requestId(), kind, diagnostic, errorCode, errorType, sqlState, httpStatus);
        }
    }
}
