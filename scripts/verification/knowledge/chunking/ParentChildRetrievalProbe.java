package com.shenzhenenergy.newplatform.knowledge;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.shenzhenenergy.newplatform.capabilities.ModelService;
import com.shenzhenenergy.newplatform.core.ApiException;
import com.shenzhenenergy.newplatform.core.RecordDocument;
import com.shenzhenenergy.newplatform.core.Values;
import com.shenzhenenergy.newplatform.identity.AccessService;
import com.shenzhenenergy.newplatform.identity.Actor;
import com.shenzhenenergy.newplatform.identity.ExecutionScope;
import com.shenzhenenergy.newplatform.identity.IdentityService;
import com.shenzhenenergy.newplatform.knowledge.storage.MaterializedFile;
import com.shenzhenenergy.newplatform.persistence.assets.AssetData;
import com.shenzhenenergy.newplatform.persistence.knowledge.KnowledgeData;
import com.shenzhenenergy.newplatform.persistence.knowledge.KnowledgeMapper;
import com.shenzhenenergy.newplatform.persistence.knowledge.KnowledgeRows.*;
import com.shenzhenenergy.newplatform.persistence.shared.DomainRow;
import java.lang.reflect.Proxy;
import com.shenzhenenergy.newplatform.persistence.shared.PersistenceSupport;
import com.shenzhenenergy.newplatform.persistence.shared.TransactionMapper;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/** 真实KnowledgeService公开search/retryDocument链路，只有外部协作者使用合成内存替身。 */
public final class ParentChildRetrievalProbe {
    private static final String RESOURCE = "fixture-knowledge", DOCUMENT = "fixture-document", GENERATION = "fixture-generation";
    private static final Actor ACTOR = new Actor("fixture-owner", "合成用户", List.of(), List.of());
    private static Path output;
    private static int passed, failed, checks;

    public static void main(String[] args) throws Exception {
        output = Path.of(args[0]);
        boolean legacy = args.length > 1 && "legacy".equals(args[1]);
        // 入口前置条件，防止旧Data丢失角色后把夹具缺陷误算为服务RED。
        try (Fixture f = new Fixture(true)) {
            f.parent("projection-parent", "父正文", 1, "page:1");
            f.child("projection-child", "projection-parent", "子正文");
            equal("PARENT", f.data.delegate.getChunk("projection-parent").data().get("chunkRole"), "fixture parent role projection");
            equal("CHILD", f.data.delegate.getChunk("projection-child").data().get("chunkRole"), "fixture child role projection");
            equal("projection-parent", f.data.delegate.getChunk("projection-child").data().get("parentChunkId"), "fixture child relation projection");
            System.out.println("FIXTURE_READY real KnowledgeData projects PARENT/CHILD and parentChunkId");
        }
        test("vector child resolves parent text and source", ParentChildRetrievalProbe::vectorParent);
        test("vector siblings deduplicate by highest score", ParentChildRetrievalProbe::siblings);
        test("rerank receives unique parents", ParentChildRetrievalProbe::rerank);
        test("keyword scores child and returns parent", ParentChildRetrievalProbe::keyword);
        test("orphan and foreign relations never expose children", ParentChildRetrievalProbe::invalidRelations);
        test("stale vector IDs and direct parent hits are excluded", ParentChildRetrievalProbe::staleAndDirectParent);
        test("legacy chunks preserve behavior", ParentChildRetrievalProbe::legacy);
        test("topK counts parents and bounds child candidates", ParentChildRetrievalProbe::topK);
        test("permission is rechecked before returning", ParentChildRetrievalProbe::permissions);
        if (!legacy) {
            test("index persists parent child rows and embeds only children", () -> index("PARENT_CHILD"));
            for (String strategy : List.of("GENERAL", "RECURSIVE", "HEADING"))
                test("index preserves " + strategy + " IDs and vectors", () -> index(strategy));
            test("Docling retry resumes unfinished tasks and renews terminal tasks", ParentChildRetrievalProbe::doclingRetry);
            test("Docling unknown submission blocks duplicate work", ParentChildRetrievalProbe::doclingUnknown);
            test("Docling task is retained when permission is revoked after submission", ParentChildRetrievalProbe::doclingRevoked);
        }
        System.out.printf("PARENT_CHILD_RETRIEVAL_PROBE passed=%d failed=%d checks=%d mode=%s%n", passed, failed, checks, legacy ? "legacy" : "green");
        if (failed > 0) System.exit(1);
    }

