package com.shenzhenenergy.newplatform.knowledge;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.shenzhenenergy.newplatform.assets.ResourceService;
import com.shenzhenenergy.newplatform.capabilities.ModelService;
import com.shenzhenenergy.newplatform.core.ApiException;
import com.shenzhenenergy.newplatform.core.RecordDocument;
import com.shenzhenenergy.newplatform.core.Values;
import com.shenzhenenergy.newplatform.identity.AccessService;
import com.shenzhenenergy.newplatform.identity.Actor;
import com.shenzhenenergy.newplatform.identity.ExecutionScope;
import com.shenzhenenergy.newplatform.identity.IdentityService;
import com.shenzhenenergy.newplatform.knowledge.metal.MetalDrawingParser.Evidence;
import com.shenzhenenergy.newplatform.knowledge.metal.MetalDrawingParser.ImageReference;
import com.shenzhenenergy.newplatform.knowledge.metal.MetalDrawingParser.PageReport;
import com.shenzhenenergy.newplatform.knowledge.metal.MetalDrawingParser.Region;
import com.shenzhenenergy.newplatform.knowledge.metal.MetalDrawingParser.Rendering;
import com.shenzhenenergy.newplatform.knowledge.metal.MetalDrawingParser.ReportKey;
import com.shenzhenenergy.newplatform.knowledge.metal.MetalDrawingParser.Result;
import com.shenzhenenergy.newplatform.knowledge.metal.MetalDrawingParser.Source;
import com.shenzhenenergy.newplatform.knowledge.metal.MetalDrawingParser.Status;
import com.shenzhenenergy.newplatform.knowledge.migration.MetalPageReportStore;
import com.shenzhenenergy.newplatform.knowledge.storage.MaterializedFile;
import com.shenzhenenergy.newplatform.persistence.assets.AssetData;
import com.shenzhenenergy.newplatform.persistence.knowledge.KnowledgeData;
import com.shenzhenenergy.newplatform.persistence.knowledge.KnowledgeMapper;
import com.shenzhenenergy.newplatform.persistence.knowledge.KnowledgeRows.ChunkRow;
import com.shenzhenenergy.newplatform.persistence.knowledge.KnowledgeRows.DocumentRow;
import com.shenzhenenergy.newplatform.persistence.knowledge.KnowledgeRows.DocumentVersionRow;
import com.shenzhenenergy.newplatform.persistence.knowledge.KnowledgeRows.GenerationRow;
import com.shenzhenenergy.newplatform.persistence.knowledge.KnowledgeRows.JobRow;
import com.shenzhenenergy.newplatform.persistence.knowledge.KnowledgeRows.Query;
import com.shenzhenenergy.newplatform.persistence.knowledge.migration.AttachmentRows;
import com.shenzhenenergy.newplatform.persistence.knowledge.migration.MetalPageReportMapper;
import com.shenzhenenergy.newplatform.persistence.knowledge.migration.MetalPageReportRow;
import com.shenzhenenergy.newplatform.persistence.shared.DomainRow;
import com.shenzhenenergy.newplatform.persistence.shared.PersistenceSupport;
import com.shenzhenenergy.newplatform.persistence.shared.TransactionMapper;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 真实入库与检索服务的合成内存回归；不连接数据库、模型或向量服务。
 */
public final class KnowledgeMigrationIndexingProbe {
    private static final String RESOURCE = "fixture-knowledge", DOCUMENT = "fixture-document", GENERATION = "fixture-generation";
    private static final Actor ACTOR = new Actor("fixture-owner", "合成用户", List.of(), List.of());
    private static Path output;
    private static int checks;

    public static void main(String[] args) throws Exception {
        output = Path.of(args[0]);
        projectIndexing();
        versionedCitations();
        globalRetirement();
        selectedProjectScope();
        zeroFacts();
        commitScheduling();
        investmentIndexActor();
        reportStore();
        reportSql();
        System.out.println("KNOWLEDGE_MIGRATION_INDEXING_PASSED checks=" + checks + " modes=VECTOR,KEYWORD,NO_FACTS afterCommit=commit+rollback");
    }

