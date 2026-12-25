package com.shenzhenenergy.newplatform.knowledge;

import java.util.List;
import java.util.Map;

/** 知识、文件和图谱的兼容API投影；持久化使用独立领域实体及关系。 */
public final class KnowledgeTypes {
    private KnowledgeTypes() { }

    /** 文件位置按记录冻结；旧记录缺少storage时仍使用本地files/<id>。 */
    public record FileEntry(String id, String name, long size, String mimeType, String sha256,
                            String ownerId, String runId, String category, String createdAt,
                            com.shenzhenenergy.newplatform.knowledge.storage.StorageReference storage) { }

    /** 文档的活动索引仅在全部向量写入成功后切换。 */
    public record DocumentEntry(String id, String resourceId, String fileId, String name, long sourceVersion,
                                String status, String jobId, String collection, String embeddingModelId,
                                int chunkCount, String errorCode, String error, String createdAt) { }

    /**
     * 父子切片显式记录角色及父ID；旧普通切片的两个字段均为空。
     */
    public record Chunk(String id, String resourceId, String documentId, String fileId, long sourceVersion,
                        String generation, int ordinal, Integer page, String location, String text,
                        String chunkRole, String parentChunkId) {
        public Chunk(String id, String resourceId, String documentId, String fileId, long sourceVersion,
                     String generation, int ordinal, Integer page, String location, String text) {
            this(id, resourceId, documentId, fileId, sourceVersion, generation, ordinal, page, location, text, null, null);
        }
    }

    /** 入库和删除任务持久化阶段及错误，失败不会伪装成功。 */
    public record Job(String id, String resourceId, String documentId, String ownerId, String kind,
                      String status, String stage, int attempts, String errorCode, String error,
                      String createdAt, String updatedAt, Map<String, Object> details) { }

    /** 个人记忆只由显式操作建立，遗忘后正文和标签都会清空。 */
    public record Memory(String id, String ownerId, String content, List<String> tags, String contentHash,
                         String status, String createdAt, String updatedAt) { }

    /** 实体的来源关联授权文档版本，属性不会绕过来源权限。 */
    public record Entity(String id, String resourceId, String name, String type, Map<String, Object> properties,
                         List<String> sourceIds, String extractionId, long version) { }

    /** 关系由程序生成稳定引用，不能引用其他图谱的实体。 */
    public record Relation(String id, String resourceId, String fromId, String toId, String type,
                           Map<String, Object> properties, List<String> sourceIds, String extractionId, long version) { }

    /** 一个解析段落或页面，无法推断页码的格式保留空页码。 */
    public record Segment(Integer page, String location, String text) { }
}