    private static void vectorParent() throws Exception {
        try (Fixture f = new Fixture(true)) {
            f.parent("p1", "完整父正文：采购流程及审批要求", 4, "page:4:chars:0-120");
            f.child("c1", "p1", "采购流程"); f.vectors.hits = List.of(hit("c1", .83));
            var items = f.search("采购", 5); equal(1, items.size(), "one parent");
            var item = items.getFirst(); equal("p1", item.get("id"), "child hit must resolve parent ID");
            equal("完整父正文：采购流程及审批要求", item.get("text"), "parent context");
            equal(4, item.get("page"), "parent page"); equal("page:4:chars:0-120", item.get("location"), "parent location");
            equal(Map.of("documentId", DOCUMENT, "fileId", "fixture-file", "version", 1L,
                    "location", "page:4:chars:0-120"), item.get("source"), "parent source");
            equal(.83, item.get("score"), "child score"); equal("PARENT", item.get("chunkRole"), "parent role");
        }
    }

    private static void siblings() throws Exception {
        try (Fixture f = new Fixture(true)) {
            f.parent("p1", "父一", 1, "page:1"); f.parent("p2", "父二", 2, "page:2");
            f.child("c1", "p1", "子一"); f.child("c2", "p1", "子二"); f.child("c3", "p2", "子三");
            f.vectors.hits = List.of(hit("c1", .2), hit("c2", .9), hit("c3", .8));
            var items = f.search("查询", 2); equal(List.of("p1", "p2"), ids(items), "unique parents ordered by best child");
            equal(.9, items.getFirst().get("score"), "highest sibling score retained");
        }
    }

    private static void rerank() throws Exception {
        try (Fixture f = new Fixture(true)) {
            f.config.put("rerankModelId", "fixture-rerank");
            f.parent("p1", "父一完整上下文", 1, "page:1"); f.parent("p2", "父二完整上下文", 2, "page:2");
            f.child("c1", "p1", "子一"); f.child("c2", "p1", "子二"); f.child("c3", "p2", "子三");
            f.vectors.hits = List.of(hit("c1", .9), hit("c2", .8), hit("c3", .7));
            var items = f.search("查询", 2);
            equal(List.of("父一完整上下文", "父二完整上下文"), f.models.rerankTexts, "rerank input is unique parent context");
            equal(List.of("p2", "p1"), ids(items), "rerank output is parent order");
            equal(.99, items.getFirst().get("rerankScore"), "parent rerank score");
        }
    }

    private static void keyword() throws Exception {
        try (Fixture f = new Fixture(false)) {
            f.parent("p1", "采购父上下文", 1, "page:1"); f.child("c1", "p1", "采购审批"); f.child("c2", "p1", "采购规范");
            f.parent("p2", "采购只在父正文中出现", 2, "page:2"); f.child("c3", "p2", "完全无关");
            var items = f.search("采购", 5); equal(List.of("p1"), ids(items), "score only children and merge parents");
            equal("采购父上下文", items.getFirst().get("text"), "keyword result parent text");
            equal("KEYWORD", items.getFirst().get("retrievalMode"), "keyword mode");
        }
    }