    private static AttachmentRows.Version source(String kind, long version, String fileName, String stage) {
        var s = new AttachmentRows.Version();
        s.kind = kind;
        s.resourceId = RESOURCE;
        s.documentId = DOCUMENT;
        s.sourceVersion = version;
        s.fileId = "fixture-file";
        s.projectId = "OV-A";
        s.projectName = "海外项目";
        s.stageCode = 3;
        s.stageName = stage;
        s.nodeName = "完整备案节点";
        s.fileName = fileName;
        s.externalId = "external-1";
        s.sourcePath = "https://example.invalid/source?version=" + version;
        s.category = "POLICY_DOCUMENT";
        s.updatedAt = "2026-11-22T00:00:00Z";
        return s;
    }

    private static void projectIndexing() throws Exception {
        try (Fixture f = new Fixture(true)) {
            f.config.put("chunkSize", 64);
            f.config.put("chunkOverlap", 0);
            f.sources.put(1L, List.of(source("PROJECT", 1, "来源名.csv", "投资决策")));
            f.segments = List.of(new KnowledgeTypes.Segment(7, "page:7", "工程设计数据".repeat(50)));
            String job = Values.text(f.service.retryDocument(ACTOR, RESOURCE, DOCUMENT), "id");
            await(f, job);
            equal("SUCCEEDED", Values.text(f.data.getJob(job).data(), "status"), "project index job");
            equal("来源名.csv", f.parsedFilename, "parsing uses source filename");
            var chunks = f.data.chunksByGeneration(DOCUMENT, job);
            check(chunks.size() > 1, "project split into multiple chunks");
            equal(chunks.size(), f.vectors.upsertedIds.size(), "all ordinary chunks submitted as vector points");
            for (var chunk : chunks) {
                check(Values.text(chunk.data(), "text").startsWith("阶段：投资决策\n节点：完整备案节点\n"), "every chunk has stage+node");
                check(Values.text(chunk.data(), "location").startsWith("投资决策／完整备案节点／page:7"), "every location retains original page");
                equal(7, chunk.data().get("page"), "page number preserved");
            }
            f.vectors.hits = chunks.stream().map(c -> hit(c.id(), .9)).toList();
            f.sourceReads = 0;
            var result = f.search("投资决策", 5);
            check(!result.isEmpty(), "vector query returns current source");
            equal("VECTOR", result.getFirst().get("retrievalMode"), "actual vector mode");
            equal(2, f.sourceReads, "source reads per document rather than per chunk");
        }
    }

    private static void versionedCitations() throws Exception {
        for (boolean vector : List.of(true, false))
            try (Fixture f = new Fixture(vector)) {
                f.parent("parent", "正文投资决策", 4, "投资决策／完整备案节点／page:4");
                f.child("child", "parent", "投资决策");
                f.vectors.hits = List.of(hit("child", .9));
                var previous = new LinkedHashMap<>(f.data.getDocument(DOCUMENT).data());
                var next = new LinkedHashMap<>(previous);
                next.put("sourceVersion", 2L);
                next.put("fileId", "new-file");
                next.put("jobId", "failed-v2");
                next.put("status", "FAILED");
                next.put("collection", "");
                next.put("activeGeneration", "");
                next.put("previousIndex", previous);
                next.put("name", "新版.pdf");
                f.data.saveDocument(DOCUMENT, ACTOR.userId(), RESOURCE, next);
                f.sources.put(1L, List.of(source("PROJECT", 1, "原版.pdf", "投资决策")));
                f.sources.put(2L, List.of(source("PROJECT", 2, "新版.pdf", "建前准备")));
                f.access.view = false;
                var items = f.search("投资决策", 5);
                equal(1, items.size(), "previous successful generation remains available");
                var citation = Values.object(items.getFirst(), "source");
                equal(1L, citation.get("version"), "citation uses actual indexed version");
                equal("原版.pdf", citation.get("fileName"), "historical filename");
                equal("投资决策", citation.get("stageName"), "historical stage");
                equal(4, citation.get("page"), "citation original page");
                check(!citation.containsKey("sourcePath"), "USE does not expose original URL");
                check(!citation.toString().contains("https://"), "USE nested sources do not expose original URL");
                f.access.view = true;
                check(Values.object(f.search("投资决策", 5).getFirst(), "source").containsKey("sourcePath"), "VIEW may expose source URL");
            }
    }

