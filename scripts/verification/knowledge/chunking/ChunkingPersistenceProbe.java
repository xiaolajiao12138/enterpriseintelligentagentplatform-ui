package com.shenzhenenergy.newplatform.persistence.assets;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.shenzhenenergy.newplatform.knowledge.KnowledgeStatistics;
import com.shenzhenenergy.newplatform.persistence.knowledge.KnowledgeData;
import com.shenzhenenergy.newplatform.persistence.knowledge.KnowledgeMapper;
import com.shenzhenenergy.newplatform.persistence.knowledge.KnowledgeRows.DocumentRow;
import com.shenzhenenergy.newplatform.persistence.knowledge.KnowledgeRows.GenerationRow;
import com.shenzhenenergy.newplatform.persistence.shared.LegacyRecord;
import com.shenzhenenergy.newplatform.persistence.shared.PersistenceSupport;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** 无服务探针：真实配置编解码、索引漂移和旧索引 checkpoint 的往返行为。 */
public final class ChunkingPersistenceProbe {
    private static int checks;

    public static void main(String[] args) throws Exception {
        List<String> failures = new ArrayList<>();
        run("策略配置往返", failures, ChunkingPersistenceProbe::codec);
        run("策略漂移检测", failures, ChunkingPersistenceProbe::statistics);
        run("旧索引策略恢复", failures, ChunkingPersistenceProbe::checkpoint);
        run("代次策略快照", failures, ChunkingPersistenceProbe::generation);
        run("父子配置与chunk行往返", failures, ChunkingPersistenceProbe::parentChildPersistence);
        run("父子向量覆盖率", failures, ChunkingPersistenceProbe::parentChildStatistics);
        if (!failures.isEmpty()) throw new AssertionError(String.join("; ", failures));
        System.out.println("KNOWLEDGE_CHUNKING_PERSISTENCE_PASSED checks=" + checks);
    }

    private static void codec() {
        var support = new PersistenceSupport(new ObjectMapper(), null, null);
        var codec = new AssetDefinitionCodec(support);
        for (String strategy : List.of("GENERAL", "RECURSIVE", "HEADING")) {
            var config = new LinkedHashMap<String, Object>(Map.of("chunkStrategy", strategy,
                    "chunkSize", 1000, "chunkOverlap", 150, "parserOptions", Map.of("preserveTables", true)));
            equal(config, codec.config(codec.knowledgeBaseDefinition("fixture:draft", config)), strategy + " 配置不能丢失");
        }
        var legacy = Map.<String, Object>of("chunkSize", 1000, "chunkOverlap", 150);
        equal(legacy, codec.config(codec.knowledgeBaseDefinition("fixture:published", legacy)), "旧资源不能补写策略");
        equal(true, AssetFieldCoverage.allowed("KNOWLEDGE").contains("chunkStrategy"), "合法策略字段应允许持久化");
        var retainedParentSize = Map.<String, Object>of("chunkStrategy", "GENERAL", "parentChunkSize", 4000);
        equal(retainedParentSize, codec.config(codec.knowledgeBaseDefinition("fixture:general", retainedParentSize)),
                "其他策略未使用的父长度配置仍保留");
    }

    private static void statistics() {
        var current = new LinkedHashMap<String, Object>(Map.of("embeddingModelId", "embedding-fixture",
                "qdrantUrl", "http://127.0.0.1:6333", "chunkSize", 1000, "chunkOverlap", 150));
        var settings = new LinkedHashMap<String, Object>(Map.of("chunkSize", 1000, "chunkOverlap", 150, "ocrModelId", ""));
        var document = new LinkedHashMap<String, Object>();
        document.put("id", "document-fixture"); document.put("sourceVersion", 1L);
        document.put("collection", "fixture_collection"); document.put("activeGeneration", "generation-fixture");
        document.put("embeddingModelId", "embedding-fixture"); document.put("embeddingModelVersion", 1L);
        document.put("chunkCount", 0); document.put("indexConfig", Map.of("qdrantUrl", "http://127.0.0.1:6333"));
        document.put("indexSettings", settings);
        equal(0L, mismatch(document, current), "缺省策略的旧索引继续兼容GENERAL");
        current.put("chunkStrategy", "GENERAL");
        equal(0L, mismatch(document, current), "显式GENERAL等价于历史缺省");
        current.put("chunkStrategy", "RECURSIVE");
        equal(1L, mismatch(document, current), "从GENERAL切换递归必须提示重建");
        settings.put("chunkStrategy", "RECURSIVE");
        equal(0L, mismatch(document, current), "相同递归策略不误报");
        current.put("chunkStrategy", "HEADING");
        equal(1L, mismatch(document, current), "切换章节必须提示重建");
        settings.put("chunkStrategy", "HEADING"); settings.put("chunkOverlap", 0);
        equal(0L, mismatch(document, current), "章节忽略保留的字符重叠值");
        current.put("chunkOverlap", 900);
        equal(0L, mismatch(document, current), "仅修改章节未使用的重叠值不误报");
        current.put("chunkSize", 1200);
        equal(1L, mismatch(document, current), "章节长度变化仍提示重建");
        current.put("chunkSize", 1000);
        settings.remove("chunkStrategy");
        equal(1L, mismatch(document, current), "历史缺省不能冒充章节索引");
        var retry = new LinkedHashMap<String, Object>(Map.of("id", "document-fixture", "sourceVersion", 1L,
                "collection", "", "previousIndex", document));
        equal(1L, mismatch(retry, current), "重试期间检测实际旧活动索引");
    }