    private static void invalidRelations() throws Exception {
        for (boolean vector : List.of(true, false)) {
            try (Fixture f = new Fixture(vector)) {
                f.child("orphan", "missing", "needle private child");
                for (String mismatch : List.of("generation", "documentId", "resourceId", "sourceVersion", "chunkRole")) {
                    String parentId = "foreign-" + mismatch, childId = "child-" + mismatch;
                    var parent = f.parent(parentId, "forbidden parent", 1, "page:1");
                    parent.put(mismatch, mismatch.equals("sourceVersion") ? 2L : mismatch.equals("chunkRole") ? "CHILD" : "foreign");
                    f.data.replaceChunk(parentId, parent);
                    f.child(childId, parentId, "needle private child");
                }
                f.vectors.hits = f.data.allChunks().stream().filter(r -> r.id().equals("orphan") || r.id().startsWith("child-"))
                        .map(r -> hit(r.id(), .9)).toList();
                equal(List.of(), f.search("needle", 50), "invalid relations never expose child text in " + (vector ? "vector" : "keyword"));
            }
        }
    }

    private static void staleAndDirectParent() throws Exception {
        try (Fixture f = new Fixture(true)) {
            f.parent("p1", "父正文", 1, "page:1"); f.child("c1", "p1", "子正文");
            f.vectors.hits = List.of(hit("p1", 1), hit("old-generation-id", .9));
            equal(List.of(), f.search("查询", 5), "parent has no vector and stale IDs are discarded");
        }
    }

    private static void legacy() throws Exception {
        for (boolean vector : List.of(true, false)) {
            try (Fixture f = new Fixture(vector)) {
                f.data.replaceChunk("legacy", chunk("legacy", "legacy needle text", null, null, 3, "page:3"));
                f.vectors.hits = List.of(hit("legacy", .7));
                var items = f.search("needle", 1); equal(List.of("legacy"), ids(items), "legacy chunk retained");
                equal("legacy needle text", items.getFirst().get("text"), "legacy text retained");
                if (vector) equal(1, f.vectors.requestedTopK, "legacy candidate limit retained");

                // 修改当前策略不改变尚未重建的活动索引，也不能把旧普通块冒充父块。
                f.config.put("chunkStrategy", "PARENT_CHILD");
                f.data.replaceChunk("legacy-second", chunk("legacy-second", "need only", null, null, 4, "page:4"));
                f.vectors.hits = List.of(hit("legacy", .7), hit("legacy-second", .6));
                items = f.search("needle", 1);
                equal(List.of("legacy"), ids(items), "pending rebuild preserves old ordinary result and topK");
                equal("legacy needle text", items.getFirst().get("text"), "pending rebuild preserves old text");
                equal(null, items.getFirst().get("chunkRole"), "old ordinary result is not labeled as parent");
                equal(null, items.getFirst().get("parentChunkId"), "old ordinary result has no fabricated parent");
                equal(vector ? 1 : 0, f.vectors.requestedTopK, "pending rebuild preserves ordinary vector candidate limit or keyword path");
            }
        }
    }

    private static void topK() throws Exception {
        try (Fixture f = new Fixture(true)) {
            for (int p = 1; p <= 3; p++) {
                f.parent("p" + p, "父正文" + p, p, "page:" + p);
                f.child("c" + p, "p" + p, "子正文" + p);
            }
            f.child("c1b", "p1", "子一乙"); f.child("c1c", "p1", "子一丙");
            f.vectors.hits = List.of(hit("c1", 1), hit("c1b", .9), hit("c1c", .8), hit("c2", .7), hit("c3", .6));
            equal(List.of("p1", "p2"), ids(f.search("查询", 2)), "topK is a parent count");
            equal(6, f.vectors.requestedTopK, "bounded expansion for child candidates");
            equal(1, f.search("查询", 0).size(), "minimum topK one");
            f.search("查询", 999); equal(150, f.vectors.requestedTopK, "maximum topK fifty, candidates at most 150");
        }
    }

    private static void permissions() throws Exception {
        try (Fixture f = new Fixture(true)) {
            f.parent("p", "父正文", 1, "page:1"); f.child("c", "p", "子正文"); f.vectors.hits = List.of(hit("c", .8));
            f.access.denyAfter = 2;
            try { f.search("查询", 2); throw new AssertionError("revoked permission was accepted"); }
            catch (ApiException e) { equal("PERMISSION_DENIED", e.code(), "permission recheck"); }
        }
    }