    private static void globalRetirement() throws Exception {
        try (Fixture f = new Fixture(true)) {
            f.parent("parent", "监管制度", 1, "page:1");
            f.child("child", "parent", "监管制度");
            f.vectors.hits = List.of(hit("child", .9));
            f.sources.put(1L, List.of(source("GLOBAL", 1, "制度.pdf", ""), source("GLOBAL", 1, "跨类别名.pdf", "")));
            var items = f.search("制度", 5);
            equal(2, ((List<?>) Values.object(items.getFirst(), "source").get("sources")).size(), "global aliases retained");
            f.retired = true;
            equal(0, f.search("制度", 5).size(), "last source retired before search excludes index");
            f.retired = false;
            f.retireDuringRerank = true;
            f.config.put("rerankModelId", "fixture-model");
            equal(0, f.search("制度", 5).size(), "source retired during rerank excludes text");
        }
    }

    private static void zeroFacts() throws Exception {
        try (Fixture f = new Fixture(true)) {
            f.parent("parent", "旧金属事实", 1, "page:1");
            f.child("child", "parent", "旧金属事实");
            f.sources.put(1L, List.of(source("MIMS", 1, "金属图纸.pdf", "")));
            f.metalResult = new Result(Status.ZERO_FACTS, List.of(), 2);
            String job = Values.text(f.service.retryDocument(ACTOR, RESOURCE, DOCUMENT), "id");
            await(f, job);
            equal("SUCCEEDED", Values.text(f.data.getJob(job).data(), "status"), "zero facts is successful processing");
            equal("NO_FACTS", Values.text(f.data.getJob(job).data(), "stage"), "zero facts job distinct terminal stage");
            equal("NO_FACTS", Values.text(f.data.getDocument(DOCUMENT).data(), "status"), "zero facts document terminal status");
            equal("", Values.text(f.data.getDocument(DOCUMENT).data(), "collection"), "old active vector detached");
            equal(0, f.data.chunksByGeneration(DOCUMENT, GENERATION).size(), "old chunks removed from retrieval");
            equal(0, f.parserCalls, "metal bypasses generic parser/OCR");
            equal(1, f.metalCalls, "one specialized parse");
            equal("金属图纸.pdf", f.metalFilename, "metal uses source original filename");
            equal(0, f.models.embeddedTexts.size(), "zero facts does not embed");
            equal(0, f.search("旧金属事实", 5).size(), "old zero-fact content cannot return");
        }
    }

    private static void selectedProjectScope() throws Exception {
        try (Fixture f = new Fixture(false)) {
            f.parent("parent", "本项目正文", 1, "page:1");
            f.child("child", "parent", "本项目正文");
            var base = f.scope();
            var selected = new ExecutionScope(base.actor(), base.runId(), base.entryResourceId(), base.resources(), base.knowledgeAuthorization(), RESOURCE);
            check(!((List<?>) f.service.search(selected, RESOURCE, "本项目", 5).get("items")).isEmpty(), "selected project allowed");
            try {
                f.service.search(selected, "other-knowledge", "其他项目", 5);
                throw new AssertionError("cross-project search must fail");
            } catch (ApiException e) {
                equal("PROJECT_KNOWLEDGE_SCOPE_DENIED", e.code(), "public search blocks workflow cross-project entry");
            }
        }
    }

    private static void commitScheduling() throws Exception {
        for (boolean prepared : List.of(true, false))
            for (boolean commit : List.of(true, false))
                try (Fixture f = new Fixture(true)) {
                    f.segments = List.of(new KnowledgeTypes.Segment(1, "page:1", "事务提交测试"));
                    TransactionSynchronizationManager.initSynchronization();
                    String job;
                    try {
                        job = prepared ? Values.text(f.service.persistPreparedDocument(ACTOR, RESOURCE,
                                new KnowledgeService.PreparedDocument("fixture-file", ACTOR.userId(), "新来源.txt"), "prepared-document"), "jobId")
                                : Values.text(f.service.retryDocument(ACTOR, RESOURCE, DOCUMENT), "id");
                        equal("QUEUED", Values.text(f.data.getJob(job).data(), "status"), "job remains queued before outer commit");
                        equal(0, f.parserCalls, "no index before source transaction commits");
                        var sync = TransactionSynchronizationManager.getSynchronizations();
                        equal(1, sync.size(), "one afterCommit registration");
                        if (commit) sync.forEach(TransactionSynchronization::afterCommit);
                        else sync.forEach(s -> s.afterCompletion(TransactionSynchronization.STATUS_ROLLED_BACK));
                    } finally {
                        TransactionSynchronizationManager.clearSynchronization();
                    }
                    if (commit) {
                        await(f, job);
                        equal("SUCCEEDED", Values.text(f.data.getJob(job).data(), "status"), "committed transaction starts index");
                    } else {
                        equal(0, f.parserCalls, "rollback never starts index");
                    }
                }
    }

