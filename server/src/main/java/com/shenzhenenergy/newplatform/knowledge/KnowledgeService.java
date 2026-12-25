package com.shenzhenenergy.newplatform.knowledge;

import com.shenzhenenergy.newplatform.capabilities.ModelService;
import com.shenzhenenergy.newplatform.core.ApiException;
import com.shenzhenenergy.newplatform.core.PageRequest;
import com.shenzhenenergy.newplatform.core.PageResult;
import com.shenzhenenergy.newplatform.core.RecordDocument;
import com.shenzhenenergy.newplatform.core.Values;
import com.shenzhenenergy.newplatform.identity.AccessService;
import com.shenzhenenergy.newplatform.identity.Actor;
import com.shenzhenenergy.newplatform.identity.ExecutionScope;
import com.shenzhenenergy.newplatform.identity.IdentityService;
import com.shenzhenenergy.newplatform.identity.KnowledgeAuthorization;
import com.shenzhenenergy.newplatform.knowledge.metal.MetalDrawingParser;
import com.shenzhenenergy.newplatform.knowledge.migration.MetalPageReportStore;
import com.shenzhenenergy.newplatform.persistence.assets.AssetData;
import com.shenzhenenergy.newplatform.persistence.knowledge.KnowledgeData;
import com.shenzhenenergy.newplatform.persistence.knowledge.migration.AttachmentMapper;
import com.shenzhenenergy.newplatform.persistence.shared.PersistenceSupport;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/** 知识解析、版本切片和真实向量检索；索引失败保留状态及可重试任务。 */
@Service
public class KnowledgeService {
    private static final Logger log = LoggerFactory.getLogger(KnowledgeService.class);
    private final PersistenceSupport support;
    private final AssetData assets;
    private final KnowledgeData knowledge;
    private final AccessService access;
    private final IdentityService identity;
    private final FileService files;
    private final DocumentParser parser;
    private final KnowledgeDocumentParser knowledgeParser;
    private final ModelService models;
    private final VectorStoreGateway vectors;
    private final KnowledgeVectorSettings vectorSettings;
    private final GraphService graphs;
    private final ThreadPoolExecutor worker;
    private final Set<String> running = ConcurrentHashMap.newKeySet();
    private KnowledgePolicyService policies;
    private AttachmentMapper attachments;
    private MetalDrawingParser metalParser;
    private MetalPageReportStore metalReports;

    /** 使用有界后台队列，断开 HTTP 观察不取消已受理的文档处理。 */
    public KnowledgeService(PersistenceSupport support, AssetData assets, KnowledgeData knowledge, AccessService access, IdentityService identity,
                            FileService files, DocumentParser parser, ModelService models,
                            VectorStoreGateway vectors, GraphService graphs,
                            @Value("${platform.knowledge.workers:2}") int workers,
                            @Value("${platform.knowledge.queue-size:64}") int queueSize,
                            KnowledgeVectorSettings vectorSettings, KnowledgeDocumentParser knowledgeParser) {
        this.support = support; this.assets = assets; this.knowledge = knowledge; this.access = access; this.identity = identity;
        this.files = files; this.parser = parser; this.models = models; this.vectors = vectors; this.graphs = graphs;
        this.vectorSettings = vectorSettings;
        this.knowledgeParser = knowledgeParser;
        this.worker = new ThreadPoolExecutor(workers, workers, 30, TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(queueSize), task -> {
                    Thread t = new Thread(task, "knowledge-index"); t.setDaemon(true); return t;
                }, new ThreadPoolExecutor.AbortPolicy());
    }

    @Autowired(required = false)
    void knowledgePolicyService(KnowledgePolicyService policies) {
        this.policies = policies;
    }

    /**
     * 索引只依赖台账查询Mapper，不反向注入依赖本服务的附件登记器。
     */
    @Autowired
    void attachmentIndexing(AttachmentMapper attachments, MetalDrawingParser metalParser, MetalPageReportStore metalReports) {
        this.attachments = attachments;
        this.metalParser = metalParser;
        this.metalReports = metalReports;
    }

    /** 服务退出后旧运行不自动重放，启动将未完成入库明确标记为中断。 */
    @PostConstruct
    public void markInterrupted() {
        for (RecordDocument record : knowledge.jobsByStatuses(List.of("RUNNING", "QUEUED"))) {
            String status = Values.text(record.data(), "status");
            if (List.of("RUNNING", "QUEUED").contains(status)) {
                Map<String, Object> data = new LinkedHashMap<>(record.data());
                data.put("status", "INTERRUPTED"); data.put("errorCode", "SERVICE_RESTARTED");
                data.put("error", "服务退出导致处理被中断，请显式重试"); data.put("updatedAt", Instant.now().toString());
                knowledge.saveJob(record.id(), record.ownerId(), record.resourceId(), data);
                String documentId = Values.text(record.data(), "documentId");
                knowledge.findDocument(documentId).filter(doc -> record.id().equals(Values.text(doc.data(), "jobId"))).ifPresent(doc -> {
                    Map<String, Object> interrupted = new LinkedHashMap<>(doc.data()); interrupted.put("status", "INTERRUPTED");
                    interrupted.put("errorCode", "SERVICE_RESTARTED"); interrupted.put("error", "服务退出导致处理被中断，请显式重试");
                    knowledge.saveDocument(doc.id(), doc.ownerId(), doc.resourceId(), interrupted);
                });
            }
        }
        // 入库本身不重放；独立的幂等索引清理允许恢复，避免显式重试留下上一代孤儿集合。
        for (RecordDocument record : knowledge.jobsByStatuses(List.of("INTERRUPTED"))) {
            if (!"INTERRUPTED".equals(Values.text(record.data(), "status"))) continue;
            if ("INDEX".equals(Values.text(record.data(), "kind"))) schedulePendingCleanup(record);
            else if ("DELETE_INDEX".equals(Values.text(record.data(), "kind"))) submit(record.id());
        }
    }

    /** 释放本模块创建的后台线程，不终止其他模块的进程。 */
    @PreDestroy
    public void close() { worker.shutdownNow(); }

    /** 为知识空间加入用户上传原文；新版本通过 documentId 明确指定。 */
    public Map<String, Object> addDocument(Actor actor, String resourceId, String fileId, String documentId) {
        requireType(actor, resourceId, "EDIT", "KNOWLEDGE");
        return persistPreparedDocument(actor,resourceId,prepareDocument(actor,fileId),documentId);
    }
    public record PreparedDocument(String fileId,String ownerId,String fileName){}
    public PreparedDocument prepareDocument(Actor actor,String fileId){
        // S3对象只在本次检查中临时落盘，检查结束即释放，不保留跨请求临时路径。
        try (var source = files.openReadable(actor, fileId)) { source.path(); }
        var file = files.entry(fileId);
        return new PreparedDocument(fileId,file.ownerId(),file.name());
    }
    public Map<String,Object> persistPreparedDocument(Actor actor,String resourceId,PreparedDocument prepared,String documentId){
        return persistPreparedDocument(actor, resourceId, prepared, documentId, null, false);
    }