    private static void index(String strategy) throws Exception {
        try (Fixture f = new Fixture(true)) {
            f.config.put("chunkStrategy", strategy); f.config.put("chunkSize", 64); f.config.put("chunkOverlap", 12);
            f.config.put("parentChunkSize", 180);
            f.segments = List.of(new KnowledgeTypes.Segment(7, "page:7", "采购审批制度。".repeat(85)));
            var job = f.service.retryDocument(ACTOR, RESOURCE, DOCUMENT);
            String jobId = String.valueOf(job.get("id"));
            long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(10);
            while (!List.of("SUCCEEDED", "FAILED").contains(Values.text(f.data.getJob(jobId).data(), "status")) && System.nanoTime() < deadline)
                Thread.sleep(10);
            equal("SUCCEEDED", Values.text(f.data.getJob(jobId).data(), "status"), "real async index succeeded");
            var rows = f.data.chunksByGeneration(DOCUMENT, jobId);
            equal(rows.size(), ((Number) f.data.getDocument(DOCUMENT).data().get("chunkCount")).intValue(), "chunkCount includes all persisted rows");
            equal((long) rows.size(), rows.stream().map(r -> r.data().get("ordinal")).distinct().count(), "all generation ordinals unique");
            List<RecordDocument> parents = rows.stream().filter(r -> "PARENT".equals(Values.text(r.data(), "chunkRole"))).toList();
            List<RecordDocument> children = rows.stream().filter(r -> "CHILD".equals(Values.text(r.data(), "chunkRole"))).toList();
            var settings = Values.object(f.data.getDocument(DOCUMENT).data(), "indexSettings");
            equal(strategy, settings.get("chunkStrategy"), "active generation strategy snapshot");
            System.out.printf("INDEX_ROWS strategy=%s total=%d parents=%d children=%d embeddings=%d vectors=%d%n",
                    strategy, rows.size(), parents.size(), children.size(), f.models.embeddedTexts.size(), f.vectors.upsertedIds.size());
            if ("PARENT_CHILD".equals(strategy)) {
                check(!parents.isEmpty() && children.size() > parents.size(), "real plan persisted parents and children");
                equal(children.size(), f.models.embeddedTexts.size(), "only children embedded");
                equal(children.stream().map(RecordDocument::id).sorted().toList(), f.vectors.upsertedIds.stream().sorted().toList(), "only child vectors upserted");
                equal(180, settings.get("parentChunkSize"), "parent size active snapshot");
                equal(180, f.data.generations.get(f.data.delegate.generationId(DOCUMENT, jobId)).parentChunkSize, "parent size generation snapshot");
                for (var child : children) {
                    var parent = f.data.delegate.findChunk(Values.text(child.data(), "parentChunkId")).orElse(null);
                    check(parent != null && "PARENT".equals(Values.text(parent.data(), "chunkRole")), "child references persisted parent");
                    check(Values.text(parent.data(), "text").contains(Values.text(child.data(), "text")), "child belongs to parent context");
                }
            } else {
                equal(0, parents.size() + children.size(), "old strategies remain untyped");
                equal(rows.size(), f.models.embeddedTexts.size(), "ordinary chunks all embedded");
                equal(false, settings.containsKey("parentChunkSize"), "ordinary snapshots omit parent size");
                for (int i = 0; i < rows.size(); i++) {
                    equal(UUID.nameUUIDFromBytes((DOCUMENT + ":" + jobId + ":" + i).getBytes(StandardCharsets.UTF_8)).toString(), rows.get(i).id(), "stable old UUID algorithm");
                    equal(i, rows.get(i).data().get("ordinal"), "generation ordinal");
                }
            }
        }
    }

    private static Map<String, Object> chunk(String id, String text, String role, String parent, int page, String location) {
        var row = new LinkedHashMap<String, Object>();
        row.put("id", id); row.put("resourceId", RESOURCE); row.put("documentId", DOCUMENT); row.put("fileId", "fixture-file");
        row.put("sourceVersion", 1L); row.put("generation", GENERATION); row.put("ordinal", 0); row.put("page", page);
        row.put("location", location); row.put("text", text);
        if (role != null) row.put("chunkRole", role);
        if (parent != null) row.put("parentChunkId", parent);
        return row;
    }