    private static void investmentIndexActor() throws Exception {
        for (boolean timed : List.of(false, true))
            for (boolean stillAuthorized : List.of(true, false))
                try (Fixture f = new Fixture(true)) {
                    f.config.putAll(Map.of("policyType", "INVESTMENT_PROJECT_V1", "policyResourceId", "fixture-policy",
                            "projectId", "OV-A"));
                    f.segments = List.of(new KnowledgeTypes.Segment(1, "page:1", "项目附件索引验证"));
                    var evaluated = new ProjectAuthorization(Set.of("OV-A"), Instant.now());
                    var current = stillAuthorized ? evaluated : new ProjectAuthorization(Set.of("OV-B"), Instant.now());
                    var checksBy = new java.util.concurrent.CopyOnWriteArrayList<String>();
                    var projects = new InvestmentProjectAuthorizationClient(null, null, "0", "1") {
                        @Override
                        public ProjectAuthorization list(Actor actor) {
                            checksBy.add(actor.userId());
                            return current;
                        }

                        @Override
                        public ProjectAuthorization listForScheduledInvestment() {
                            checksBy.add("v_liyu");
                            return current;
                        }
                    };
                    var resources = new ResourceService(null, null, null, null, null, null, null, null) {
                        @Override
                        public KnowledgePolicy requireKnowledgePolicy(Actor actor, String id, KnowledgePolicy expected) {
                            equal("fixture-policy", id, "入库仍检查知识库策略资源");
                            return expected;
                        }
                    };
                    f.service.knowledgePolicyService(new KnowledgePolicyService(resources, projects));
                    var prepared = new KnowledgeService.PreparedDocument("fixture-file", ACTOR.userId(), "新来源.txt");
                    String job = Values.text(f.service.persistPreparedDocument(ACTOR, RESOURCE,
                            prepared, "investment-source", evaluated, timed), "jobId");
                    await(f, job);
                    var data = f.data.getJob(job).data();
                    equal(timed, Boolean.TRUE.equals(Values.object(data, "details").get(KnowledgeData.SCHEDULED_INVESTMENT_INDEX)),
                            "知识任务参数保留定时来源");
                    equal(List.of(timed ? "v_liyu" : ACTOR.userId()), checksBy, "后台索引以规定身份复核 GIMS 权限");
                    equal(stillAuthorized ? "SUCCEEDED" : "FAILED", data.get("status"), "后台按当前授权决定索引终态");
                    equal(stillAuthorized ? "" : "PROJECT_PERMISSION_DENIED", data.get("errorCode"), "撤权后拒绝索引");
                }
    }