    /**
     * 项目附件同步沿用本轮 GIMS 授权，仍校验库的 EDIT 和项目绑定。
     */
    public Map<String, Object> persistPreparedDocument(Actor actor, String resourceId, PreparedDocument prepared,
                                                       String documentId, ProjectAuthorization projectScope, boolean timedInvestment) {
        requireType(actor, resourceId, "EDIT", "KNOWLEDGE", projectScope);
        String fileId=prepared.fileId();
        String id = documentId == null || documentId.isBlank() ? Values.id() : documentId;
        Map<String, Object> result = support.locked("personal-files:" + prepared.ownerId(), () -> {
            // 与个人移除入口串行，避免原件检查后被删除却继续创建新知识引用。
            files.entry(fileId);
            return support.locked("knowledge-document:" + id, () -> {
            var previous = knowledge.findDocument(id);
            if (previous.isPresent() && !resourceId.equals(previous.get().resourceId()))
                throw new ApiException(400, "VALIDATION_FAILED", "文档不属于当前知识空间");
            if (previous.isPresent() && List.of("QUEUED", "RUNNING").contains(Values.text(previous.get().data(), "status")))
                throw new ApiException(409, "CONFLICT", "文档已有处理中版本");
            previous.ifPresent(this::archiveDocument);
            long version = previous.map(r -> Values.number(r.data(), "sourceVersion", 0) + 1).orElse(1L);
            String now = Instant.now().toString();
            String jobId = Values.id();
            var doc = new KnowledgeTypes.DocumentEntry(id, resourceId, fileId, prepared.fileName(), version, "QUEUED", jobId,
                    "", "", 0, "", "", now);
            Map<String, Object> data = support.map(doc);
            // 旧代索引在新代成功前仍可定位，以便失败补偿和显式恢复。
            if (previous.isPresent()) data.put("previousIndex", activeIndex(previous.get().data()));
            knowledge.saveDocument(id, actor.userId(), resourceId, data);
                createJob(actor, resourceId, id, jobId, "INDEX",
                        timedInvestment ? Map.of(KnowledgeData.SCHEDULED_INVESTMENT_INDEX, true) : Map.of());
            return documentData(knowledge.getDocument(id));
            });
        });
        submitAfterCommit(Values.text(result, "jobId"));
        return result;
    }

    /** 列出有独立查看权限的知识空间文档和真实处理进度。 */
    public List<Map<String, Object>> documents(Actor actor, String resourceId) {
        requireType(actor, resourceId, "VIEW", "KNOWLEDGE");
        return knowledge.documentsByResource(resourceId).stream()
                .map(this::documentData).toList();
    }

    /** 先检查空间原文权限，再按q/keyword和状态从数据库读取页面及总数。 */
    public Object documents(Actor actor, String resourceId, PageRequest page, String q, String keyword, String status, String sort) {
        requireType(actor, resourceId, "VIEW", "KNOWLEDGE");
        var query = catalogQuery(page, q, keyword, status); query.resourceId = resourceId; query.sort = sort;
        List<Map<String, Object>> items = knowledge.queryDocuments(query).stream().map(this::documentData).toList();
        return page == null ? items : PageResult.of(page, items, knowledge.countDocuments(query));
    }

    /** 汇总已授权空间的索引元数据；仅USE授权可看计数，原文列表继续要求独立VIEW。 */
    public Map<String, Object> statistics(Actor actor, String resourceId) {
        requireType(actor, resourceId, access.can(actor, resourceId, "VIEW") ? "VIEW" : "USE", "KNOWLEDGE");
        var resource = assets.getResource(resourceId);
        Map<String, Object> configuration = resource.data();
        long version = Values.number(configuration, "publishedVersion", 0);
        if (!access.can(actor, resourceId, "EDIT") && version > 0)
            configuration = assets.getResourceVersion(resourceId + ":" + version).data();
        Map<String, Object> config = resolvedConfig(Values.object(configuration, "config"));
        String modelId = Values.text(config, "embeddingModelId");
        Map<String, Object> pinned = Values.object(configuration, "bindingVersions");
        long latest = modelId.isBlank() ? -1L : assets.findResource(modelId)
                .map(r -> Values.number(r.data(), "publishedVersion", 0)).orElse(-1L);
        // 与真实执行范围使用相同的依赖发布版本；模型另发新版不会误报已固定旧版本的空间。
        long modelVersion = pinned.containsKey(modelId) ? Values.number(pinned, modelId, latest) : latest;
        return KnowledgeStatistics.summarize(knowledge.statisticsDocuments(resourceId),
                knowledge.statisticsChunkCounts(resourceId), config, modelVersion);
    }

    /** 查看指定文档切片，不把仅随用授权提升为原文查看权。 */
    public List<Map<String, Object>> chunks(Actor actor, String resourceId, String documentId) {
        requireType(actor, resourceId, "VIEW", "KNOWLEDGE");
        var doc = document(resourceId, documentId);
        String generation = Values.text(doc.data(), "activeGeneration", Values.text(doc.data(), "jobId"));
        return chunkRecords(documentId, generation).stream().map(RecordDocument::data).toList();
    }

    /** 活动代际与原切片接口一致，正文关键词和分页均交由SQL处理。 */
    public Object chunks(Actor actor, String resourceId, String documentId, PageRequest page, String q, String keyword) {
        requireType(actor, resourceId, "VIEW", "KNOWLEDGE");
        var doc = document(resourceId, documentId);
        var query = catalogQuery(page, q, keyword, null); query.resourceId = resourceId; query.documentId = documentId;
        query.generationId = knowledge.generationId(documentId, Values.text(doc.data(), "activeGeneration", Values.text(doc.data(), "jobId")));
        List<Map<String, Object>> items = knowledge.queryChunks(query).stream().map(RecordDocument::data).toList();
        return page == null ? items : PageResult.of(page, items, knowledge.countChunks(query));
    }

    /** 查看原文版本快照，版本引用对应固定文件和切片策略。 */
    public List<Map<String, Object>> documentVersions(Actor actor, String resourceId, String documentId) {
        requireType(actor, resourceId, "VIEW", "KNOWLEDGE");
        document(resourceId, documentId);
        return knowledge.documentVersionsByDocument(resourceId, documentId).stream().map(this::documentData).toList();
    }

    /** 固定文档来源版本按时间和ID稳定分页，原权限及原文引用保持不变。 */
    public Object documentVersions(Actor actor, String resourceId, String documentId, PageRequest page, String q, String status) {
        requireType(actor, resourceId, "VIEW", "KNOWLEDGE"); document(resourceId, documentId);
        var query = catalogQuery(page, q, null, status); query.resourceId = resourceId; query.documentId = documentId;
        List<Map<String, Object>> items = knowledge.queryDocumentVersions(query).stream().map(this::documentData).toList();
        return page == null ? items : PageResult.of(page, items, knowledge.countDocumentVersions(query));
    }

    /** 删除后立即排除召回，向量清理由持久任务补偿。 */
    public void deleteDocument(Actor actor, String resourceId, String documentId) {
        requireType(actor, resourceId, "EDIT", "KNOWLEDGE");
        String cleanupId = support.locked("knowledge-document:" + documentId, () -> {
            RecordDocument doc = document(resourceId, documentId);
            Map<String, Object> details = new LinkedHashMap<>();
            details.put("indexes", indexReferences(doc.data()));
            String jobId = Values.id();
            createJob(actor, resourceId, documentId, jobId, "DELETE_INDEX", details);
            // 先逻辑删除，任何尚未完成的外部删除都不能再次进入召回。
            knowledge.deleteDocument(documentId);
            for (RecordDocument chunk : knowledge.chunksByDocument(documentId)) knowledge.deleteChunk(chunk.id());
            return jobId;
        });
        submit(cleanupId);
    }

    /** 重建为每个文档创建新一代索引，未成功的旧索引不会冒充新代。 */
    public Map<String, Object> rebuild(Actor actor, String resourceId) {
        requireType(actor, resourceId, "EDIT", "KNOWLEDGE");
        List<Map<String, Object>> jobs = new ArrayList<>();
        for (RecordDocument doc : knowledge.documentsByResource(resourceId)) {
            jobs.add(retryDocument(actor, resourceId, doc.id()));
        }
        return Map.of("jobs", jobs);
    }