    private static Map<String, Object> doclingState(String state) {
        return Map.of("engine", "DOCLING", "state", state, "taskId", "synthetic-docling-task",
                "endpoint", "http://127.0.0.1:1/gateway", "options", Map.of("do_ocr", true));
    }

    private static void doclingRetry() throws Exception {
        for (String state : List.of("SUBMITTED", "started", "success", "RESULT_READ", "failure", "partial_success", "skipped", "DOCLING_TASK_MISSING", "DOCLING_RESULT_MISSING")) {
            try (Fixture f = new Fixture(true)) {
                var previous = doclingState(state);
                f.data.delegate.createJob(GENERATION, ACTOR.userId(), RESOURCE, Map.of("kind", "INDEX", "documentId", DOCUMENT,
                        "status", "INTERRUPTED", "stage", "DOCLING_POLL", "details", Map.of("parser", previous)));
                f.parserProgress = doclingState("RESULT_READ");
                f.segments = List.of(new KnowledgeTypes.Segment(null, "docling:section:1", "合成恢复正文"));
                String id = Values.text(f.service.retryDocument(ACTOR, RESOURCE, DOCUMENT), "id");
                awaitJob(f, id);
                equal("SUCCEEDED", Values.text(f.data.getJob(id).data(), "status"), "retry " + state);
                equal(List.of("SUBMITTED", "started", "success").contains(state) ? previous : Map.of(), f.parserPrevious, "original task resume policy " + state);
                equal(f.parserProgress, Values.object(Values.object(f.data.getJob(id).data(), "details"), "parser"), "progress survives index stage updates " + state);
            }
        }
    }

    private static void doclingUnknown() throws Exception {
        for (String state : List.of("SUBMITTING", "UNKNOWN")) {
            try (Fixture f = new Fixture(true)) {
                var unknown = new LinkedHashMap<>(doclingState(state)); unknown.remove("taskId");
                f.data.delegate.createJob(GENERATION, ACTOR.userId(), RESOURCE, Map.of("kind", "INDEX", "documentId", DOCUMENT,
                        "status", "INTERRUPTED", "stage", "DOCLING_SUBMIT", "details", Map.of("parser", unknown)));
                try { f.service.retryDocument(ACTOR, RESOURCE, DOCUMENT); throw new AssertionError("unknown submission was repeated"); }
                catch (ApiException error) { equal("DOCLING_SUBMISSION_UNKNOWN", error.code(), "ambiguous submit rejected"); }
                equal(1, f.data.jobs.size(), "unknown submit creates no replacement job");
            }
        }
    }

    private static void doclingRevoked() throws Exception {
        try (Fixture f = new Fixture(true)) {
            f.parserProgress = doclingState("SUBMITTED");
            f.beforeParserProgress = () -> f.access.denyAfter = 0;
            String id = Values.text(f.service.retryDocument(ACTOR, RESOURCE, DOCUMENT), "id");
            awaitJob(f, id);
            equal("FAILED", Values.text(f.data.getJob(id).data(), "status"), "revoked submission must stop processing");
            equal("PERMISSION_DENIED", Values.text(f.data.getJob(id).data(), "errorCode"), "permission rejection preserved");
            equal("synthetic-docling-task", Values.text(Values.object(Values.object(f.data.getJob(id).data(), "details"), "parser"), "taskId"), "accepted task ID remains available for diagnosis");
            equal(0, f.models.embeddedTexts.size(), "revoked processing never embeds");
        }
    }

    private static void awaitJob(Fixture f, String id) throws InterruptedException {
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(10);
        while (!List.of("SUCCEEDED", "FAILED").contains(Values.text(f.data.getJob(id).data(), "status")) && System.nanoTime() < deadline)
            Thread.sleep(10);
    }

