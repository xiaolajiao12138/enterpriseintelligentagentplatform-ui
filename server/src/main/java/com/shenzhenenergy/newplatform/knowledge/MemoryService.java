package com.shenzhenenergy.newplatform.knowledge;

import com.shenzhenenergy.newplatform.capabilities.ModelService;
import com.shenzhenenergy.newplatform.core.ApiException;
import com.shenzhenenergy.newplatform.core.PageRequest;
import com.shenzhenenergy.newplatform.core.PageResult;
import com.shenzhenenergy.newplatform.core.RecordDocument;
import com.shenzhenenergy.newplatform.persistence.memory.MemoryData;
import com.shenzhenenergy.newplatform.persistence.assets.AssetData;
import com.shenzhenenergy.newplatform.persistence.shared.PersistenceSupport;
import com.shenzhenenergy.newplatform.core.Values;
import com.shenzhenenergy.newplatform.identity.AccessService;
import com.shenzhenenergy.newplatform.identity.Actor;
import com.shenzhenenergy.newplatform.identity.ExecutionScope;
import com.shenzhenenergy.newplatform.identity.IdentityService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 个人长期记忆只接受显式保存和修改，遗忘即时清空正文并保留删除墓碑。 */
@Service
public class MemoryService {
    private static final Logger log = LoggerFactory.getLogger(MemoryService.class);
    private final MemoryData persistence;
    private final AssetData assets;
    private final PersistenceSupport support;
    private final AccessService access;
    private final IdentityService identity;
    private final ModelService models;
    private final QdrantGateway vectors;
    private final java.util.concurrent.ExecutorService worker = java.util.concurrent.Executors.newSingleThreadExecutor(task -> {
        Thread thread = new Thread(task, "personal-memory-vector"); thread.setDaemon(true); return thread;
    });
    private final java.util.concurrent.atomic.AtomicBoolean workerBusy = new java.util.concurrent.atomic.AtomicBoolean();
    private final String modelId;
    private final Map<String, Object> vectorConfig;

    /** 个人向量索引可选配置，未配置时明确保持文本记忆，不虚构语义索引。 */
    public MemoryService(MemoryData data, PersistenceSupport support, AssetData assets, AccessService access, IdentityService identity, ModelService models,
                         QdrantGateway vectors, @Value("${platform.memory.embedding-model-id:}") String modelId,
                         @Value("${platform.memory.qdrant-url:}") String qdrantUrl,
                         @Value("${platform.memory.qdrant-credential-ref:}") String credentialRef) {
        this.persistence = data; this.support = support; this.assets = assets; this.access = access; this.identity = identity; this.models = models; this.vectors = vectors;
        this.modelId = modelId;
        this.vectorConfig = Map.of("qdrantUrl", qdrantUrl, "qdrantCredentialRef", credentialRef);
    }

    /** 只列当前用户未遗忘的记忆，管理员也不能跨用户读取。 */
    public List<Map<String, Object>> list(Actor actor) {
        return persistence.listMemoriesByOwner(actor.userId()).stream()
                .map(this::publicData).toList();
    }

    /** 按本人活动记忆的正文和标签搜索，计数和分页不包含已遗忘正文。 */
    public Object list(Actor actor, PageRequest page, String q, String keyword, String tag, String status) {
        var query = memoryQuery(actor, page, q == null || q.isBlank() ? keyword : q, null, status); query.tag = tag;
        List<Map<String, Object>> items = persistence.queryMemories(query).stream().map(this::publicData).toList();
        return page == null ? items : PageResult.of(page, items, persistence.countMemories(query));
    }

    /** 显式保存个人记忆，文本持久化成功不等于向量索引完成。 */
    public Map<String, Object> create(Actor actor, Map<String, Object> input) {
        String id = Values.id();
        // 正文与补偿任务在同一个短事务提交，任务写入失败时不能留下永远QUEUED的孤行。
        return support.locked("memory:" + id, () -> {
            String now = Instant.now().toString();
            String text = requiredContent(input);
            var memory = new KnowledgeTypes.Memory(id, actor.userId(), text, Values.strings(input, "tags"),
                    FileService.hash(text.getBytes(StandardCharsets.UTF_8)), "ACTIVE", now, now);
            Map<String, Object> data = new LinkedHashMap<>(support.map(memory));
            data.put("contentRevisionToken", Values.id());
            data.put("indexStatus", indexConfigured() ? "QUEUED" : "NOT_CONFIGURED");
            persistence.createMemory( id, actor.userId(), "", data);
            if (indexConfigured()) enqueue(actor.userId(), id, "MEMORY_INDEX", Map.of("contentHash", memory.contentHash(), "contentUpdatedAt", Values.text(data, "contentRevisionToken")));
            return publicData(persistence.getMemory( id));
        });
    }