    private static void reportStore() throws Exception {
        try (Fixture f = new Fixture(true)) {
            Map<String, MetalPageReportRow> saved = new LinkedHashMap<>();
            MetalPageReportMapper mapper = (MetalPageReportMapper) Proxy.newProxyInstance(KnowledgeMigrationIndexingProbe.class.getClassLoader(), new Class[]{MetalPageReportMapper.class}, (p, m, a) -> {
                MetalPageReportRow r = (MetalPageReportRow) a[0];
                String id = r.documentId + ":" + r.sourceVersion + ":" + r.pageNumber + ":" + r.visionModelId + ":" + r.modelVersion + ":" + r.promptHash;
                if (m.getName().equals("find")) return saved.get(id);
                if (m.getName().equals("insert")) {
                    saved.put(id, r);
                    return 1;
                }
                if (m.getName().equals("replaceInvalid")) {
                    var old = saved.get(id);
                    if (old == null || !"INVALID_OUTPUT".equals(old.validationStatus) || !Objects.equals(old.resourceId, r.resourceId)
                            || !Objects.equals(old.fileId, r.fileId) || !Objects.equals(old.sourceHash, r.sourceHash))
                        return 0;
                    saved.put(id, r);
                    return 1;
                }
                throw new UnsupportedOperationException(m.getName());
            });
            var store = new MetalPageReportStore(mapper, f.support);
            var key = new ReportKey(new Source(RESOURCE, DOCUMENT, "fixture-file", 1, "hash"), 3, "model", "2", "prompt-hash");
            var rendering = new Rendering(2800, 200, 1800, .12, 5);
            var report = new PageReport(key, "原图.pdf", 5, "provider-model", "pipeline-v1", "prompt-v1", rendering, false, "七章正文", "report-hash", "VALID", List.of(new Evidence(List.of("region-1"), "区域原文")), List.of(new ImageReference(new Region("region-1", 3, .1, .2, .3, .4, 10, 20, 30, 40), "image-hash")));
            equal(java.util.Optional.empty(), store.find(key), "new report cache miss");
            store.save(report);
            equal(report, store.find(key).orElseThrow(), "typed source/report/dynamic manifest roundtrip");
            store.save(report);
            equal(1, saved.size(), "same report immutable idempotent save");
            equal(java.util.Optional.empty(), store.find(new ReportKey(key.source(), 3, "model", "3", "prompt-hash")), "model version separates cache");
            equal(java.util.Optional.empty(), store.find(new ReportKey(key.source(), 3, "model", "2", "new-prompt")), "prompt separates cache");
            var changed = new PageReport(key, "原图.pdf", 5, "provider-model", "pipeline-v1", "prompt-v1", rendering, false, "不同正文", "new-hash", "VALID", List.of(), List.of());
            try {
                store.save(changed);
                throw new AssertionError("report overwrite must fail");
            } catch (ApiException e) {
                equal("METAL_REPORT_CONFLICT", e.code(), "immutable report conflict");
            }
            var retryKey = new ReportKey(key.source(), 4, "model", "2", "prompt-hash");
            var invalid = new PageReport(retryKey, "原图.pdf", 5, "provider-model", "pipeline-v1", "prompt-v1", rendering, false, "无效章节输出", "invalid-hash", "INVALID_OUTPUT", List.of(), List.of());
            store.save(invalid);
            equal("INVALID_OUTPUT", store.find(retryKey).orElseThrow().validationStatus(), "invalid report kept for diagnosis");
            var recovered = new PageReport(retryKey, "原图.pdf", 5, "provider-model", "pipeline-v1", "prompt-v1", rendering, false, "有效七章报告", "valid-hash", "VALID", List.of(), List.of());
            store.save(recovered);
            equal(recovered, store.find(retryKey).orElseThrow(), "invalid output can be replaced by valid retry");
            var overwritten = new PageReport(retryKey, "原图.pdf", 5, "provider-model", "pipeline-v1", "prompt-v1", rendering, false, "不同有效报告", "another-hash", "VALID", List.of(), List.of());
            try {
                store.save(overwritten);
                throw new AssertionError("recovered report overwrite must fail");
            } catch (ApiException e) {
                equal("METAL_REPORT_CONFLICT", e.code(), "recovered valid report remains immutable");
            }
        }
    }

    private static void reportSql() throws Exception {
        var configuration = new org.apache.ibatis.session.Configuration();
        String path = "server/src/main/resources/mapper/knowledge/MetalPageReportMapper.xml";
        try (var stream = java.nio.file.Files.newInputStream(Path.of(path))) {
            new org.apache.ibatis.builder.xml.XMLMapperBuilder(stream, configuration, path, configuration.getSqlFragments()).parse();
        }
        var key = new MetalPageReportRow();
        key.documentId = DOCUMENT;
        key.sourceVersion = 1;
        key.pageNumber = 1;
        key.visionModelId = "";
        key.modelVersion = "";
        key.promptHash = "prompt-hash";
        String namespace = MetalPageReportMapper.class.getName() + ".";
        var find = configuration.getMappedStatement(namespace + "find").getBoundSql(key);
        equal(List.of("documentId", "sourceVersion", "pageNumber", "visionModelId", "modelVersion", "promptHash"),
                find.getParameterMappings().stream().map(org.apache.ibatis.mapping.ParameterMapping::getProperty).toList(), "find binds complete six-part unique key");
        equal(24, configuration.getMappedStatement(namespace + "insert").getBoundSql(key).getParameterMappings().size(), "all fixed report columns and manifest bound");
        check(find.getSql().contains("newplatform.kb_metal_page_report"), "report SQL targets dedicated table");
        var update = configuration.getMappedStatement(namespace + "replaceInvalid").getBoundSql(key);
        check(update.getSql().contains("validation_status='INVALID_OUTPUT'"), "SQL only replaces formerly invalid report");
        check(update.getSql().contains("file_id=?") && update.getSql().contains("source_hash=?"), "SQL replacement preserves source identity");
        equal(24, update.getParameterMappings().size(), "guarded replacement binds report fields and source identity");
    }