    private static long mismatch(Map<String, Object> document, Map<String, Object> config) {
        return ((Number) KnowledgeStatistics.summarize(List.of(document), List.of(), config, 1L)
                .get("indexMismatchCount")).longValue();
    }

    private static void checkpoint() throws Exception {
        var data = new KnowledgeData(null, null, null);
        var save = KnowledgeData.class.getDeclaredMethod("savePreviousIndex", DocumentRow.class, Map.class);
        var read = KnowledgeData.class.getDeclaredMethod("previousIndex", DocumentRow.class);
        save.setAccessible(true); read.setAccessible(true);
        for (Map<String, Object> settings : List.of(Map.<String, Object>of("chunkSize", 1000, "chunkOverlap", 150),
                Map.<String, Object>of("chunkStrategy", "HEADING", "chunkSize", 1000, "chunkOverlap", 0),
                Map.<String, Object>of("chunkStrategy", "PARENT_CHILD", "chunkSize", 500,
                        "chunkOverlap", 80, "parentChunkSize", 4000))) {
            var previous = Map.<String, Object>of("id", "document-fixture", "indexSettings", settings);
            var row = new DocumentRow();
            save.invoke(data, row, Map.of("previousIndex", previous));
            equal(previous, read.invoke(data, row), "旧索引checkpoint必须保留字段存在性及策略");
            if (settings.containsKey("parentChunkSize"))
                equal(true, (row.previousIndexFields & (1L << 26)) != 0, "parentChunkSize只能追加bit26");
        }
        var row = new DocumentRow();
        row.previousIndexFields = (1L << 18) | (1L << 23);
        var expected = new LinkedHashMap<String, Object>(); expected.put("indexSettings", null);
        equal(expected, read.invoke(data, row), "新增策略不能改变既有checkpoint位图位置");
    }

    private static void generation() throws Exception {
        var rows = new LinkedHashMap<String, GenerationRow>();
        var mapper = (KnowledgeMapper) Proxy.newProxyInstance(KnowledgeMapper.class.getClassLoader(),
                new Class<?>[]{KnowledgeMapper.class}, (proxy, method, args) -> switch (method.getName()) {
                    case "findGeneration" -> rows.get((String) args[0]);
                    case "insertGeneration", "updateGeneration" -> {
                        var row = (GenerationRow) args[0]; rows.put(row.id, row); yield 1;
                    }
                    default -> throw new UnsupportedOperationException(method.getName());
                });
        var support = new PersistenceSupport(new ObjectMapper(), null, null);
        var data = new KnowledgeData(mapper, support, null);
        var write = KnowledgeData.class.getDeclaredMethod("ensureGeneration", String.class, String.class,
                Map.class, String.class, LegacyRecord.class);
        var read = KnowledgeData.class.getDeclaredMethod("generationData", GenerationRow.class);
        write.setAccessible(true); read.setAccessible(true);
        for (String strategy : List.of("GENERAL", "RECURSIVE", "HEADING")) {
            int overlap = "HEADING".equals(strategy) ? 0 : 150;
            var settings = Map.<String, Object>of("chunkStrategy", strategy, "chunkSize", 1000,
                    "chunkOverlap", overlap, "ocrModelId", "");
            var input = Map.<String, Object>of("sourceVersion", 1L, "indexSettings", settings);
            write.invoke(data, "document-fixture", strategy, input, "BUILDING", null);
            var row = rows.get(data.generationId("document-fixture", strategy));
            equal(settings, ((Map<?, ?>) read.invoke(data, row)).get("indexSettings"), "实际代次保存并读取" + strategy);
            write.invoke(data, "document-fixture", strategy, Map.of("sourceVersion", 1L), "BUILDING", null);
            row = rows.get(data.generationId("document-fixture", strategy));
            equal(settings, ((Map<?, ?>) read.invoke(data, row)).get("indexSettings"), "阶段更新不能清空策略快照");
        }
        var legacy = Map.<String, Object>of("chunkSize", 1000, "chunkOverlap", 150);
        write.invoke(data, "document-fixture", "legacy", Map.of("sourceVersion", 1L, "indexSettings", legacy), "BUILDING", null);
        var row = rows.get(data.generationId("document-fixture", "legacy"));
        equal(legacy, ((Map<?, ?>) read.invoke(data, row)).get("indexSettings"), "读取历史代次不补写GENERAL字段");
    }