    /** 更正记忆时保留内容摘要审计，旧向量立即停止被当前记忆引用。 */
    public Map<String, Object> update(Actor actor, String id, Map<String, Object> input) {
        return support.locked("memory:" + id, () -> {
            RecordDocument previous = owned(actor, id);
            if (!"ACTIVE".equals(Values.text(previous.data(), "status"))) throw new ApiException(404, "NO_DATA", "记忆已遗忘");
            audit(previous, "EDIT");
            queueDeletion(previous);
            String text = requiredContent(input);
            var memory = new KnowledgeTypes.Memory(id, actor.userId(), text, Values.strings(input, "tags"),
                    FileService.hash(text.getBytes(StandardCharsets.UTF_8)), "ACTIVE", Values.text(previous.data(), "createdAt"), Instant.now().toString());
            Map<String, Object> data = new LinkedHashMap<>(support.map(memory)); data.put("contentRevisionToken", Values.id()); data.put("indexStatus", indexConfigured() ? "QUEUED" : "NOT_CONFIGURED");
            var saved = persistence.saveMemory( id, actor.userId(), "", data);
            if (indexConfigured()) enqueue(actor.userId(), id, "MEMORY_INDEX", Map.of("contentHash", memory.contentHash(), "contentUpdatedAt", Values.text(data, "contentRevisionToken")));
            return publicData(saved);
        });
    }

    /** 遗忘清空正文和标签；摘要及不可删除的审计墓碑支持后续向量清理。 */
    public void forget(Actor actor, String id) {
        support.locked("memory:" + id, () -> {
            RecordDocument previous = owned(actor, id);
            if ("FORGOTTEN".equals(Values.text(previous.data(), "status"))) return null;
            audit(previous, "FORGET"); queueDeletion(previous);
            Map<String, Object> tombstone = new LinkedHashMap<>();
            tombstone.put("id", id); tombstone.put("ownerId", actor.userId()); tombstone.put("content", "");
            tombstone.put("tags", List.of()); tombstone.put("contentHash", Values.text(previous.data(), "contentHash"));
            tombstone.put("status", "FORGOTTEN"); tombstone.put("createdAt", Values.text(previous.data(), "createdAt"));
            tombstone.put("updatedAt", Instant.now().toString()); tombstone.put("contentRevisionToken", Values.id()); tombstone.put("indexStatus", "DELETE_PENDING");
            persistence.saveMemory( id, actor.userId(), "", tombstone);
            finishForgetting(id);
            return null;
        });
    }

    /** 仅在本用户范围内召回显式保存记忆，未配置向量时明确标记关键词模式。 */
    public Map<String, Object> recall(Actor actor, String query, int topK) {
        if (indexConfigured()) return recallVectors(actor, query, Math.max(1, Math.min(topK, 50)));
        List<Map<String, Object>> items = new ArrayList<>();
        String needle = query == null ? "" : query.toLowerCase(java.util.Locale.ROOT);
        for (var memory : list(actor)) {
            if (Values.text(memory, "content").toLowerCase(java.util.Locale.ROOT).contains(needle)) items.add(memory);
        }
        return Map.of("items", items.stream().limit(Math.max(1, Math.min(topK, 50))).toList(), "mode", "KEYWORD",
                "message", "个人记忆向量未配置，使用按用户隔离的关键词匹配");
    }

