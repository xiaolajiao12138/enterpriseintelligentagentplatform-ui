package com.shenzhenenergy.newplatform.knowledge;

import com.shenzhenenergy.newplatform.core.Values;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 从真实文档活动索引和切片元数据生成统计；不把向量连接配置存在等同于向量已入库。
 */
public final class KnowledgeStatistics {
    private KnowledgeStatistics() { }

    /** 返回文档数、活动切片数、成功写入向量数及配置漂移数；覆盖率范围为0至100。 */
    public static Map<String, Object> summarize(List<Map<String, Object>> documents, List<ChunkCounts> chunkCounts,
                                               Map<String, Object> config, long modelVersion) {
        Map<DocumentGeneration, ChunkCounts> countsByGeneration = new HashMap<>();
        for (ChunkCounts counts : chunkCounts) {
            countsByGeneration.put(new DocumentGeneration(counts.documentId(), counts.generation()), counts);
        }
        long chunkCount = 0, vectorizableChunkCount = 0, vectorCount = 0, indexedDocuments = 0, failures = 0, mismatches = 0;
        String chunkStrategy = strategy(config);
        long chunkOverlap = "HEADING".equals(chunkStrategy) ? 0 : Values.number(config, "chunkOverlap", 150);
        for (Map<String, Object> document : documents) {
            Map<String, Object> active = active(document);
            String generation = Values.text(active, "activeGeneration", Values.text(document, "jobId"));
            ChunkCounts counts = countsByGeneration.get(new DocumentGeneration(Values.text(document, "id"), generation));
            long vectorizable = 0;
            if (counts != null) {
                chunkCount += counts.chunkCount();
                vectorizable = counts.vectorizableChunkCount();
            }
            vectorizableChunkCount += vectorizable;
            if (List.of("FAILED", "INTERRUPTED").contains(Values.text(document, "status"))) failures++;
            if (!Values.text(active, "collection").isBlank() && !Values.text(active, "activeGeneration").isBlank()) {
                indexedDocuments++;
                vectorCount += Math.min(vectorizable, Values.number(active, "chunkCount", 0));
                Map<String, Object> settings = Values.object(active, "indexSettings");
                // 缺少旧版切片策略快照时不能宣称一致，需显式重建补齐证据。
                if (Values.number(active, "sourceVersion", -1) != Values.number(document, "sourceVersion", -1)
                        || !Values.text(config, "embeddingModelId").equals(Values.text(active, "embeddingModelId"))
                        || modelVersion != Values.number(active, "embeddingModelVersion", -1)
                        || !KnowledgeVectorSettings.sameStore(config, Values.object(active, "indexConfig"))
                        || settings.isEmpty()
                        || !chunkStrategy.equals(strategy(settings))
                        || Values.number(config, "chunkSize", 1000) != Values.number(settings, "chunkSize", -1)
                        || chunkOverlap != Values.number(settings, "chunkOverlap", -1)
                        || "PARENT_CHILD".equals(chunkStrategy) && Values.number(config, "parentChunkSize", 4000) != Values.number(settings, "parentChunkSize", -1)
                        || !Values.text(config, "ocrModelId").equals(Values.text(settings, "ocrModelId"))) mismatches++;
            }
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("documentCount", documents.size()); result.put("chunkCount", chunkCount); result.put("vectorCount", vectorCount);
        result.put("indexedDocumentCount", indexedDocuments); result.put("failedDocumentCount", failures);
        result.put("indexMismatchCount", mismatches); result.put("rebuildRequired", mismatches > 0);
        result.put("vectorCoverage", vectorizableChunkCount == 0 ? 0.0 : vectorCount * 100.0 / vectorizableChunkCount);
        result.put("documentVectorCoverage", documents.isEmpty() ? 0.0 : indexedDocuments * 100.0 / documents.size());
        result.put("evidence", "COMMITTED_DOCUMENT_INDEX_METADATA");
        result.put("warnings", mismatches == 0 ? List.of() : List.of(Map.of("code", "INDEX_REBUILD_REQUIRED", "message", "活动索引配置与当前配置不一致或缺少策略快照，请重建")));
        return result;
    }

    /**
     * 一个文档代际的持久化切片数和可向量化切片数。
     */
    public record ChunkCounts(String documentId, String generation, long chunkCount, long vectorizableChunkCount) {
    }

    private record DocumentGeneration(String documentId, String generation) {
    }

    private static Map<String, Object> active(Map<String, Object> document) {
        Map<String, Object> previous = Values.object(document, "previousIndex");
        return Values.text(document, "collection").isBlank() && !previous.isEmpty() ? previous : document;
    }

    private static String strategy(Map<String, Object> config) {
        String value = Values.text(config, "chunkStrategy").strip();
        return value.isEmpty() ? "GENERAL" : value;
    }
}