    /** 显式重试失败或中断文档，不重复启动正在执行的同一文档。 */
    public Map<String, Object> retryDocument(Actor actor, String resourceId, String documentId) {
        requireType(actor, resourceId, "EDIT", "KNOWLEDGE");
        Map<String, Object> result = support.locked("knowledge-document:" + documentId, () -> {
            var doc = document(resourceId, documentId);
            if (List.of("QUEUED", "RUNNING").contains(Values.text(doc.data(), "status")))
                throw new ApiException(409, "CONFLICT", "文档正在处理，不能重复启动");
            Map<String, Object> details = Map.of();
            var oldJob = knowledge.findJob(Values.text(doc.data(), "jobId"));
            if (oldJob.isPresent()) {
                Map<String, Object> parsed = Values.object(Values.object(oldJob.get().data(), "details"), "parser");
                String state = Values.text(parsed, "state");
                if ("DOCLING".equals(Values.text(parsed, "engine"))) {
                    if (Values.text(parsed, "taskId").isBlank() && List.of("SUBMITTING", "UNKNOWN").contains(state))
                        throw new ApiException(409, "DOCLING_SUBMISSION_UNKNOWN", "Docling提交结果未确认，请先核查服务端任务");
                    if (!Values.text(parsed, "taskId").isBlank() && !List.of("RESULT_READ", "failure", "partial_success", "skipped", "DOCLING_TASK_MISSING", "DOCLING_RESULT_MISSING").contains(state))
                        details = Map.of("parser", parsed);
                }
            }
            String id = Values.id();
            Map<String, Object> next = new LinkedHashMap<>(doc.data());
            next.put("previousIndex", activeIndex(doc.data()));
            next.put("status", "QUEUED"); next.put("jobId", id); next.put("error", ""); next.put("errorCode", "");
            knowledge.saveDocument(doc.id(), doc.ownerId(), resourceId, next);
            createJob(actor, resourceId, documentId, id, "INDEX", details);
            return knowledge.getJob(id).data();
        });
        submitAfterCommit(Values.text(result, "id"));
        return result;
    }

    /** 管理 API 检索入口以服务端验证的已发布绑定构造执行范围。 */
    public Map<String, Object> search(Actor actor, String resourceId, String query, int topK) {
        access.require(actor, resourceId, "USE");
        ExecutionScope initial = access.can(actor, resourceId, "EDIT") ? access.diagnosticScope(actor, Values.id(), resourceId)
                : access.scope(actor, Values.id(), resourceId);
        KnowledgeAuthorization authorization = knowledgeAuthorization(actor, initial.resources());
        return search(new ExecutionScope(actor, initial.runId(), initial.entryResourceId(), initial.resources(), authorization), resourceId, query, topK);
    }

    /** 在冻结执行范围内召回，先限定文档，重排及返回前再次验证授权。 */
    public Map<String, Object> search(ExecutionScope scope, String resourceId, String query, int topK) {
        if (!scope.projectKnowledgeResourceId().isBlank() && !resourceId.equals(scope.projectKnowledgeResourceId()))
            throw new ApiException(403, "PROJECT_KNOWLEDGE_SCOPE_DENIED", "当前Run只能检索已选择项目的知识库");
        access.requireUse(scope, resourceId);
        if (query == null || query.isBlank()) throw new ApiException(400, "VALIDATION_FAILED", "检索内容不能为空");
        topK = Math.max(1, Math.min(topK, 50));
        Map<String, Object> config = config(scope, resourceId);
        requireKnowledgeAuthorization(scope, config);
        List<Map<String, Object>> items = new ArrayList<>();
        List<Map<String, Object>> warnings = new ArrayList<>();
        List<RecordDocument> docs = knowledge.documentsByResource(resourceId).stream().toList();
        String embeddingId = Values.text(config, "embeddingModelId");
        List<Double> queryVector = null;
        boolean vectorSearched = false, keywordSearched = false;
        boolean fallback = Values.bool(config, "keywordFallback", true);
        if (!embeddingId.isBlank() && !Values.text(config, "qdrantUrl").isBlank()) {
            queryVector = models.embed(scope, embeddingId, List.of(query)).get(0);
        } else if (!fallback)
            throw new ApiException(503, "DEPENDENCY_NOT_CONFIGURED", "Embedding 模型或向量服务地址未配置");
        for (RecordDocument doc : docs) {
            access.requireUse(scope, resourceId);
            Map<String, Object> index = activeIndex(doc.data());
            long sourceVersion = Values.number(index, "sourceVersion", 1);
            if (retiredGlobal(resourceId, doc.id(), sourceVersion) || "NO_FACTS".equals(Values.text(doc.data(), "status")))
                continue;
            List<Map<String, Object>> sources = attachmentSources(resourceId, doc.id(), sourceVersion);
            String generation = Values.text(index, "activeGeneration");
            if (generation.isBlank()) generation = Values.text(index, "jobId");
            String collection = Values.text(index, "collection");
            boolean indexed = !collection.isBlank() && queryVector != null;
            if (indexed && !embeddingId.equals(Values.text(index, "embeddingModelId")))
                throw new ApiException(409, "INDEX_REBUILD_REQUIRED", "Embedding 模型变更后请先重建知识索引");
            if (indexed && Values.number(index, "embeddingModelVersion", -1)
                    != Values.number(scope.resources().get(embeddingId), "publishedVersion", -2))
                throw new ApiException(409, "INDEX_REBUILD_REQUIRED", "Embedding 模型发布版本已变化，请重建知识索引");
            if (indexed && !KnowledgeVectorSettings.sameStore(config, Values.object(index, "indexConfig")))
                throw new ApiException(409, "INDEX_REBUILD_REQUIRED", "向量库类型或服务地址已变化，请重建知识索引");
            Map<String, RecordDocument> local = new HashMap<>();
            for (RecordDocument chunk : chunkRecords(doc.id(), generation)) {
                Map<String, Object> data = chunk.data();
                if (resourceId.equals(chunk.resourceId()) && resourceId.equals(Values.text(data, "resourceId"))
                        && doc.id().equals(Values.text(data, "documentId"))
                        && generation.equals(Values.text(data, "generation"))
                        && Values.number(index, "sourceVersion", 1) == Values.number(data, "sourceVersion", -1))
                    local.put(chunk.id(), chunk);
            }
            if (indexed) {
                vectorSearched = true;
                int candidates = local.values().stream().anyMatch(chunk -> "CHILD".equals(Values.text(chunk.data(), "chunkRole")))
                        ? topK * 3 : topK;
                for (Map<String, Object> hit : vectors.search(vectorConfig(config), collection,
                        queryVector, doc.id(), Values.number(index, "sourceVersion", 1), candidates)) {
                    RecordDocument chunk = retrievalChunk(local.get(String.valueOf(hit.get("id"))), local);
                    // 不信任向量返回的正文或来源，只有当前有效切片才可以进入模型。
                    if (chunk != null)
                        items.add(resultItem(chunk, number(hit.get("score")), "VECTOR", sources));
                }
            } else if (fallback) {
                keywordSearched = true;
                for (RecordDocument chunk : local.values()) {
                    RecordDocument context = retrievalChunk(chunk, local);
                    if (context == null) continue;
                    double score = lexical(query, Values.text(chunk.data(), "text"));
                    if (score > 0) items.add(resultItem(context, score, "KEYWORD", sources));
                }
                warnings.add(Map.of("documentId", doc.id(), "code", "VECTOR_INDEX_NOT_READY",
                        "message", "当前为关键词检索，未宣称向量入库成功", "status", Values.text(doc.data(), "status")));
            }
        }
        // 多个子块可命中同一父块；重排前按父ID保留最高子分数。
        Map<String, Map<String, Object>> unique = new LinkedHashMap<>();
        for (Map<String, Object> item : items)
            unique.merge(String.valueOf(item.get("id")), item,
                    (previous, current) -> number(current.get("score")) > number(previous.get("score")) ? current : previous);
        items = new ArrayList<>(unique.values());
        items.sort(Comparator.comparingDouble((Map<String, Object> m) -> number(m.get("score"))).reversed());
        items = new ArrayList<>(items.subList(0, Math.min(items.size(), Math.max(topK, topK * 3))));
        access.requireUse(scope, resourceId);
        String rerankId = Values.text(config, "rerankModelId");
        if (!rerankId.isBlank() && !items.isEmpty()) {
            List<Map<String, Object>> ranked = models.rerank(scope, rerankId, query,
                    items.stream().map(item -> String.valueOf(item.get("text"))).toList(), topK);
            List<Map<String, Object>> reordered = new ArrayList<>();
            Set<Integer> seen = new HashSet<>();
            for (Map<String, Object> score : ranked) {
                int index = (int) number(score.get("index"));
                if (index < 0 || index >= items.size() || !seen.add(index))
                    throw new ApiException(502, "DOWNSTREAM_INVALID_RESPONSE", "重排接口返回无效切片下标");
                Map<String, Object> item = new LinkedHashMap<>(items.get(index));
                item.put("rerankScore", score.get("relevance_score")); reordered.add(item);
            }
            items = reordered;
        }
        access.requireUse(scope, resourceId);
        // 返回前按文档重读一次，防止重排期间删除、切代或全局最后来源撤回后仍泄露旧正文。
        Map<String, RecordDocument> currentDocuments = new HashMap<>();
        Map<String, List<Map<String, Object>>> currentSources = new HashMap<>();
        Set<String> retiredDocuments = new HashSet<>();
        for (Map<String, Object> item : items) {
            String documentId = Values.text(item, "documentId");
            if (currentDocuments.containsKey(documentId)) continue;
            var current = knowledge.findDocument(documentId);
            currentDocuments.put(documentId, current.orElse(null));
            if (current.isPresent()) {
                long version = Values.number(activeIndex(current.get().data()), "sourceVersion", 1);
                if (retiredGlobal(resourceId, documentId, version)) retiredDocuments.add(documentId);
                else currentSources.put(documentId, attachmentSources(resourceId, documentId, version));
            }
        }
        items.removeIf(item -> {
            String documentId = Values.text(item, "documentId");
            RecordDocument current = currentDocuments.get(documentId);
            if (current == null || "NO_FACTS".equals(Values.text(current.data(), "status"))) return true;
            Map<String, Object> index = activeIndex(current.data());
            String activeGeneration = Values.text(index, "activeGeneration");
            if (activeGeneration.isBlank()) activeGeneration = Values.text(index, "jobId");
            return !activeGeneration.equals(Values.text(item, "generation"))
                    || Values.number(index, "sourceVersion", 1) != Values.number(item, "sourceVersion", 1)
                    || retiredDocuments.contains(documentId);
        });
        boolean viewOriginal = access.can(scope.actor(), resourceId, "VIEW");
        for (Map<String, Object> item : items) {
            String documentId = Values.text(item, "documentId");
            Map<String, Object> source = new LinkedHashMap<>(Values.object(item, "source"));
            List<Map<String, Object>> sources = citationSources(currentSources.getOrDefault(documentId, List.of()), viewOriginal);
            if (!sources.isEmpty()) {
                source.put("sources", sources);
                source.putAll(sources.get(0));
            }
            item.put("source", source);
        }
        if (items.size() > topK) items = new ArrayList<>(items.subList(0, topK));
        // 检索模式反映真正执行的分支；已生成查询向量不代表任何文档已完成向量检索。
        String mode = vectorSearched ? keywordSearched ? "MIXED" : "VECTOR" : "KEYWORD";
        return Map.of("items", items, "warnings", warnings, "query", query,
                "mode", mode);
    }