    /** 同次召回只计算一次query向量；旧配置索引必须显式更新记忆后重建，不能混用向量空间。 */
    private Map<String, Object> recallVectors(Actor actor, String query, int topK) {
        ExecutionScope scope = access.scope(actor, Values.id(), modelId);
        long modelVersion = Values.number(scope.resources().get(modelId), "publishedVersion", 0);
        List<Map<String, Object>> indexed = persistence.listIndexedMemoriesByOwner(actor.userId()).stream().map(RecordDocument::data).toList();
        for (var memory : indexed) requireCompatibleIndex(memory, modelVersion, -1);
        List<Double> queryVector = models.embed(scope, modelId, List.of(query)).get(0);
        List<Map<String, Object>> candidates = new ArrayList<>();
        for (var memory : indexed) {
            requireCompatibleIndex(memory, modelVersion, queryVector.size());
            String id = Values.text(memory, "id");
            // 存储引用仅从当前用户的内部记录读取，不接受模型或HTTP传入集合名。
            var snapshot = persistence.getMemory( id);
            if (!sameIndex(snapshot, memory)) continue;
            String collection = Values.text(snapshot.data(), "collection");
            List<Map<String, Object>> hits;
            try {
                hits = vectors.searchMemory(Values.object(snapshot.data(), "indexConfig"), collection, queryVector, actor.userId(), id,
                        Values.text(memory, "contentHash"));
            } catch (ApiException failure) {
                // 编辑或遗忘可能已删除该代集合；只有记录已变更时才忽略过期查询，其余真实故障继续上抛。
                var fresh = persistence.findMemory( id);
                if (fresh.isPresent() && sameIndex(fresh.get(), memory)) throw failure;
                continue;
            }
            for (var hit : hits) {
                Map<String, Object> payload = Values.object(hit, "payload");
                if (!actor.userId().equals(Values.text(payload, "ownerId")) || !id.equals(Values.text(payload, "memoryId"))
                        || !Values.text(memory, "contentHash").equals(Values.text(payload, "contentHash"))) continue;
                if (!(hit.get("score") instanceof Number score) || !Double.isFinite(score.doubleValue()))
                    throw new ApiException(502, "DOWNSTREAM_INVALID_RESPONSE", "记忆向量检索未返回有效分数");
                Map<String, Object> candidate = new LinkedHashMap<>(memory);
                candidate.put("score", score.doubleValue()); candidates.add(candidate);
            }
        }
        List<Map<String, Object>> items = new ArrayList<>();
        // 所有远端请求结束后再次读取源记录，遗忘、编辑或索引切换后的旧候选不会进入最终结果。
        for (var candidate : candidates.stream().sorted(Comparator.comparingDouble(
                (Map<String, Object> item) -> ((Number) item.get("score")).doubleValue()).reversed()).toList()) {
            var fresh = persistence.findMemory( Values.text(candidate, "id"));
            if (fresh.isEmpty() || !actor.userId().equals(fresh.get().ownerId()) || !sameIndex(fresh.get(), candidate)) continue;
            Map<String, Object> item = publicData(fresh.get()); item.put("score", candidate.get("score"));
            items.add(item); if (items.size() >= topK) break;
        }
        return Map.of("items", items, "mode", "VECTOR", "modelId", modelId, "modelVersion", modelVersion,
                "message", "个人记忆使用真实Embedding和Qdrant召回，返回前复核用户及当前正文版本");
    }

    /** 只允许与当前发布模型、存储地址及向量维度一致的索引参与同次排序。 */
    private void requireCompatibleIndex(Map<String, Object> memory, long version, int dimensions) {
        var stored = persistence.getMemory( Values.text(memory, "id"));
        if (!sameIndex(stored, memory)) return;
        Map<String, Object> config = Values.object(stored.data(), "indexConfig");
        if (!modelId.equals(Values.text(memory, "indexModelId")) || version != Values.number(memory, "indexModelVersion", 0)
                || Values.number(memory, "indexDimensions", 0) < 1
                || dimensions > 0 && dimensions != Values.number(memory, "indexDimensions", 0)
                || !Values.text(vectorConfig, "qdrantUrl").equals(Values.text(config, "qdrantUrl")))
            throw new ApiException(409, "MEMORY_REINDEX_REQUIRED", "个人记忆索引配置已变化或缺少版本，请显式更新记忆以重建索引");
    }

