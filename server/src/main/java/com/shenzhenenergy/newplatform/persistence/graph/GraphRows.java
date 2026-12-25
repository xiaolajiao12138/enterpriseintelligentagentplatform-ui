package com.shenzhenenergy.newplatform.persistence.graph;

import java.sql.Timestamp;
import java.util.List;
import com.shenzhenenergy.newplatform.persistence.shared.DomainRow;

/** Graph领域固定表的类型化行；查询字段独立成列。 */
public final class GraphRows {
    private GraphRows() {}
    /** Source实体的数据库列。 */
    public static class SourceRow extends DomainRow {
        public String graphResourceId;
        public String ownerPrincipalId;
        public String sourceKind;
        public String originId;
        public String documentId;
        public String originResourceId;
        public String contentText;
        public String contentHash;
        public Long sourceVersion;
        public Timestamp sourceCreatedAt;
        /** 保留业务创建时间原串，避免数据库微秒精度及UTC格式化改写接口值。 */
        public String sourceCreatedAtIso;
    }
    /** Snapshot实体的数据库列。 */
    public static class SnapshotRow extends DomainRow {
        public String documentId;
        public String sourceId;
        public String graphResourceId;
        public Long sourceVersion;
        public String fileId;
        public String generationId;
        public String originalGenerationId;
        public String contentHash;
        public String snapshotState;
    }
    /** Extraction实体的数据库列。 */
    public static class ExtractionRow extends DomainRow {
        public String graphResourceId;
        public String ownerPrincipalId;
        public String extractionStatus;
        public String modelResourceId;
        public String modelRevisionId;
        public Long modelVersion;
        public String executionRef;
        public String sourceHash;
        public Timestamp startedAt;
        public Timestamp completedAt;
        public String errorCode;
        public String errorMessage;
        public Boolean legacyFailureShape;
        /** 原String时间和固定字段存在性独立保存，投影不凭空补默认字段。 */
        public Long projectionFields;
        public String sourceCreatedAtText;
        public String sourceCompletedAtText;
    }
    /** Entity实体的数据库列。 */
    public static class EntityRow extends DomainRow {
        public String graphResourceId;
        public String ownerPrincipalId;
        public String name;
        public String entityType;
        public String propertiesJson;
        public String extractionId;
        public Long entityVersion;
    }
    /** EntityVersion实体的数据库列。 */
    public static class EntityVersionRow extends DomainRow {
        public String entityId;
        public String graphResourceId;
        public String ownerPrincipalId;
        public Long versionNo;
        public String name;
        public String entityType;
        public String propertiesJson;
        public String extractionId;
        public Boolean archived;
    }
    /** Relation实体的数据库列。 */
    public static class RelationRow extends DomainRow {
        public String graphResourceId;
        public String ownerPrincipalId;
        public String fromEntityId;
        public String toEntityId;
        public String name;
        public String relationType;
        public String propertiesJson;
        public String extractionId;
        public Long relationVersion;
    }
    /** RelationVersion实体的数据库列。 */
    public static class RelationVersionRow extends DomainRow {
        public String relationId;
        public String graphResourceId;
        public String ownerPrincipalId;
        public Long versionNo;
        public String fromEntityId;
        public String toEntityId;
        public String name;
        public String relationType;
        public String propertiesJson;
        public String extractionId;
        public Boolean archived;
    }
    /** EntitySource实体的数据库列。 */
    public static class EntitySourceRow extends DomainRow {
        public String entityId;
        public Long entityVersion;
        public String sourceSnapshotId;
        public String graphResourceId;
        public Integer ordinal;
    }
    /** RelationSource实体的数据库列。 */
    public static class RelationSourceRow extends DomainRow {
        public String relationId;
        public Long relationVersion;
        public String sourceSnapshotId;
        public String graphResourceId;
        public Integer ordinal;
    }
    /** ExtractionSource实体的数据库列。 */
    public static class ExtractionSourceRow extends DomainRow {
        public String extractionId;
        public String sourceSnapshotId;
        public String graphResourceId;
        public Integer ordinal;
    }
    /** 固定Mapper支持的筛选条件，空条件不拼接任意SQL。 */
    public static class Query {
        /** 页面计数与读取共用来源授权范围，不在分页后裁剪权限。 */
        public com.shenzhenenergy.newplatform.core.PageRequest page;
        public List<String> allowedResourceIds;
        public String q;
        public String resourceId;
        public String endpointId;
        public String entityId;
        public String relationId;
        public String extractionId;
        public String sourceId;
        public String sourceKind;
        public String contentHash;
        public String entityName;
        public String entityType;
        public String relationName;
        public String relationType;
        public Long entityVersion;
        public Long relationVersion;
        public Long versionNo;
        public Boolean archivedOnly;
    }

    /** 实体和关系版本合并分页后返回的固定引用，仅投影本页正文。 */
    public static class VersionRef {
        public String id;
        public String versionKind;
    }
}