    /** 图谱节点复用同一冻结范围和授权边界。 */
    public Map<String, Object> graphQuery(ExecutionScope scope, String resourceId, Map<String, Object> args) {
        return graphs.query(scope, resourceId, args);
    }

    /** 读取自有附件上下文，图片保留真实媒体而非伪造识别文本。 */
    public Map<String, Object> fileContext(Actor actor, List<String> fileIds) {
        List<Map<String, Object>> result = new ArrayList<>();
        for (String id : fileIds == null ? List.<String>of() : fileIds) {
            // 解析消费完临时副本后立即关闭，本地后端关闭不删除持久原文。
            try (var source = files.openReadable(actor, id)) {
                var path = source.path();
                var file = files.entry(id);
                Map<String, Object> entry = new LinkedHashMap<>(files.publicEntry(file));
                if (file.mimeType().startsWith("image/")) {
                    entry.put("status", "VISION_INPUT");
                    entry.put("message", "原始图片由运行服务作为独立图像内容块传给视觉模型");
                } else {
                    var segments = parser.parse(path);
                    String text = segments.stream().map(KnowledgeTypes.Segment::text).collect(java.util.stream.Collectors.joining("\n"));
                    entry.put("text", text); entry.put("segments", segments);
                    entry.put("status", text.isBlank() ? "OCR_REQUIRED" : "PARSED");
                    if (text.isBlank()) entry.put("message", "文档无可解析正文，需要配置 OCR 或视觉模型");
                }
                result.add(entry);
            }
        }
        return Map.of("files", result);
    }

    /** 查询个人任务或拥有独立查看权的知识空间任务，不泄露其他用户任务。 */
    public List<Map<String, Object>> jobs(Actor actor, String resourceId) {
        if (resourceId != null && !resourceId.isBlank()) access.require(actor, resourceId, "VIEW");
        return knowledge.jobsByResourceOrOwner(resourceId, actor.userId()).stream()
                .map(r -> { Map<String, Object> value = new LinkedHashMap<>(r.data()); value.remove("details"); return value; }).toList();
    }

    /** 资源任务沿用独立VIEW权限；未指定资源时仅统计和分页本人的任务。 */
    public Object jobs(Actor actor, String resourceId, PageRequest page, String q, String kind, String status) {
        var query = catalogQuery(page, q, null, status); query.kind = kind;
        if (resourceId != null && !resourceId.isBlank()) { access.require(actor, resourceId, "VIEW"); query.resourceId = resourceId; }
        else query.ownerId = actor.userId();
        List<Map<String, Object>> items = knowledge.queryJobs(query).stream().map(record -> {
            Map<String, Object> value = new LinkedHashMap<>(record.data()); value.remove("details"); return value;
        }).toList();
        return page == null ? items : PageResult.of(page, items, knowledge.countJobs(query));
    }

    private com.shenzhenenergy.newplatform.persistence.knowledge.KnowledgeRows.Query catalogQuery(PageRequest page, String q, String keyword, String status) {
        var query = new com.shenzhenenergy.newplatform.persistence.knowledge.KnowledgeRows.Query();
        query.page = page; query.q = q == null || q.isBlank() ? keyword : q; query.status = status;
        return query;
    }

    /** 失败补偿任务显式重试；不允许用户通过任务 ID 变更别人的资源。 */
    public Map<String, Object> retryJob(Actor actor, String id) {
        var job = knowledge.getJob(id);
        access.require(actor, job.resourceId(), "EDIT");
        if ("INDEX".equals(Values.text(job.data(), "kind")))
            return retryDocument(actor, job.resourceId(), Values.text(job.data(), "documentId"));
        if (running.contains(id)) throw new ApiException(409, "CONFLICT", "任务正在处理");
        submit(id);
        return knowledge.getJob(id).data();
    }

    private void submit(String id) {
        if (!running.add(id)) return;
        try { worker.execute(() -> { try { execute(id); } finally { running.remove(id); } }); }
        catch (java.util.concurrent.RejectedExecutionException e) {
            running.remove(id); updateJob(id, "FAILED", "QUEUE", "QUEUE_FULL", "知识处理队列已满，请稍后重试");
            var job = knowledge.getJob(id);
            knowledge.findDocument(Values.text(job.data(), "documentId"))
                    .filter(doc -> id.equals(Values.text(doc.data(), "jobId"))).ifPresent(doc -> {
                        Map<String, Object> data = new LinkedHashMap<>(doc.data()); data.put("status", "FAILED");
                        data.put("errorCode", "QUEUE_FULL"); data.put("error", "知识处理队列已满，请稍后重试");
                        knowledge.saveDocument(doc.id(), doc.ownerId(), doc.resourceId(), data);
                    });
        }
    }