    /** 数据库正文和索引版本是唯一准据，Qdrant中的旧点不能恢复已编辑或遗忘的记忆。 */
    private boolean sameIndex(RecordDocument record, Map<String, Object> snapshot) {
        return "ACTIVE".equals(Values.text(record.data(), "status")) && "INDEXED".equals(Values.text(record.data(), "indexStatus"))
                && record.ownerId().equals(Values.text(snapshot, "ownerId"))
                && Values.text(record.data(), "contentHash").equals(Values.text(snapshot, "contentHash"))
                && Values.text(record.data(), "contentRevisionToken").equals(Values.text(snapshot, "contentRevisionToken"))
                && Values.text(record.data(), "collection").equals(Values.text(snapshot, "collection"))
                && Values.text(record.data(), "indexModelId").equals(Values.text(snapshot, "indexModelId"))
                && Values.number(record.data(), "indexModelVersion", 0) == Values.number(snapshot, "indexModelVersion", 0)
                && Values.number(record.data(), "indexDimensions", 0) == Values.number(snapshot, "indexDimensions", 0);
    }

    /** 返回当前用户的向量任务，省略后台存储凭证引用和正文。 */
    public List<Map<String, Object>> jobs(Actor actor) {
        return persistence.listMemoryVectorJobsByOwner(actor.userId()).stream().map(r -> {
            Map<String, Object> data = new LinkedHashMap<>(r.data()); data.remove("details"); data.remove("config"); return data;
        }).toList();
    }

    /** 本人向量任务先按状态、操作和关键词筛选，再分页且继续隐藏后台配置。 */
    public Object jobs(Actor actor, PageRequest page, String q, String kind, String status) {
        var query = memoryQuery(actor, page, q, kind, status);
        List<Map<String, Object>> items = persistence.queryMemoryJobs(query).stream().map(record -> {
            Map<String, Object> value = new LinkedHashMap<>(record.data()); value.remove("details"); value.remove("config"); return value;
        }).toList();
        return page == null ? items : PageResult.of(page, items, persistence.countMemoryJobs(query));
    }

    private com.shenzhenenergy.newplatform.persistence.memory.MemoryMapper.CatalogQuery memoryQuery(Actor actor, PageRequest page, String q, String kind, String status) {
        var query = new com.shenzhenenergy.newplatform.persistence.memory.MemoryMapper.CatalogQuery();
        query.ownerId = actor.userId(); query.page = page; query.q = q; query.kind = kind; query.status = status;
        return query;
    }

    /** 单实例基线后台处理持久向量任务，失败保留退避重试，不影响普通记忆查看。 */
    @Scheduled(fixedDelayString = "${platform.memory.vector-worker-delay-ms:10000}")
    public void processVectorJobs() {
        if (!workerBusy.compareAndSet(false, true)) return;
        try { worker.execute(() -> { try { processCurrentJobs(); } finally { workerBusy.set(false); } }); }
        catch (java.util.concurrent.RejectedExecutionException e) { workerBusy.set(false); }
    }

    /** 启动恢复向量补偿任务，不自动重放个人对话或 Run。 */
    @jakarta.annotation.PostConstruct
    public void recoverVectorJobs() {
        for (var job : persistence.listRunningMemoryVectorJobs()) {
            Map<String, Object> data = new LinkedHashMap<>(job.data()); data.put("status", "QUEUED");
            persistence.saveMemoryVectorJob( job.id(), job.ownerId(), "", data);
        }
    }

    /** 仅关闭本模块负责的后台任务线程。 */
    @jakarta.annotation.PreDestroy
    public void close() { worker.shutdownNow(); }

