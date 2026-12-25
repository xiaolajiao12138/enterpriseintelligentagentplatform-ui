package com.shenzhenenergy.newplatform.persistence.knowledge;

import com.shenzhenenergy.newplatform.persistence.shared.DomainRow;

import java.sql.Timestamp;
import java.util.List;

/** Knowledge领域固定表的类型化行；查询字段独立成列。 */
public final class KnowledgeRows {
    private KnowledgeRows() {}
    /** Document实体的数据库列。 */
    public static class DocumentRow extends DomainRow {
        public String knowledgeResourceId;
        public String ownerPrincipalId;
        public String name;
        public Long sourceVersion;
        public String documentStatus;
        public String activeGenerationId;
        public String latestJobId;
        public String errorCode;
        public String errorMessage;
        public Timestamp sourceCreatedAt;
        /** 当前顶层索引与previousIndex checkpoint独立，位图仅保存固定字段存在性。 */
        public Boolean currentIndexActive;
        public String documentEmbeddingModelId;
        public Integer documentChunkCount;
        public Long previousIndexFields;
        public String previousId;
        public String previousResourceId;
        public String previousFileId;
        public String previousName;
        public Long previousSourceVersion;
        public String previousStatus;
        public String previousJobId;
        public String previousCollection;
        public String previousEmbeddingModelId;
        public Integer previousChunkCount;
        public String previousErrorCode;
        public String previousErrorMessage;
        public String previousCreatedAt;
        public String previousActiveGeneration;
        public Long previousEmbeddingModelVersion;
        public String previousVectorType;
        public String previousVectorEndpoint;
        public String previousVectorCredentialRef;
        public Integer previousChunkSize;
        public Integer previousChunkOverlap;
        public String previousChunkStrategy;
        public Integer previousParentChunkSize;
        public String previousOcrModelId;
        /** 原String时间和固定字段存在性独立保存，投影不凭空补默认字段。 */
        public String sourceCreatedAtText;
        public Boolean documentIndexSettingsPresent;
    }

    /**
     * 统计用的文档和同一次查询中的活动代际。
     */
    public static final class StatisticsDocumentRow extends DocumentRow {
        public GenerationRow generation;
    }
    /** DocumentVersion实体的数据库列。 */
    public static class DocumentVersionRow extends DomainRow {
        public String documentId;
        public String knowledgeResourceId;
        public String ownerPrincipalId;
        public Long sourceVersion;
        public String fileId;
        public String name;
        public String sourceStatus;
        public String sourceJobId;
        public String sourceCollection;
        public String sourceEmbeddingModelId;
        public Integer sourceChunkCount;
        public String sourceErrorCode;
        public String sourceErrorMessage;
        public Timestamp sourceCreatedAt;
        public String sourceGenerationId;
        /** 原String时间和固定字段存在性独立保存，投影不凭空补默认字段。 */
        public String sourceCreatedAtText;
        public Boolean sourceIndexSettingsPresent;
    }
    /** Generation实体的数据库列。 */
    public static class GenerationRow extends DomainRow {
        public String documentId;
        public Long sourceVersion;
        public String jobId;
        public String collectionName;
        public String generationStatus;
        public String embeddingModelId;
        public String embeddingRevisionId;
        public Long embeddingModelVersion;
        public Integer vectorDimension;
        public String vectorType;
        public String vectorEndpoint;
        public String vectorCredentialRef;
        public Integer chunkSize;
        public Integer chunkOverlap;
        public String chunkStrategy;
        public Integer parentChunkSize;
        public String parserOptionsJson;
        public Integer chunkCount;
        public Timestamp activatedAt;
        public String originalGenerationId;
    }
    /** Chunk实体的数据库列。 */
    public static class ChunkRow extends DomainRow {
        public String knowledgeResourceId;
        public String ownerPrincipalId;
        public String documentId;
        public Long documentVersion;
        public String generationId;
        public String fileId;
        public Integer ordinal;
        public Integer pageNumber;
        public String sourceLocation;
        public String content;
        public String chunkRole;
        public String parentChunkId;
    }
    /** Job实体的数据库列。 */
    public static class JobRow extends DomainRow {
        public String knowledgeResourceId;
        public String documentId;
        public String sourceDocumentId;
        public String sourceFileId;
        public String ownerPrincipalId;
        public String operation;
        public String jobStatus;
        public String stage;
        public Integer attempts;
        public String generationId;
        public String cleanupCollection;
        public String vectorType;
        public String vectorEndpoint;
        public String vectorCredentialRef;
        public String embeddingRevisionId;
        public String errorCode;
        public String errorMessage;
        public Timestamp updatedStageAt;
        public Timestamp sourceCreatedAt;
        public String operationOptionsJson;
        /** 原String时间和固定字段存在性独立保存，投影不凭空补默认字段。 */
        public String sourceCreatedAtText;
        public String sourceUpdatedAtText;
    }
    /** 固定Mapper支持的筛选条件，空条件不拼接任意SQL。 */
    public static class Query {
        /** 页面查询专用参数，内部索引与恢复调用保持无界原合同。 */
        public com.shenzhenenergy.newplatform.core.PageRequest page;
        public String q;
        public String status;
        public String kind;
        public String sort;
        public String resourceId;
        public String ownerId;
        public String documentId;
        public String generationId;
        public String fileId;
        public String collectionName;
        public String vectorType;
        public String vectorEndpoint;
        public List<String> resourceIds;
        public List<String> statuses;
        public Long sourceVersion;
    }
}