    private static void parentChildPersistence() throws Exception {
        var support = new PersistenceSupport(new ObjectMapper(), null, null);
        var codec = new AssetDefinitionCodec(support);
        var config = new LinkedHashMap<String, Object>(Map.of("chunkStrategy", "PARENT_CHILD",
                "chunkSize", 500, "chunkOverlap", 80, "parentChunkSize", 4000));
        equal(config, codec.config(codec.knowledgeBaseDefinition("fixture:parent-child", config)),
                "父子配置应按类型列往返");
        equal(true, AssetFieldCoverage.allowed("KNOWLEDGE").contains("parentChunkSize"),
                "父块长度应在资源配置白名单内");

        var current = new LinkedHashMap<String, Object>(Map.of("embeddingModelId", "embedding-fixture",
                "qdrantUrl", "http://127.0.0.1:6333", "chunkSize", 500, "chunkOverlap", 80,
                "chunkStrategy", "PARENT_CHILD", "parentChunkSize", 4000));
        var activeSettings = new LinkedHashMap<String, Object>(current);
        activeSettings.put("ocrModelId", "");
        var document = new LinkedHashMap<String, Object>();
        document.put("id", "document-fixture"); document.put("sourceVersion", 1L);
        document.put("collection", "fixture_collection"); document.put("activeGeneration", "generation-fixture");
        document.put("embeddingModelId", "embedding-fixture"); document.put("embeddingModelVersion", 1L);
        document.put("chunkCount", 0); document.put("indexConfig", Map.of("qdrantUrl", "http://127.0.0.1:6333"));
        document.put("indexSettings", activeSettings);
        equal(0L, mismatch(document, current), "相同父子长度不触发漂移");
        current.put("parentChunkSize", 5000);
        equal(1L, mismatch(document, current), "父子策略父块长度变化要求重建");

        var rows = new LinkedHashMap<String, GenerationRow>();
        var mapper = (KnowledgeMapper) Proxy.newProxyInstance(KnowledgeMapper.class.getClassLoader(),
                new Class<?>[]{KnowledgeMapper.class}, (proxy, method, args) -> switch (method.getName()) {
                    case "findGeneration" -> rows.get((String) args[0]);
                    case "insertGeneration", "updateGeneration" -> { var row = (GenerationRow) args[0]; rows.put(row.id, row); yield 1; }
                    case "findDocumentVersionByNumber" -> new com.shenzhenenergy.newplatform.persistence.knowledge.KnowledgeRows.DocumentVersionRow();
                    case "findChunk" -> null;
                    case "insertChunk", "updateChunk" -> 1;
                    default -> throw new UnsupportedOperationException(method.getName());
                });
        var data = new KnowledgeData(mapper, support, null);
        var writeGeneration = KnowledgeData.class.getDeclaredMethod("ensureGeneration", String.class, String.class,
                Map.class, String.class, LegacyRecord.class);
        var readGeneration = KnowledgeData.class.getDeclaredMethod("generationData", GenerationRow.class);
        writeGeneration.setAccessible(true); readGeneration.setAccessible(true);
        var settings = Map.<String, Object>of("chunkStrategy", "PARENT_CHILD", "chunkSize", 500,
                "chunkOverlap", 80, "parentChunkSize", 4000);
        writeGeneration.invoke(data, "document-fixture", "parent-child", Map.of("sourceVersion", 1L,
                "indexSettings", settings), "BUILDING", null);
        var generation = rows.get(data.generationId("document-fixture", "parent-child"));
        equal(settings, ((Map<?, ?>) readGeneration.invoke(data, generation)).get("indexSettings"),
                "父子长度必须成为代次快照且保留既有generation更新语义");
        writeGeneration.invoke(data, "document-fixture", "parent-child", Map.of("sourceVersion", 1L), "BUILDING", null);
        generation = rows.get(data.generationId("document-fixture", "parent-child"));
        equal(settings, ((Map<?, ?>) readGeneration.invoke(data, generation)).get("indexSettings"),
                "不带新配置的阶段更新保留代次父长度");
        var generalSettings = new LinkedHashMap<String, Object>();
        generalSettings.put("chunkStrategy", "GENERAL"); generalSettings.put("chunkSize", 500);
        generalSettings.put("chunkOverlap", 80); generalSettings.put("parentChunkSize", null);
        writeGeneration.invoke(data, "document-fixture", "parent-child", Map.of("sourceVersion", 1L,
                "indexSettings", generalSettings), "BUILDING", null);
        generation = rows.get(data.generationId("document-fixture", "parent-child"));
        equal(false, ((Map<?, ?>) readGeneration.invoke(data, generation)).get("indexSettings") instanceof Map<?, ?> map
                && map.containsKey("parentChunkSize"), "显式切换普通策略清除代次父长度");

        var row = new com.shenzhenenergy.newplatform.persistence.knowledge.KnowledgeRows.ChunkRow();
        row.id = "child-fixture"; row.knowledgeResourceId = "kb"; row.ownerPrincipalId = "owner";
        row.documentId = "document-fixture"; row.documentVersion = 1L; row.generationId = generation.id;
        row.fileId = "file"; row.ordinal = 2;
        row.createdAt = java.sql.Timestamp.from(java.time.Instant.now());
        row.updatedAt = row.createdAt;
        var roleField = row.getClass().getFields();
        boolean hasRole = java.util.Arrays.stream(roleField).anyMatch(field -> field.getName().equals("chunkRole"));
        boolean hasParent = java.util.Arrays.stream(roleField).anyMatch(field -> field.getName().equals("parentChunkId"));
        equal(true, hasRole, "ChunkRow 必须有类型化chunkRole字段");
        equal(true, hasParent, "ChunkRow 必须有类型化parentChunkId字段");
        if (hasRole) row.getClass().getField("chunkRole").set(row, "CHILD");
        if (hasParent) row.getClass().getField("parentChunkId").set(row, "parent-fixture");
        var chunk = KnowledgeData.class.getDeclaredMethod("chunk",
                com.shenzhenenergy.newplatform.persistence.knowledge.KnowledgeRows.ChunkRow.class);
        chunk.setAccessible(true);
        var projected = ((com.shenzhenenergy.newplatform.core.RecordDocument) chunk.invoke(data, row)).data();
        equal("CHILD", projected.get("chunkRole"), "chunk角色应投影");
        equal("parent-fixture", projected.get("parentChunkId"), "父块引用应投影");
        if (hasRole) row.getClass().getField("chunkRole").set(row, null);
        if (hasParent) row.getClass().getField("parentChunkId").set(row, null);
        projected = ((com.shenzhenenergy.newplatform.core.RecordDocument) chunk.invoke(data, row)).data();
        equal(false, projected.containsKey("chunkRole") || projected.containsKey("parentChunkId"),
                "历史chunk空字段不应增加新投影键");
    }