    private void processCurrentJobs() {
        long now = System.currentTimeMillis();
        for (var job : persistence.listDueMemoryVectorJobs(Instant.now())) {
            if (!List.of("QUEUED", "FAILED").contains(Values.text(job.data(), "status"))) continue;
            Map<String, Object> state = new LinkedHashMap<>(job.data());
            try {
                state.put("status", "RUNNING"); state.put("attempts", Values.number(state, "attempts", 0) + 1);
                persistence.saveMemoryVectorJob( job.id(), job.ownerId(), "", state);
                if ("MEMORY_DELETE".equals(Values.text(state, "kind"))) {
                    Map<String, Object> details = Values.object(state, "details");
                    vectors.delete(Values.object(details, "config"), Values.text(details, "collection"));
                } else indexMemory(job);
                state = new LinkedHashMap<>(persistence.getMemoryVectorJob( job.id()).data());
                state.put("status", "SUCCEEDED"); state.put("error", ""); state.put("errorCode", ""); state.put("updatedAt", Instant.now().toString());
                persistence.saveMemoryVectorJob( job.id(), job.ownerId(), "", state);
                finishForgetting(Values.text(state, "memoryId"));
            } catch (Exception e) {
                state = new LinkedHashMap<>(persistence.getMemoryVectorJob( job.id()).data());
                state.put("status", "FAILED"); state.put("errorCode", "MEMORY_VECTOR_FAILED");
                state.put("error", e instanceof ApiException ? e.getMessage() : e.getClass().getSimpleName());
                state.put("nextAttemptAt", now + Math.min(3600000, 30000L * Values.number(state, "attempts", 1)));
                state.put("updatedAt", Instant.now().toString()); persistence.saveMemoryVectorJob( job.id(), job.ownerId(), "", state);
                log.error("记忆向量任务失败 taskId={} recordId={} stage=VECTOR lastSuccess=文本保存 errorCode=MEMORY_VECTOR_FAILED errorType={} reason={} traceId={}",
                        job.id(), Values.text(state, "memoryId"), e.getClass().getSimpleName(), e.getMessage(), job.id(), e);
            }
        }
    }

    private void indexMemory(RecordDocument job) {
        String id = Values.text(job.data(), "memoryId");
        var found = persistence.findMemory(id);
        String expected = Values.text(Values.object(job.data(), "details"), "contentHash");
        String token = Values.text(Values.object(job.data(), "details"), "contentUpdatedAt");
        if (found.isEmpty() || !matchesContent(found.get(), job.ownerId(), expected, token)) {
            // 旧任务即使已经写过集合，也只能创建清理任务，绝不从任务重建正文。
            enqueueCleanup(job.ownerId(), id, job.data());
            return;
        }
        var current = found.get();
        if ("INDEXED".equals(Values.text(current.data(), "indexStatus"))
                && !Values.text(job.data(), "collection").isBlank()
                && Values.text(current.data(), "collection").equals(Values.text(job.data(), "collection"))) return;
        Actor actor = identity.actor(job.ownerId());
        var scope = access.scope(actor, job.id(), modelId);
        long modelVersion = Values.number(scope.resources().get(modelId), "publishedVersion", 0);
        List<Double> vector = models.embed(scope, modelId, List.of(Values.text(current.data(), "content"))).get(0);
        // 每次重试使用独立落点，先为上一次部分写入持久化清理，再冻结本次真实配置。
        Map<String, Object> latest = persistence.getMemoryVectorJob(job.id()).data();
        String collection = "newplatform_memory_" + job.id().replace("-", "_") + "_" + Values.number(latest, "attempts", 1);
        Map<String, Object> state = new LinkedHashMap<>(latest);
        state.put("collection", collection); state.put("config", vectorConfig);
        state.put("contentHash", expected); state.put("contentUpdatedAt", token); state.put("contentRevisionToken", token);
        state.put("indexModelId", modelId); state.put("indexModelVersion", modelVersion); state.put("indexDimensions", vector.size());
        String revisionId = assets.resolvePublishedRevisionId(modelId, modelVersion);
        if (revisionId != null) state.put("indexRevisionId", revisionId);
        support.locked("memory:" + id, () -> {
            enqueueCleanup(job.ownerId(), id, latest);
            persistence.saveMemoryVectorJob(job.id(), job.ownerId(), "", state);
            return null;
        });
        vectors.create(vectorConfig, collection, vector.size());
        vectors.upsert(vectorConfig, collection, List.of(Map.of("id", id, "vector", vector,
                "payload", Map.of("ownerId", actor.userId(), "memoryId", id, "contentHash", expected))));
        support.locked("memory:" + id, () -> {
            var fresh = persistence.findMemory(id);
            if (fresh.isPresent() && matchesContent(fresh.get(), actor.userId(), expected, token)) {
                Map<String, Object> data = new LinkedHashMap<>(fresh.get().data()); data.put("indexStatus", "INDEXED");
                data.put("collection", collection); data.put("indexConfig", vectorConfig);
                data.put("indexModelId", modelId); data.put("indexModelVersion", modelVersion); data.put("indexDimensions", vector.size());
                if (revisionId != null) data.put("indexRevisionId", revisionId);
                persistence.saveMemory(id, fresh.get().ownerId(), "", data);
            } else enqueueCleanup(actor.userId(), id, state);
            return null;
        });
    }