    private static void await(Fixture f, String id) throws InterruptedException {
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(10);
        while (!List.of("SUCCEEDED", "FAILED").contains(Values.text(f.data.getJob(id).data(), "status")) && System.nanoTime() < deadline)
            Thread.sleep(10);
    }

    private static Map<String, Object> hit(String id, double score) {
        return Map.of("id", id, "score", score);
    }

    private static RecordDocument record(String kind, String id, Map<String, Object> data) {
        return new RecordDocument(kind, id, ACTOR.userId(), RESOURCE, new LinkedHashMap<>(data), 1, "2026-11-22T00:00:00Z", "2026-11-22T00:00:00Z");
    }

    private static Map<String, Object> chunk(String id, String text, String role, String parent, int page, String location) {
        var m = new LinkedHashMap<String, Object>();
        m.put("id", id);
        m.put("resourceId", RESOURCE);
        m.put("documentId", DOCUMENT);
        m.put("fileId", "fixture-file");
        m.put("sourceVersion", 1L);
        m.put("generation", GENERATION);
        m.put("ordinal", 0);
        m.put("page", page);
        m.put("location", location);
        m.put("text", text);
        m.put("chunkRole", role);
        m.put("parentChunkId", parent);
        return m;
    }

    private static void equal(Object expected, Object actual, String message) {
        checks++;
        if (!Objects.equals(expected, actual))
            throw new AssertionError(message + " expected=" + expected + " actual=" + actual);
    }

    private static void check(boolean value, String message) {
        checks++;
        if (!value) throw new AssertionError(message);
    }

    private static final class Fixture implements AutoCloseable {
        final Map<String, Object> config = new LinkedHashMap<>(Map.of("embeddingModelId", "fixture-model", "keywordFallback", true));
        final MemoryKnowledge data;
        final StubModels models = new StubModels();
        final StubVectors vectors = new StubVectors();
        final StubAccess access = new StubAccess();
        final KnowledgeService service;
        final Map<Long, List<com.shenzhenenergy.newplatform.persistence.knowledge.migration.AttachmentRows.Version>> sources = new java.util.HashMap<>();
        final PersistenceSupport support;
        List<KnowledgeTypes.Segment> segments = List.of();
        int sourceReads, parserCalls, metalCalls;
        boolean retired, retireDuringRerank;
        String parsedFilename = "", metalFilename = "";
        com.shenzhenenergy.newplatform.knowledge.metal.MetalDrawingParser.Result metalResult;
        Map<String, Object> parserPrevious = Map.of(), parserProgress = Map.of("engine", "TEXT", "state", "RESULT_READ");
        Runnable beforeParserProgress = () -> {
        };