    private static void parentChildStatistics() {
        var config = new LinkedHashMap<String, Object>(Map.of("embeddingModelId", "embedding-fixture",
                "qdrantUrl", "http://127.0.0.1:6333", "chunkSize", 500, "chunkOverlap", 80,
                "chunkStrategy", "PARENT_CHILD", "parentChunkSize", 4000));
        var settings = new LinkedHashMap<String, Object>(config);
        settings.put("ocrModelId", "");
        var indexed = new LinkedHashMap<String, Object>();
        indexed.put("id", "document-indexed"); indexed.put("sourceVersion", 1L); indexed.put("status", "READY");
        indexed.put("collection", "fixture_collection"); indexed.put("activeGeneration", "generation-indexed");
        indexed.put("embeddingModelId", "embedding-fixture"); indexed.put("embeddingModelVersion", 1L);
        indexed.put("chunkCount", 15); indexed.put("indexConfig", Map.of("qdrantUrl", "http://127.0.0.1:6333"));
        indexed.put("indexSettings", settings);
        var chunks = new ArrayList<KnowledgeStatistics.ChunkCounts>();
        chunks.add(new KnowledgeStatistics.ChunkCounts("document-indexed", "generation-indexed", 15, 11));
        var summary = KnowledgeStatistics.summarize(List.of(indexed), chunks, config, 1L);
        equal(15L, summary.get("chunkCount"), "父子统计保留全部持久化行数量");
        equal(11L, summary.get("vectorCount"), "父块不计为向量记录");
        equal(100.0, summary.get("vectorCoverage"), "父块不进入向量覆盖率分母");
        config.put("chunkStrategy", "GENERAL");
        summary = KnowledgeStatistics.summarize(List.of(indexed), chunks, config, 1L);
        equal(15L, summary.get("chunkCount"), "切回普通配置时仍统计活动父子代全部行");
        equal(11L, summary.get("vectorCount"), "切回普通配置时仍排除活动父块向量");
        equal(100.0, summary.get("vectorCoverage"), "切回普通配置时活动父子向量覆盖率保持100%");
        equal(true, summary.get("rebuildRequired"), "活动父子代与普通配置不一致时要求重建");
        config.put("chunkStrategy", "PARENT_CHILD");

        var unindexed = new LinkedHashMap<String, Object>();
        unindexed.put("id", "document-unindexed"); unindexed.put("sourceVersion", 1L);
        unindexed.put("status", "FAILED"); unindexed.put("collection", ""); unindexed.put("jobId", "generation-unindexed");
        chunks.add(new KnowledgeStatistics.ChunkCounts("document-unindexed", "generation-unindexed", 2, 1));
        summary = KnowledgeStatistics.summarize(List.of(indexed, unindexed), chunks, config, 1L);
        equal(17L, summary.get("chunkCount"), "未索引文档的父子行仍计入切片数");
        equal(11L, summary.get("vectorCount"), "未索引子块不算向量");
        equal(91.66666666666667, summary.get("vectorCoverage"), "未索引子块拉低覆盖率，父块不参与分母");

        var reindexing = Map.<String, Object>of("id", "document-indexed", "sourceVersion", 2L,
                "jobId", "generation-rebuilding", "status", "INTERRUPTED", "previousIndex", indexed);
        chunks.add(new KnowledgeStatistics.ChunkCounts("document-indexed", "generation-rebuilding", 100, 100));
        summary = KnowledgeStatistics.summarize(List.of(reindexing), chunks, config, 1L);
        equal(15L, summary.get("chunkCount"), "重建中只统计历史活动代际");
        equal(11L, summary.get("vectorCount"), "重建中保留历史活动代际的向量数");
        equal(1L, summary.get("failedDocumentCount"), "中断文档仍计入失败数");
        equal(1L, summary.get("indexMismatchCount"), "历史活动代际来源版本漂移仍要求重建");

        var ordinaryConfig = Map.<String, Object>of("chunkSize", 1000, "chunkOverlap", 150);
        var ordinary = new LinkedHashMap<String, Object>();
        ordinary.put("id", "document-ordinary"); ordinary.put("sourceVersion", 1L);
        ordinary.put("collection", "ordinary_collection"); ordinary.put("activeGeneration", "ordinary-generation");
        ordinary.put("embeddingModelId", "embedding-fixture"); ordinary.put("embeddingModelVersion", 1L);
        ordinary.put("chunkCount", 1); ordinary.put("indexSettings", ordinaryConfig);
        ordinary.put("indexConfig", Map.of());
        var ordinaryChunks = List.of(new KnowledgeStatistics.ChunkCounts("document-ordinary", "ordinary-generation", 2, 2));
        summary = KnowledgeStatistics.summarize(List.of(ordinary), ordinaryChunks, ordinaryConfig, 1L);
        equal(2L, summary.get("chunkCount"), "普通策略切片数按原规则统计");
        equal(1L, summary.get("vectorCount"), "普通策略向量数按原规则受代次计数约束");
        equal(50.0, summary.get("vectorCoverage"), "普通策略覆盖率仍按全部切片作分母");
        config.put("parentChunkSize", 4000);
        summary = KnowledgeStatistics.summarize(List.of(ordinary), ordinaryChunks, config, 1L);
        equal(2L, summary.get("chunkCount"), "切到父子配置时普通活动代仍统计全部普通行");
        equal(1L, summary.get("vectorCount"), "切到父子配置时普通活动代向量数不变");
        equal(50.0, summary.get("vectorCoverage"), "切到父子配置时普通活动代覆盖率按全部行计算");
        equal(true, summary.get("rebuildRequired"), "普通活动代与父子配置不一致时要求重建");
    }

    private static void equal(Object expected, Object actual, String message) {
        checks++;
        if (!Objects.equals(expected, actual)) throw new AssertionError(message + " expected=" + expected + " actual=" + actual);
    }

    private static void run(String name, List<String> failures, Checked work) {
        try { work.run(); }
        catch (Exception | AssertionError failure) {
            Throwable cause = failure.getCause() == null ? failure : failure.getCause();
            String detail = cause.getMessage() == null ? cause.toString() : cause.getMessage();
            failures.add(name + ": " + detail);
            System.out.println("FAIL " + name + ": " + detail);
        }
    }

    @FunctionalInterface private interface Checked { void run() throws Exception; }
}