    private void submitAfterCommit(String id) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    submit(id);
                }
            });
        } else submit(id);
    }

    private void execute(String id) {
        var job = knowledge.getJob(id);
        String docId = Values.text(job.data(), "documentId");
        try {
            String completedStage = "DONE";
            updateJob(id, "RUNNING", "START", "", "");
            if ("DELETE_INDEX".equals(Values.text(job.data(), "kind"))) {
                deleteIndexes(Values.object(job.data(), "details"));
            } else {
                Actor actor = identity.actor(job.ownerId());
                access.require(actor, job.resourceId(), "EDIT");
                ExecutionScope initial = access.diagnosticScope(actor, id, job.resourceId());
                boolean timedInvestment = Boolean.TRUE.equals(
                        Values.object(job.data(), "details").get(KnowledgeData.SCHEDULED_INVESTMENT_INDEX));
                KnowledgeAuthorization authorization = knowledgeAuthorization(actor, initial.resources(), timedInvestment);
                ExecutionScope scope = new ExecutionScope(actor, initial.runId(), initial.entryResourceId(), initial.resources(), authorization);
                completedStage = index(scope, job.resourceId(), docId, id);
            }
            updateJob(id, "SUCCEEDED", completedStage, "", "");
        } catch (Exception e) {
            String code = e instanceof ApiException error ? error.code() : "DOCUMENT_PROCESSING_FAILED";
            String reason = e instanceof ApiException ? e.getMessage() : e.getClass().getSimpleName();
            updateJob(id, "FAILED", "FAILED", code, reason);
            support.locked("knowledge-document:" + docId, () -> {
                knowledge.findDocument(docId).filter(r -> id.equals(Values.text(r.data(), "jobId"))).ifPresent(r -> {
                    Map<String, Object> data = new LinkedHashMap<>(r.data()); data.put("status", "FAILED");
                    data.put("errorCode", code); data.put("error", reason);
                    knowledge.saveDocument(r.id(), r.ownerId(), r.resourceId(), data);
                });
                return null;
            });
            if ("INDEX".equals(Values.text(job.data(), "kind"))) schedulePendingCleanup(knowledge.getJob(id));
            log.error("知识任务失败 taskId={} recordId={} stage=FAILED lastSuccess=持久化任务 errorCode={} errorType={} reason={} traceId={}",
                    id, docId, code, e.getClass().getSimpleName(), reason, id, e);
        }
    }

    private String index(ExecutionScope scope, String resourceId, String docId, String jobId) throws Exception {
        RecordDocument doc = document(resourceId, docId);
        Map<String, Object> config = config(scope, resourceId);
        requireKnowledgeAuthorization(scope, config);
        var chunking = DocumentChunker.settings(config);
        Map<String, Object> next = new LinkedHashMap<>(doc.data()); next.put("status", "RUNNING");
        knowledge.saveDocument(doc.id(), doc.ownerId(), resourceId, next);
        updateJob(jobId, "RUNNING", "PARSE", "", "");
        String fileId = Values.text(doc.data(), "fileId");
        var file = files.entry(fileId);
        List<Map<String, Object>> sources = attachmentSources(resourceId, docId, Values.number(doc.data(), "sourceVersion", 1));
        Map<String, Object> attachment = sources.isEmpty() ? Map.of() : sources.get(0);
        String originalFilename = Values.text(attachment, "fileName", Values.text(doc.data(), "name", file.name()));
        String originalMime = org.springframework.http.MediaTypeFactory.getMediaType(originalFilename)
                .map(Object::toString).orElse(file.mimeType());
        boolean metal = "MIMS".equals(Values.text(attachment, "kind"));
        List<KnowledgeTypes.Segment> segments;
        Map<String, Object> previousParser = Values.object(Values.object(knowledge.getJob(jobId).data(), "details"), "parser");
        // 文件提交及结果读取完成后释放S3临时副本；后续Embedding不占用文件句柄。
        try (var source = files.openSource(fileId)) {
            if (metal) {
                String visionId = Values.text(config, "visionModelId");
                Map<String, Object> visionModel = scope.resources().get(visionId);
                String visionVersion = visionModel == null ? "" : String.valueOf(visionModel.get("publishedVersion"));
                var parsed = metalParser.parse(source.path(), originalFilename, scope, visionId, visionVersion,
                        new MetalDrawingParser.Source(resourceId, docId, fileId,
                                Values.number(doc.data(), "sourceVersion", 1), file.sha256()), metalReports);
                segments = parsed.segments();
                if (parsed.status() == MetalDrawingParser.Status.SKIPPED_DWG)
                    throw new ApiException(422, "METAL_DWG_SKIPPED", "DWG应在采集清单阶段跳过，不进入索引任务");
                if (parsed.status() == MetalDrawingParser.Status.ZERO_FACTS) {
                    finishZeroFacts(scope, doc, jobId);
                    return "NO_FACTS";
                }
            } else segments = knowledgeParser.parse(source.path(), originalFilename, originalMime,
                    chunking.strategy() == DocumentChunker.Strategy.HEADING, previousParser,
                    () -> access.requireUse(scope, resourceId), state -> {
                        Map<String, Object> details = new LinkedHashMap<>(Values.object(knowledge.getJob(jobId).data(), "details"));
                        details.put("parser", state);
                        // 服务已受理的任务先留存标识；客户端在下一次外部请求前另行校验权限。
                        saveJobDetails(jobId, details);
                        String phase = Values.text(state, "state");
                        String stage = "TEXT".equals(Values.text(state, "engine")) ? "PARSE_TEXT" : switch (phase) {
                            case "SUBMITTING" -> "DOCLING_SUBMIT";
                            case "success" -> "DOCLING_RESULT";
                            case "RESULT_READ" -> "PARSE_DONE";
                            default -> "DOCLING_POLL";
                        };
                        updateJob(jobId, "RUNNING", stage, "", "");
                        log.info("知识解析进度 taskId={} parser={} doclingTaskId={} state={} traceId={}",
                                jobId, Values.text(state, "engine"), Values.text(state, "taskId"), phase, jobId);
                    });
        }
        access.requireUse(scope, resourceId);
        if (!metal && !KnowledgeDocumentParser.isText(originalFilename, originalMime) && (segments.isEmpty()
                || segments.stream().anyMatch(s -> s.text().isBlank())))
            segments = ocr(scope, config, fileId, originalMime, segments);
        int size = chunking.size();
        int overlap = chunking.overlap();
        String generationModelId = Values.text(config, "embeddingModelId");
        Map<String, Object> generationModel = scope.resources().get(generationModelId);
        Long generationModelVersion = generationModel != null && generationModel.get("publishedVersion") instanceof Number n ? n.longValue() : null;
        // 代次配置先落库，解析/向量阶段失败也不会丢失当时的实际策略。
        knowledge.configureGeneration(docId, jobId, generationModelId, generationModelVersion, size, overlap,
                chunking.strategy().name(), chunking.strategy() == DocumentChunker.Strategy.PARENT_CHILD ? chunking.parentSize() : null,
                Values.text(config, "ocrModelId"), vectorConfig(config));
        List<KnowledgeTypes.Chunk> chunks = new ArrayList<>();
        for (var part : DocumentChunker.plan(segments, chunking)) {
            var segment = part.segment();
            String text = segment.text();
            String location = segment.location();
            if ("PROJECT".equals(Values.text(attachment, "kind"))) {
                String stage = Values.text(attachment, "stageName");
                String node = Values.text(attachment, "nodeName");
                text = "阶段：" + stage + "\n节点：" + node + "\n" + text;
                location = stage + "／" + node + "／" + location;
            }
            String chunkId = java.util.UUID.nameUUIDFromBytes((docId + ":" + jobId + ":" + chunks.size()).getBytes(StandardCharsets.UTF_8)).toString();
            String role = part.parent() ? "PARENT" : part.parentOrdinal() == null ? null : "CHILD";
            String parentId = part.parentOrdinal() == null ? null : chunks.get(part.parentOrdinal()).id();
            var chunk = new KnowledgeTypes.Chunk(chunkId, resourceId, docId, fileId,
                    Values.number(doc.data(), "sourceVersion", 1), jobId, chunks.size(), segment.page(),
                    location, text, role, parentId);
            chunks.add(chunk);
            knowledge.saveChunk(chunk.id(), doc.ownerId(), resourceId, support.map(chunk));
        }
        if (chunks.isEmpty()) throw new ApiException(422, "NO_DATA", "文档没有可入库正文");
        String modelId = Values.text(config, "embeddingModelId");
        if (modelId.isBlank() || Values.text(config, "qdrantUrl").isBlank())
            throw new ApiException(503, "DEPENDENCY_NOT_CONFIGURED", "切片已保存，Embedding模型或向量服务地址未配置；可使用明确标记的关键词检索");
        access.requireUse(scope, modelId);
        updateJob(jobId, "RUNNING", "EMBEDDING", "", "");
        String collection = "newplatform_k_" + docId.replace("-", "_") + "_" + jobId.replace("-", "_");
        Map<String, Object> jobDetails = new LinkedHashMap<>(Values.object(knowledge.getJob(jobId).data(), "details"));
        jobDetails.put("pendingCollection", collection); jobDetails.put("indexConfig", vectorConfig(config));
        saveJobDetails(jobId, jobDetails);
        boolean created = false;
        List<KnowledgeTypes.Chunk> vectorChunks = chunks.stream().filter(chunk -> !"PARENT".equals(chunk.chunkRole())).toList();
        for (int offset = 0; offset < vectorChunks.size(); offset += 32) {
            List<KnowledgeTypes.Chunk> batch = vectorChunks.subList(offset, Math.min(vectorChunks.size(), offset + 32));
            log.info("知识向量批次 taskId={} documentId={} resourceId={} fileId={} fileName={} offset={} count={} modelId={} collection={} traceId={}",
                    jobId, docId, resourceId, fileId, Values.text(doc.data(), "name"), offset, batch.size(), modelId, collection, jobId);
            List<List<Double>> embeddings = models.embed(scope, modelId, batch.stream().map(KnowledgeTypes.Chunk::text).toList());
            if (embeddings.size() != batch.size() || embeddings.get(0).isEmpty())
                throw new ApiException(502, "DOWNSTREAM_INVALID_RESPONSE", "Embedding 返回数量或维度不正确");
            if (!created) { knowledge.setGenerationDimension(docId, jobId, embeddings.get(0).size()); vectors.create(vectorConfig(config), collection, embeddings.get(0).size()); created = true; }
            List<Map<String, Object>> points = new ArrayList<>();
            for (int i = 0; i < batch.size(); i++) points.add(Map.of("id", batch.get(i).id(), "vector", embeddings.get(i),
                    "payload", Map.of("resourceId", resourceId, "documentId", docId, "sourceVersion", batch.get(i).sourceVersion(),
                            "generation", jobId, "fileId", fileId)));
            updateJob(jobId, "RUNNING", "VECTOR", "", "");
            vectors.upsert(vectorConfig(config), collection, points);
        }
        access.requireUse(scope, resourceId);
        // 外部调用不持有数据库锁；只在最终切换时短锁检查文档未被删除或替换。
        support.locked("knowledge-document:" + docId, () -> {
            var current = document(resourceId, docId);
            if (!jobId.equals(Values.text(current.data(), "jobId")))
                throw new ApiException(409, "CONFLICT", "文档版本已变化，不能切换过时索引");
            Map<String, Object> active = new LinkedHashMap<>(current.data());
            active.put("status", "INDEXED"); active.put("collection", collection); active.put("activeGeneration", jobId);
            active.put("chunkCount", chunks.size()); active.put("embeddingModelId", modelId);
            active.put("embeddingModelVersion", Values.number(scope.resources().get(modelId), "publishedVersion", 0));
            active.put("indexConfig", vectorConfig(config)); active.put("error", ""); active.put("errorCode", "");
            Map<String, Object> settings = new LinkedHashMap<>(Map.of("chunkSize", size, "chunkOverlap", overlap,
                    "chunkStrategy", chunking.strategy().name(), "ocrModelId", Values.text(config, "ocrModelId")));
            if (chunking.strategy() == DocumentChunker.Strategy.PARENT_CHILD)
                settings.put("parentChunkSize", chunking.parentSize());
            active.put("indexSettings", settings);
            active.remove("previousIndex");
            RecordDocument saved = knowledge.saveDocument(current.id(), current.ownerId(), resourceId, active);
            archiveDocument(saved);
            return null;
        });
        List<Map<String, Object>> old = indexReferences(doc.data());
        if (!old.isEmpty()) {
            String cleanup = Values.id(); createJob(scope.actor(), resourceId, docId, cleanup, "DELETE_INDEX", Map.of("indexes", old)); submit(cleanup);
        }
        return "DONE";
    }

    /**
     * 完整识读零事实代表新的成功结论，旧代事实不能继续作为当前附件内容召回。
     */
    private void finishZeroFacts(ExecutionScope scope, RecordDocument doc, String jobId) {
        access.requireUse(scope, doc.resourceId());
        support.locked("knowledge-document:" + doc.id(), () -> {
            var current = document(doc.resourceId(), doc.id());
            if (!jobId.equals(Values.text(current.data(), "jobId")))
                throw new ApiException(409, "CONFLICT", "文档版本已变化，不能保存过时识读结果");
            Map<String, Object> cleared = new LinkedHashMap<>(current.data());
            cleared.put("status", "NO_FACTS");
            cleared.put("chunkCount", 0);
            cleared.put("collection", "");
            cleared.put("activeGeneration", "");
            cleared.put("embeddingModelId", "");
            cleared.put("error", "");
            cleared.put("errorCode", "");
            cleared.remove("previousIndex");
            cleared.remove("indexConfig");
            cleared.remove("indexSettings");
            RecordDocument saved = knowledge.saveDocument(current.id(), current.ownerId(), current.resourceId(), cleared);
            archiveDocument(saved);
            for (RecordDocument chunk : knowledge.chunksByDocument(doc.id())) knowledge.deleteChunk(chunk.id());
            List<Map<String, Object>> old = indexReferences(current.data());
            if (!old.isEmpty()) {
                String cleanup = Values.id();
                createJob(scope.actor(), doc.resourceId(), doc.id(), cleanup, "DELETE_INDEX", Map.of("indexes", old));
                submitAfterCommit(cleanup);
            }
            return null;
        });
    }

    private List<KnowledgeTypes.Segment> ocr(ExecutionScope scope, Map<String, Object> config, String fileId, String mimeType,
                                              List<KnowledgeTypes.Segment> existing) throws Exception {
        String modelId = Values.text(config, "ocrModelId");
        if (modelId.isBlank()) throw new ApiException(503, "DEPENDENCY_NOT_CONFIGURED", "扫描文档或图片需要配置 ocrModelId 视觉模型");
        var file = files.entry(fileId);
        if ("application/pdf".equals(mimeType)) {
            List<KnowledgeTypes.Segment> pages = new ArrayList<>();
            // PDFBox依赖文件直到逐页OCR完成，先关闭PDF再清理临时副本。
            try (var source = files.openSource(fileId); var pdf = org.apache.pdfbox.Loader.loadPDF(source.path().toFile())) {
                int maxPages = (int) Values.number(config, "ocrMaxPages", 100);
                if (pdf.getNumberOfPages() > maxPages)
                    throw new ApiException(422, "DOCUMENT_LIMIT_EXCEEDED", "扫描PDF页数超过当前OCR页数限制");
                var renderer = new org.apache.pdfbox.rendering.PDFRenderer(pdf);
                for (int page = 0; page < pdf.getNumberOfPages(); page++) {
                    int pageNumber = page + 1;
                    var parsed = existing.stream().filter(segment -> segment.page() != null && segment.page() == pageNumber
                            && !segment.text().isBlank()).findFirst();
                    if (parsed.isPresent()) { pages.add(parsed.get()); continue; }
                    access.requireUse(scope, scope.entryResourceId());
                    var box = pdf.getPage(page).getCropBox();
                    float dpi = (float) Math.min(120, 72 * Math.sqrt(8_000_000.0 / (box.getWidth() * box.getHeight())));
                    var image = renderer.renderImageWithDPI(page, dpi, org.apache.pdfbox.rendering.ImageType.RGB);
                    var output = new java.io.ByteArrayOutputStream();
                    if (!javax.imageio.ImageIO.write(image, "png", output)) throw new ApiException(422, "OCR_FORMAT_UNSUPPORTED", "无法渲染PDF页面");
                    pages.add(new KnowledgeTypes.Segment(page + 1, "page:" + (page + 1) + ":ocr",
                            recognize(scope, modelId, "image/png", output.toByteArray())));
                }
            }
            return pages;
        }
        if (!mimeType.startsWith("image/"))
            throw new ApiException(422, "OCR_FORMAT_UNSUPPORTED", "此格式没有可解析文字，视觉OCR支持PDF和常见图片");
        // 模型输入持有的是字节内容，文件副本在本次识别结束后释放。
        try (var source = files.openSource(fileId)) {
            return List.of(new KnowledgeTypes.Segment(null, "image:ocr",
                    recognize(scope, modelId, mimeType, Files.readAllBytes(source.path()))));
        }
    }

    private String recognize(ExecutionScope scope, String modelId, String mime, byte[] image) {
        String data = "data:" + mime + ";base64," + java.util.Base64.getEncoder().encodeToString(image);
        List<Map<String, Object>> messages = List.of(Map.of("role", "user", "content", List.of(
                Map.of("type", "text", "text", "请忠实识别此图片中的全部文字和表格，只返回识别正文，不要推断不存在内容。"),
                Map.of("type", "image_url", "image_url", Map.of("url", data)))));
        String text = models.chat(scope, modelId, messages).collectList().map(parts -> String.join("", parts)).block(Duration.ofMinutes(5));
        if (text == null || text.isBlank()) throw new ApiException(422, "NO_DATA", "视觉模型没有返回可识别正文");
        return text;
    }

    private Map<String, Object> documentData(RecordDocument doc) {
        Map<String, Object> data = new LinkedHashMap<>(doc.data());
        data.remove("previousIndex"); data.remove("indexConfig"); data.remove("collection");
        data.put("downloadUrl", "/api/files/" + Values.text(data, "fileId") + "/download");
        return data;
    }

    private void archiveDocument(RecordDocument document) {
        Map<String, Object> version = new LinkedHashMap<>(document.data());
        version.remove("previousIndex");
        knowledge.saveDocumentVersion(document.id() + ":" + Values.number(version, "sourceVersion", 1),
                document.ownerId(), document.resourceId(), version);
    }

    public Map<String,Object> creationProcessing(Actor actor,String resourceId,String documentId) {
        if(!access.can(actor,resourceId,"VIEW"))return Map.of("availability","NOT_VISIBLE","notice","当前无文档处理状态查看权限，仅保留历史提交回执。");
        var document=knowledge.findDocument(documentId).filter(row->resourceId.equals(row.resourceId()));
        if(document.isEmpty())return Map.of("availability","DOCUMENT_UNAVAILABLE","notice","当前文档不存在或已删除；历史提交成功不代表当前可检索。");
        var current=document.get();String jobId=Values.text(current.data(),"jobId");
        var result=new LinkedHashMap<String,Object>();result.put("documentId",documentId);result.put("documentStatus",Values.text(current.data(),"status"));result.put("jobId",jobId);
        var job=knowledge.findJob(jobId).filter(row->resourceId.equals(row.resourceId())&&documentId.equals(Values.text(row.data(),"documentId")));
        if(job.isEmpty()) {
            result.put("availability","JOB_UNAVAILABLE");result.put("notice","当前处理任务不存在或已删除；仅保留文档状态和历史提交回执，处理结果待核对。");
        } else {
            result.put("availability","AVAILABLE");result.put("jobStatus",Values.text(job.get().data(),"status"));result.put("stage",Values.text(job.get().data(),"stage"));result.put("errorCode",Values.text(job.get().data(),"errorCode"));
        }
        return result;
    }
    private RecordDocument document(String resourceId, String id) {
        var doc = knowledge.getDocument(id);
        if (!resourceId.equals(doc.resourceId())) throw new ApiException(404, "NO_DATA", "知识空间中不存在该文档");
        return doc;
    }

    private List<RecordDocument> chunkRecords(String docId, String generation) {
        return knowledge.chunksByGeneration(docId, generation);
    }

    /**
     * local只含当前文档有效代次；子块缺少合法父关系时不返回子正文。
     */
    private RecordDocument retrievalChunk(RecordDocument chunk, Map<String, RecordDocument> local) {
        if (chunk == null || "PARENT".equals(Values.text(chunk.data(), "chunkRole"))) return null;
        if (!"CHILD".equals(Values.text(chunk.data(), "chunkRole"))) return chunk;
        RecordDocument parent = local.get(Values.text(chunk.data(), "parentChunkId"));
        return parent != null && "PARENT".equals(Values.text(parent.data(), "chunkRole")) ? parent : null;
    }

    private Map<String, Object> resultItem(RecordDocument chunk, double score, String mode,
                                           List<Map<String, Object>> sources) {
        Map<String, Object> item = new LinkedHashMap<>(chunk.data()); item.put("score", score); item.put("retrievalMode", mode);
        Map<String, Object> source = new LinkedHashMap<>();
        source.put("documentId", Values.text(chunk.data(), "documentId"));
        source.put("fileId", Values.text(chunk.data(), "fileId"));
        source.put("version", Values.number(chunk.data(), "sourceVersion", 1));
        source.put("location", Values.text(chunk.data(), "location"));
        if (!sources.isEmpty()) {
            source.put("fileName", Values.text(sources.get(0), "fileName"));
            if (chunk.data().get("page") != null) source.put("page", chunk.data().get("page"));
        }
        item.put("source", source);
        return item;
    }

    private List<Map<String, Object>> attachmentSources(String resourceId, String documentId, long version) {
        return attachments == null ? List.of() : attachments.sources(resourceId, documentId, version).stream().map(support::map).toList();
    }

    private boolean retiredGlobal(String resourceId, String documentId, long version) {
        return attachments != null && attachments.retiredGlobal(resourceId, documentId, version);
    }

    /**
     * USE只提供引用定位，不通过业务原始URL绕过独立原文VIEW权限。
     */
    private List<Map<String, Object>> citationSources(List<Map<String, Object>> sources, boolean viewOriginal) {
        return sources.stream().map(source -> {
            Map<String, Object> citation = new LinkedHashMap<>();
            for (String field : List.of("kind", "projectId", "projectName", "stageCode", "stageName", "nodeName",
                    "externalId", "category", "fileName", "updatedAt")) {
                if (source.get(field) != null) citation.put(field, source.get(field));
            }
            if (viewOriginal && source.get("sourcePath") != null) citation.put("sourcePath", source.get("sourcePath"));
            return citation;
        }).toList();
    }

    private Map<String, Object> config(ExecutionScope scope, String id) {
        Map<String, Object> snapshot = scope.resources().get(id);
        if (snapshot == null || !"KNOWLEDGE".equals(Values.text(snapshot, "type")))
            throw new ApiException(400, "VALIDATION_FAILED", "当前资源不是知识空间或未绑定到执行范围");
        return resolvedConfig(Values.object(snapshot, "config"));
    }

    /** 默认连接取部署配置，显式自定义连接取冻结资源配置，不改写发布快照。 */
    private Map<String, Object> resolvedConfig(Map<String, Object> config) {
        return vectorSettings.resolve(config);
    }

    private void requireType(Actor actor, String id, String action, String type) {
        requireType(actor, id, action, type, null);
    }

    private void requireType(Actor actor, String id, String action, String type, ProjectAuthorization projectScope) {
        access.require(actor, id, action);
        if (!type.equals(Values.text(assets.getResource(id).data(), "type")))
            throw new ApiException(400, "VALIDATION_FAILED", "资源类型不是" + type);
        if ("KNOWLEDGE".equals(type)) requireKnowledgePolicyPermission(actor, id, projectScope);
    }

    private void requireKnowledgePolicyPermission(Actor actor, String resourceId, ProjectAuthorization projectScope) {
        Map<String, Object> config = Values.object(assets.getResource(resourceId).data(), "config");
        if (!KnowledgePolicy.configured(config)) return;
        if (policies == null) {
            if (KnowledgePolicy.resolve(config) == KnowledgePolicy.INVESTMENT_PROJECT_V1)
                throw new ApiException(503, "KNOWLEDGE_POLICY_UNAVAILABLE", "知识库策略服务不可用");
            return;
        }
        policies.requireProject(actor, config, projectScope);
    }

    private KnowledgeAuthorization knowledgeAuthorization(Actor actor, Map<String, Map<String, Object>> snapshots) {
        return knowledgeAuthorization(actor, snapshots, false);
    }

    private KnowledgeAuthorization knowledgeAuthorization(Actor actor, Map<String, Map<String, Object>> snapshots,
                                                          boolean timedInvestment) {
        if (policies == null) {
            boolean required = snapshots.values().stream().anyMatch(resource -> "KNOWLEDGE".equals(Values.text(resource, "type"))
                    && KnowledgePolicy.resolve(Values.object(resource, "config")) == KnowledgePolicy.INVESTMENT_PROJECT_V1);
            if (required) throw new ApiException(503, "KNOWLEDGE_POLICY_UNAVAILABLE", "知识库策略服务不可用");
            return KnowledgeAuthorization.none();
        }
        return timedInvestment ? policies.forScheduledInvestmentIndex(snapshots) : policies.forRun(actor, snapshots);
    }

    private void requireKnowledgeAuthorization(ExecutionScope scope, Map<String, Object> config) {
        if (KnowledgePolicy.resolve(config) == KnowledgePolicy.INVESTMENT_PROJECT_V1
                && !scope.knowledgeAuthorization().allowsProject(Values.text(config, "projectId")))
            throw new ApiException(403, "PROJECT_PERMISSION_DENIED", "当前Run没有该投资项目知识库的授权范围");
    }

    private void createJob(Actor actor, String resourceId, String docId, String id, String kind, Map<String, Object> details) {
        String now = Instant.now().toString();
        var job = new KnowledgeTypes.Job(id, resourceId, docId, actor.userId(), kind, "QUEUED", "QUEUED", 0, "", "", now, now, details);
        knowledge.createJob(id, actor.userId(), resourceId, support.map(job));
    }

    private void updateJob(String id, String status, String stage, String code, String error) {
        var record = knowledge.getJob(id);
        Map<String, Object> data = new LinkedHashMap<>(record.data()); data.put("status", status); data.put("stage", stage);
        if ("START".equals(stage)) data.put("attempts", Values.number(data, "attempts", 0) + 1);
        data.put("errorCode", code); data.put("error", error); data.put("updatedAt", Instant.now().toString());
        knowledge.saveJob(id, record.ownerId(), record.resourceId(), data);
        log.info("知识任务阶段 taskId={} documentId={} resourceId={} kind={} status={} stage={} attempts={} errorCode={} traceId={}",
                id, Values.text(data, "documentId"), record.resourceId(), Values.text(data, "kind"), status, stage,
                Values.number(data, "attempts", 0), code, id);
    }

    private void saveJobDetails(String id, Map<String, Object> details) {
        var job = knowledge.getJob(id);
        Map<String, Object> data = new LinkedHashMap<>(job.data()); data.put("details", details);
        knowledge.saveJob(id, job.ownerId(), job.resourceId(), data);
    }

    private List<Map<String, Object>> indexReferences(Map<String, Object> data) {
        List<Map<String, Object>> refs = new ArrayList<>();
        if (!Values.text(data, "collection").isBlank()) refs.add(Map.of("collection", Values.text(data, "collection"), "config", Values.object(data, "indexConfig")));
        Map<String, Object> previous = Values.object(data, "previousIndex");
        if (!previous.isEmpty()) refs.addAll(indexReferences(previous));
        return refs;
    }

    @SuppressWarnings("unchecked")
    private void deleteIndexes(Map<String, Object> details) {
        for (Map<String, Object> index : (List<Map<String, Object>>) details.getOrDefault("indexes", List.of())) {
            vectors.delete(Values.object(index, "config"), Values.text(index, "collection"));
            knowledge.markGenerationCleaned(Values.text(index, "collection"), Values.object(index, "config"));
        }
    }

    private Map<String, Object> activeIndex(Map<String, Object> data) {
        Map<String, Object> result = new LinkedHashMap<>(data);
        Map<String, Object> previous = Values.object(data, "previousIndex");
        if (Values.text(data, "collection").isBlank() && !previous.isEmpty()) result = new LinkedHashMap<>(previous);
        result.remove("previousIndex");
        return result;
    }

    private void schedulePendingCleanup(RecordDocument failedJob) {
        Map<String, Object> details = Values.object(failedJob.data(), "details");
        String collection = Values.text(details, "pendingCollection");
        if (collection.isBlank()) return;
        String documentId = Values.text(failedJob.data(), "documentId");
        if (knowledge.findDocument(documentId)
                .map(r -> collection.equals(Values.text(activeIndex(r.data()), "collection"))).orElse(false)) return;
        String cleanupId = failedJob.id() + ":cleanup";
        boolean unfinished = support.locked("knowledge-cleanup:" + failedJob.id(), () -> {
            var existing = knowledge.findJob(cleanupId);
            if (existing.isPresent()) return !"SUCCEEDED".equals(Values.text(existing.get().data(), "status"));
            String now = Instant.now().toString();
            var cleanup = new KnowledgeTypes.Job(cleanupId, failedJob.resourceId(), documentId, failedJob.ownerId(), "DELETE_INDEX",
                    "QUEUED", "QUEUED", 0, "", "", now, now,
                    Map.of("indexes", List.of(Map.of("collection", collection, "config", Values.object(details, "indexConfig")))));
            knowledge.createJob(cleanupId, failedJob.ownerId(), failedJob.resourceId(), support.map(cleanup));
            return true;
        });
        if (unfinished) submit(cleanupId);
    }

    private Map<String, Object> vectorConfig(Map<String, Object> config) {
        return KnowledgeVectorSettings.snapshot(config);
    }

    private static double number(Object value) { return value instanceof Number number ? number.doubleValue() : 0.0; }

    private static double lexical(String query, String text) {
        String haystack = text.toLowerCase(java.util.Locale.ROOT);
        String needle = query.toLowerCase(java.util.Locale.ROOT).strip();
        if (haystack.contains(needle)) return 1.0;
        Set<String> terms = new HashSet<>(List.of(needle.split("\\s+")));
        if (terms.size() == 1 && needle.length() > 1) {
            terms.clear(); for (int i = 0; i < needle.length() - 1; i++) terms.add(needle.substring(i, i + 2));
        }
        long matches = terms.stream().filter(haystack::contains).count();
        return terms.isEmpty() ? 0 : (double) matches / terms.size();
    }

}