        Fixture(boolean vector) throws Exception {
            var transaction = new TransactionTemplate() {
                @Override
                public <T> T execute(TransactionCallback<T> callback) {
                    return callback.doInTransaction(new SimpleTransactionStatus());
                }
            };
            var locks = new TransactionMapper() {
                public void lock(long key) {
                }

                public String currentSchema() {
                    return "fixture";
                }
            };
            support = new PersistenceSupport(new ObjectMapper(), locks, transaction);
            var settings = new KnowledgeVectorSettings("QDRANT", vector ? "http://127.0.0.1:1" : "", "", "", "", "", null);
            access.fixture = this;
            var assets = new AssetData(support, null, null, null, null, null, null, null, null, null, null, null,
                    null, null, null, null, null, null, null, null, null, null, null) {
                @Override
                public RecordDocument getResource(String id) {
                    return record("resource", id, Map.of("type", "KNOWLEDGE", "config", config));
                }

                @Override
                public String resolvePublishedRevisionId(String id, long version) {
                    return "fixture-revision";
                }
            };
            data = new MemoryKnowledge(support, assets);
            var identity = new IdentityService(null, null, null, null, "disabled", "") {
                @Override
                public Actor actor(String id) {
                    return ACTOR;
                }
            };
            var file = new FileService(null, support, access, output.toString(), 100000, null, null, data.delegate) {
                @Override
                public MaterializedFile openSource(String id) {
                    return new MaterializedFile(output.resolve("synthetic-input.txt"), false);
                }

                @Override
                public KnowledgeTypes.FileEntry entry(String id) {
                    return new KnowledgeTypes.FileEntry(id, "synthetic-input.txt", 0, "text/plain", "fixture-sha", ACTOR.userId(), "", "", "", null);
                }
            };
            var parser = new DocumentParser(100000) {
                @Override
                public List<KnowledgeTypes.Segment> parse(Path path, boolean headings) {
                    return segments;
                }
            };
            var knowledgeParser = new KnowledgeDocumentParser(org.springframework.web.reactive.function.client.WebClient.builder(),
                    new ObjectMapper(), new DoclingSettings("", "", 1, 1, 1, true, false, "auto", List.of(), true, "accurate"), 100000) {
                @Override
                public List<KnowledgeTypes.Segment> parse(Path path, String name, String mime, boolean headings,
                                                          Map<String, Object> previous, Runnable authorize, java.util.function.Consumer<Map<String, Object>> progress) {
                    parserPrevious = previous;
                    parserCalls++;
                    parsedFilename = name;
                    beforeParserProgress.run();
                    progress.accept(parserProgress);
                    authorize.run();
                    return segments;
                }
            };
            var attachmentMapper = (com.shenzhenenergy.newplatform.persistence.knowledge.migration.AttachmentMapper) Proxy.newProxyInstance(
                    getClass().getClassLoader(), new Class[]{com.shenzhenenergy.newplatform.persistence.knowledge.migration.AttachmentMapper.class}, (proxy, method, args) -> {
                        if (method.getName().equals("sources")) {
                            sourceReads++;
                            return sources.getOrDefault(((Number) args[2]).longValue(), List.of());
                        }
                        if (method.getName().equals("retiredGlobal")) return retired;
                        throw new UnsupportedOperationException(method.getName());
                    });
            var metal = new com.shenzhenenergy.newplatform.knowledge.metal.MetalDrawingParser(models, new ObjectMapper()) {
                @Override
                public Result parse(Path path, String filename, ExecutionScope scope, String id, String version, Source source, PageReportStore store) {
                    metalCalls++;
                    metalFilename = filename;
                    return metalResult;
                }
            };
            service = new KnowledgeService(support, assets, data.delegate, access, identity, file, parser, models, vectors, null, 1, 8, settings, knowledgeParser);
            service.attachmentIndexing(attachmentMapper, metal, null);
            models.fixture = this;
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
            var value = chunk(id, text, "PARENT", null, page, location);
            data.replaceChunk(id, value);
            return value;
        }

        void child(String id, String parent, String text) {
            data.replaceChunk(id, chunk(id, text, "CHILD", parent, 99, "child:location"));
        }

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> search(String query, int topK) {
            return (List<Map<String, Object>>) service.search(scope(), RESOURCE, query, topK).get("items");
        }

