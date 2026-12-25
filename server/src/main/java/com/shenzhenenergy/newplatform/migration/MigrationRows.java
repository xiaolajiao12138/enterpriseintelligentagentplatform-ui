package com.shenzhenenergy.newplatform.migration;

import java.sql.Timestamp;

/** 迁移专用Mapper的明确行类型；业务正文只存在于读取源行的短期内存。 */
public final class MigrationRows {
    /** 只读源行，包括墓碑与原始时间。 */
    public static final class Source {
        public String kind, id, ownerId, resourceId, payload, statusCd;
        public long version;
        public Timestamp createdAt, updatedAt;
    }

    /** 当前真实数据库身份，不包含连接凭证。 */
    public static final class DatabaseIdentity {
        public String databaseName, serverVersion, currentSchema;
        public int serverVersionNum;
    }

    /** 固定目标表的主键列，按主键定义次序排列。 */
    public static final class PrimaryKey {
        public String tableName, columnName;
        public int ordinal;
    }

    /** 仅返回主键JSON数组及数据库行摘要，绝不返回目标业务正文。 */
    public static final class Fingerprint {
        public String targetKey, targetHash;
    }

    /** 一个可重跑的离线迁移批次及已提交目标水位。 */
    public static final class Batch {
        public String id, sourceInstance, sourceSchema, targetSchema, batchStatus, sourceHash, sourceCountsJson, targetHash, errorCode, retainedFixturesHash;
    }

    /** SOURCE逐记录映射、KIND_TARGET派生差分及显式失败共用无正文账本。 */
    public static final class Item {
        public String batchId, sourceKind, sourceId, mappingScope, mappingKey, sourceHash, sourceStatusCd;
        public String targetTable, targetId, relationKey, targetHash, result, errorCode, errorType, sqlState, retentionReason, provenance;
        public Long sourceVersion;
    }

    private MigrationRows() {}
}