    private static Map<String, Object> hit(String id, double score) { return Map.of("id", id, "score", score); }
    private static List<Object> ids(List<Map<String, Object>> items) { return items.stream().map(i -> i.get("id")).toList(); }
    private static RecordDocument record(String kind, String id, Map<String, Object> data) {
        return new RecordDocument(kind, id, ACTOR.userId(), RESOURCE, new LinkedHashMap<>(data), 1, "2026-11-05T00:00:00Z", "2026-11-05T00:00:00Z");
    }

    private static final class Fixture implements AutoCloseable {
        final Map<String, Object> config = new LinkedHashMap<>(Map.of("embeddingModelId", "fixture-model", "keywordFallback", true));
        final MemoryKnowledge data;
        final StubModels models = new StubModels();
        final StubVectors vectors = new StubVectors();
        final StubAccess access = new StubAccess();
        final KnowledgeService service;
        List<KnowledgeTypes.Segment> segments = List.of();
        Map<String, Object> parserPrevious = Map.of(), parserProgress = Map.of("engine", "TEXT", "state", "RESULT_READ");
        Runnable beforeParserProgress = () -> { };

        Fixture(boolean vector) throws Exception {
            var transaction = new TransactionTemplate() {
                @Override public <T> T execute(TransactionCallback<T> callback) { return callback.doInTransaction(new SimpleTransactionStatus()); }
            };
            var locks = new TransactionMapper() { public void lock(long key) { } public String currentSchema() { return "fixture"; } };
            var support = new PersistenceSupport(new ObjectMapper(), locks, transaction);
            var settings = new KnowledgeVectorSettings("QDRANT", vector ? "http://127.0.0.1:1" : "", "", "", "", "", null);
            access.fixture = this;
            var assets = new AssetData(support, null, null, null, null, null, null, null, null, null, null, null,
                    null, null, null, null, null, null, null, null, null, null, null) {
                @Override public RecordDocument getResource(String id) { return record("resource", id, Map.of("type", "KNOWLEDGE")); }
                @Override public String resolvePublishedRevisionId(String id, long version) { return "fixture-revision"; }
            };
            data = new MemoryKnowledge(support, assets);
            var identity = new IdentityService(null, null, null, null, "disabled", "") {
                @Override public Actor actor(String id) { return ACTOR; }
            };
            var file = new FileService(null, support, access, output.toString(), 100000, null, null, data.delegate) {
                @Override public MaterializedFile openSource(String id) { return new MaterializedFile(output.resolve("synthetic-input.txt"), false); }
                @Override public KnowledgeTypes.FileEntry entry(String id) {
                    return new KnowledgeTypes.FileEntry(id, "synthetic-input.txt", 0, "text/plain", "fixture-sha", ACTOR.userId(), "", "", "", null);
                }
            };
            var parser = new DocumentParser(100000) {
                @Override public List<KnowledgeTypes.Segment> parse(Path path, boolean headings) { return segments; }
            };
            var knowledgeParser = new KnowledgeDocumentParser(org.springframework.web.reactive.function.client.WebClient.builder(),
                    new ObjectMapper(), new DoclingSettings("", "", 1, 1, 1, true, false, "auto", List.of(), true, "accurate"), 100000) {
                @Override public List<KnowledgeTypes.Segment> parse(Path path, String name, String mime, boolean headings,
                        Map<String, Object> previous, Runnable authorize, java.util.function.Consumer<Map<String, Object>> progress) {
                    parserPrevious = previous;
                    beforeParserProgress.run();
                    progress.accept(parserProgress);
                    authorize.run();
                    return segments;
                }
            };
            service = new KnowledgeService(support, assets, data.delegate, access, identity, file, parser, models, vectors, null, 1, 8, settings, knowledgeParser);
            var doc = new LinkedHashMap<String, Object>(Map.of("id", DOCUMENT, "fileId", "fixture-file", "sourceVersion", 1L,
                    "jobId", GENERATION, "activeGeneration", GENERATION, "status", "INDEXED", "embeddingModelId", "fixture-model",
                    "embeddingModelVersion", 1L, "indexConfig", Map.of("qdrantUrl", "http://127.0.0.1:1")));
            doc.put("collection", vector ? "newplatform_k_fixture" : "");
            data.saveDocument(DOCUMENT, ACTOR.userId(), RESOURCE, doc);
        }