        @Override
        public void close() {
            service.close();
        }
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
                        if (name.equals("deleteChunk")) {
                            chunks.get(args[0]).statusCd = "DELETED";
                            return 1;
                        }
                        if (name.equals("listDocuments")) return new ArrayList<>(documents.values());
                        if (name.equals("listGenerations")) {
                            Query q = (Query) args[0];
                            return generations.values().stream().filter(r -> Objects.equals(q.collectionName, r.collectionName)).toList();
                        }
                        if (name.equals("listChunks")) {
                            Query q = (Query) args[0];
                            return chunks.values().stream().filter(r -> "VALID".equals(r.statusCd)).filter(r -> r.id.startsWith("foreign-")
                                            || Objects.equals(q.documentId, r.documentId) && (q.generationId == null || Objects.equals(q.generationId, r.generationId)))
                                    .sorted(java.util.Comparator.comparingInt(r -> r.ordinal)).toList();
                        }
                        Map rows = name.contains("DocumentVersion") ? versions : name.contains("Generation") ? generations
                                : name.contains("Document") ? documents : name.contains("Chunk") ? chunks : name.contains("Job") ? jobs : null;
                        if (rows != null && name.startsWith("find")) return rows.get(args[0]);
                        if (rows != null && (name.startsWith("insert") || name.startsWith("update"))) {
                            DomainRow row = (DomainRow) args[0];
                            rows.put(row.id, row);
                            return 1;
                        }
                        throw new UnsupportedOperationException(name);
                    });
            delegate = new KnowledgeData(mapper, support, assets);
        }

        void replaceChunk(String id, Map<String, Object> value) {
            ChunkRow r = new ChunkRow();
            r.id = id;
            support.initialize(r);
            r.ownerPrincipalId = ACTOR.userId();
            r.knowledgeResourceId = Values.text(value, "resourceId");
            r.documentId = Values.text(value, "documentId");
            r.documentVersion = Values.number(value, "sourceVersion", 1);
            r.fileId = Values.text(value, "fileId");
            String original = Values.text(value, "generation");
            r.generationId = delegate.generationId(r.documentId, original);
            r.ordinal = (int) Values.number(value, "ordinal", 0);
            r.pageNumber = (Integer) value.get("page");
            r.sourceLocation = Values.text(value, "location");
            r.content = Values.text(value, "text");
            r.chunkRole = value.get("chunkRole") == null ? null : Values.text(value, "chunkRole");
            r.parentChunkId = value.get("parentChunkId") == null ? null : Values.text(value, "parentChunkId");
            chunks.put(id, r);
            generations.computeIfAbsent(r.generationId, key -> {
                GenerationRow g = new GenerationRow();
                g.id = key;
                support.initialize(g);
                g.documentId = r.documentId;
                g.originalGenerationId = original;
                return g;
            });
        }

        List<RecordDocument> allChunks() {
            return chunks.keySet().stream().map(delegate::getChunk).toList();
        }

        RecordDocument getDocument(String id) {
            return delegate.getDocument(id);
        }

        RecordDocument getJob(String id) {
            return delegate.getJob(id);
        }

        List<RecordDocument> chunksByGeneration(String document, String generation) {
            return delegate.chunksByGeneration(document, generation);
        }

        RecordDocument saveDocument(String id, String owner, String resource, Map<String, Object> value) {
            return delegate.saveDocument(id, owner, resource, value);
        }
    }

    private static final class StubAccess extends AccessService {
        Fixture fixture;
        boolean view = true;
        int calls, denyAfter = Integer.MAX_VALUE;

        StubAccess() {
            super(null, null, null, null);
        }

        @Override
        public void require(Actor actor, String resource, String action) {
        }

        @Override
        public boolean can(Actor actor, String resource, String action) {
            return !"VIEW".equals(action) || view;
        }

        @Override
        public void requireUse(ExecutionScope scope, String resource) {
            if (++calls > denyAfter) throw new ApiException(403, "PERMISSION_DENIED", "fixture revoked");
        }

        @Override
        public ExecutionScope diagnosticScope(Actor actor, String run, String resource) {
            return fixture.scope();
        }
    }

    private static final class StubModels extends ModelService {
        final List<String> embeddedTexts = new ArrayList<>();
        Fixture fixture;
        List<String> rerankTexts = List.of();

        StubModels() {
            super(null, null, null, null, null);
        }

        @Override
        public List<List<Double>> embed(ExecutionScope scope, String model, List<String> texts) {
            embeddedTexts.addAll(texts);
            return texts.stream().map(s -> List.of(1.0, .5)).toList();
        }

        @Override
        public List<Map<String, Object>> rerank(ExecutionScope scope, String model, String query, List<String> texts, int topK) {
            if (fixture.retireDuringRerank) fixture.retired = true;
            rerankTexts = List.copyOf(texts);
            var result = new ArrayList<Map<String, Object>>();
            for (int i = texts.size() - 1; i >= 0 && result.size() < topK; i--)
                result.add(Map.of("index", i, "relevance_score", .99));
            return result;
        }
    }

    private static final class StubVectors extends VectorStoreGateway {
        final List<String> upsertedIds = new ArrayList<>();
        List<Map<String, Object>> hits = List.of();
        int requestedTopK;

        StubVectors() {
            super(null, null, null);
        }

        @Override
        public List<Map<String, Object>> search(Map<String, Object> config, String collection, List<Double> vector, String document, long version, int topK) {
            requestedTopK = topK;
            return hits.stream().limit(topK).toList();
        }

        @Override
        public void create(Map<String, Object> config, String collection, int dimension) {
        }

        @Override
        public void upsert(Map<String, Object> config, String collection, List<Map<String, Object>> points) {
            points.forEach(p -> upsertedIds.add(String.valueOf(p.get("id"))));
        }

        @Override
        public void delete(Map<String, Object> config, String collection) {
        }
    }
}