    /** 同时比较主体、有效业务状态、hash及独立修订，防止A→B→A误接纳旧任务。 */
    private boolean matchesContent(RecordDocument memory, String owner, String hash, String token) {
        return owner.equals(memory.ownerId()) && "ACTIVE".equals(Values.text(memory.data(), "status"))
                && !token.isBlank() && hash.equals(Values.text(memory.data(), "contentHash"))
                && token.equals(Values.text(memory.data(), "contentRevisionToken"));
    }

    private void queueDeletion(RecordDocument memory) {
        enqueueCleanup(memory.ownerId(), memory.id(), memory.data());
        for (var job : persistence.listMemoryVectorJobsByMemory(memory.id())) {
            if ("MEMORY_INDEX".equals(Values.text(job.data(), "kind"))) enqueueCleanup(memory.ownerId(), memory.id(), job.data());
        }
    }

    /** 清理任务固定实际集合、连接和模型信息，不保存任何旧正文或标签。 */
    private void enqueueCleanup(String owner, String memoryId, Map<String, Object> indexed) {
        if (Values.text(indexed, "collection").isBlank()) return;
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("collection", Values.text(indexed, "collection"));
        details.put("config", indexed.containsKey("config") ? Values.object(indexed, "config") : Values.object(indexed, "indexConfig"));
        for (String field : List.of("indexModelId", "indexRevisionId", "indexModelVersion", "indexDimensions"))
            if (indexed.containsKey(field)) details.put(field, indexed.get(field));
        enqueue(owner, memoryId, "MEMORY_DELETE", details);
    }

    private void enqueue(String ownerId, String memoryId, String kind, Map<String, Object> details) {
        String id = Values.id(); Map<String, Object> data = new LinkedHashMap<>();
        data.put("id", id); data.put("memoryId", memoryId); data.put("kind", kind); data.put("status", "QUEUED");
        data.put("attempts", 0); data.put("details", details); data.put("createdAt", Instant.now().toString());
        persistence.createMemoryVectorJob( id, ownerId, "", data);
    }

    private void finishForgetting(String memoryId) {
        support.locked("memory:" + memoryId, () -> {
            var found = persistence.findMemory(memoryId);
            if (found.isEmpty()) return null;
            var memory = found.get();
            if (!"FORGOTTEN".equals(Values.text(memory.data(), "status"))) return null;
            boolean pending = persistence.listMemoryVectorJobsByMemory(memoryId).stream()
                    .anyMatch(job -> memoryId.equals(Values.text(job.data(), "memoryId")) && !"SUCCEEDED".equals(Values.text(job.data(), "status")));
            if (!pending) {
                Map<String, Object> data = new LinkedHashMap<>(memory.data()); data.put("indexStatus", "DELETED");
                persistence.saveMemory( memory.id(), memory.ownerId(), "", data);
            }
            return null;
        });
    }

    private void audit(RecordDocument memory, String action) {
        String id = Values.id();
        persistence.createMemoryAudit( id, memory.ownerId(), "", Map.of("id", id, "memoryId", memory.id(), "action", action,
                "contentHash", Values.text(memory.data(), "contentHash"), "timestamp", Instant.now().toString()));
    }

    private RecordDocument owned(Actor actor, String id) {
        var memory = persistence.getMemory( id);
        if (!actor.userId().equals(memory.ownerId())) throw new ApiException(404, "NO_DATA", "记忆不存在");
        return memory;
    }

    private Map<String, Object> publicData(RecordDocument record) {
        Map<String, Object> data = new LinkedHashMap<>(record.data()); data.remove("indexConfig"); data.remove("collection"); data.remove("contentRevisionToken"); data.remove("contentUpdatedAt"); return data;
    }

    private boolean indexConfigured() { return !modelId.isBlank() && !Values.text(vectorConfig, "qdrantUrl").isBlank(); }

    private String requiredContent(Map<String, Object> input) {
        String text = Values.text(input, "content");
        if (text.isBlank()) throw new ApiException(400, "VALIDATION_FAILED", "记忆正文不能为空");
        return text;
    }
}