        ExecutionScope scope() {
            return new ExecutionScope(ACTOR, "fixture-run", RESOURCE, Map.of(RESOURCE, Map.of("type", "KNOWLEDGE", "config", config),
                    "fixture-model", Map.of("type", "MODEL", "publishedVersion", 1L)));
        }
        Map<String, Object> parent(String id, String text, int page, String location) {
            var value = chunk(id, text, "PARENT", null, page, location); data.replaceChunk(id, value); return value;
        }
        void child(String id, String parent, String text) { data.replaceChunk(id, chunk(id, text, "CHILD", parent, 99, "child:location")); }
        @SuppressWarnings("unchecked") List<Map<String, Object>> search(String query, int topK) {
            return (List<Map<String, Object>>) service.search(scope(), RESOURCE, query, topK).get("items");
        }
        @Override public void close() { service.close(); }
    }

    private static final class MemoryKnowledge {
        final Map<String, DocumentRow> documents = new ConcurrentHashMap<>();
        final Map<String, DocumentVersionRow> versions = new ConcurrentHashMap<>();
        final Map<String, GenerationRow> generations = new ConcurrentHashMap<>();
        final Map<String, ChunkRow> chunks = new ConcurrentHashMap<>();
        final Map<String, JobRow> jobs = new ConcurrentHashMap<>();
        final KnowledgeData delegate;
        final PersistenceSupport support;

        @SuppressWarnings({"unchecked", "rawtypes"})
        MemoryKnowledge(PersistenceSupport support, AssetData assets) {
            this.support = support;
            KnowledgeMapper mapper = (KnowledgeMapper) Proxy.newProxyInstance(KnowledgeMapper.class.getClassLoader(),
                    new Class<?>[]{KnowledgeMapper.class}, (proxy, method, args) -> {
                String name = method.getName();
                if (name.equals("findDocumentVersionByNumber")) return versions.values().stream()
                        .filter(r -> r.documentId.equals(args[0]) && r.sourceVersion.equals(((Number) args[1]).longValue())).findFirst().orElse(null);
                if (name.equals("listDocuments")) return new ArrayList<>(documents.values());
                if (name.equals("listGenerations")) {
                    Query q = (Query) args[0];
                    return generations.values().stream().filter(r -> Objects.equals(q.collectionName, r.collectionName)).toList();
                }
                if (name.equals("listChunks")) {
                    Query q = (Query) args[0];
                    return chunks.values().stream().filter(r -> r.id.startsWith("foreign-")
                            || Objects.equals(q.documentId, r.documentId) && Objects.equals(q.generationId, r.generationId))
                            .sorted(java.util.Comparator.comparingInt(r -> r.ordinal)).toList();
                }
                Map rows = name.contains("DocumentVersion") ? versions : name.contains("Generation") ? generations
                        : name.contains("Document") ? documents : name.contains("Chunk") ? chunks : name.contains("Job") ? jobs : null;
                if (rows != null && name.startsWith("find")) return rows.get(args[0]);
                if (rows != null && (name.startsWith("insert") || name.startsWith("update"))) {
                    DomainRow row = (DomainRow) args[0]; rows.put(row.id, row); return 1;
                }
                throw new UnsupportedOperationException(name);
            });
            delegate = new KnowledgeData(mapper, support, assets);
        }

        void replaceChunk(String id, Map<String, Object> value) {
            ChunkRow r = new ChunkRow(); r.id = id; support.initialize(r); r.ownerPrincipalId = ACTOR.userId();
            r.knowledgeResourceId = Values.text(value, "resourceId"); r.documentId = Values.text(value, "documentId");
            r.documentVersion = Values.number(value, "sourceVersion", 1); r.fileId = Values.text(value, "fileId");
            String original = Values.text(value, "generation"); r.generationId = delegate.generationId(r.documentId, original);
            r.ordinal = (int) Values.number(value, "ordinal", 0); r.pageNumber = (Integer) value.get("page");
            r.sourceLocation = Values.text(value, "location"); r.content = Values.text(value, "text");
            r.chunkRole = value.get("chunkRole") == null ? null : Values.text(value, "chunkRole");
            r.parentChunkId = value.get("parentChunkId") == null ? null : Values.text(value, "parentChunkId");
            chunks.put(id, r);
            generations.computeIfAbsent(r.generationId, key -> {
                GenerationRow g = new GenerationRow(); g.id = key; support.initialize(g); g.documentId = r.documentId;
                g.originalGenerationId = original; return g;
            });
        }
        List<RecordDocument> allChunks() { return chunks.keySet().stream().map(delegate::getChunk).toList(); }
        RecordDocument getDocument(String id) { return delegate.getDocument(id); }
        RecordDocument getJob(String id) { return delegate.getJob(id); }
        List<RecordDocument> chunksByGeneration(String document, String generation) { return delegate.chunksByGeneration(document, generation); }
        RecordDocument saveDocument(String id, String owner, String resource, Map<String, Object> value) { return delegate.saveDocument(id, owner, resource, value); }
    }

    private static final class StubAccess extends AccessService {
        Fixture fixture; int calls, denyAfter = Integer.MAX_VALUE;
        StubAccess() { super(null, null, null, null); }
        @Override public void require(Actor actor, String resource, String action) { }
        @Override public boolean can(Actor actor, String resource, String action) { return true; }
        @Override public void requireUse(ExecutionScope scope, String resource) { if (++calls > denyAfter) throw new ApiException(403, "PERMISSION_DENIED", "fixture revoked"); }
        @Override public ExecutionScope diagnosticScope(Actor actor, String run, String resource) { return fixture.scope(); }
    }

    private static final class StubModels extends ModelService {
        final List<String> embeddedTexts = new ArrayList<>(); List<String> rerankTexts = List.of();
        StubModels() { super(null, null, null, null, null); }
        @Override public List<List<Double>> embed(ExecutionScope scope, String model, List<String> texts) {
            embeddedTexts.addAll(texts); return texts.stream().map(s -> List.of(1.0, .5)).toList();
        }
        @Override public List<Map<String, Object>> rerank(ExecutionScope scope, String model, String query, List<String> texts, int topK) {
            rerankTexts = List.copyOf(texts); var result = new ArrayList<Map<String, Object>>();
            for (int i = texts.size() - 1; i >= 0 && result.size() < topK; i--) result.add(Map.of("index", i, "relevance_score", .99));
            return result;
        }
    }

    private static final class StubVectors extends VectorStoreGateway {
        List<Map<String, Object>> hits = List.of(); final List<String> upsertedIds = new ArrayList<>(); int requestedTopK;
        StubVectors() { super(null, null, null); }
        @Override public List<Map<String, Object>> search(Map<String, Object> config, String collection, List<Double> vector, String document, long version, int topK) {
            requestedTopK = topK; return hits.stream().limit(topK).toList();
        }
        @Override public void create(Map<String, Object> config, String collection, int dimension) { }
        @Override public void upsert(Map<String, Object> config, String collection, List<Map<String, Object>> points) { points.forEach(p -> upsertedIds.add(String.valueOf(p.get("id")))); }
        @Override public void delete(Map<String, Object> config, String collection) { }
    }

    private static void equal(Object expected, Object actual, String message) { checks++; if (!Objects.equals(expected, actual)) throw new AssertionError(message + " expected=" + expected + " actual=" + actual); }
    private static void check(boolean value, String message) { checks++; if (!value) throw new AssertionError(message); }
    private static void test(String name, Checked action) {
        try { action.run(); passed++; System.out.println("PASS " + name); }
        catch (Exception | AssertionError failure) { failed++; System.out.println("FAIL " + name + ": " + failure.getMessage()); }
    }
    @FunctionalInterface private interface Checked { void run() throws Exception; }
}
