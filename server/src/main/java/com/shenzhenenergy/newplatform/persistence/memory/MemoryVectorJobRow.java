package com.shenzhenenergy.newplatform.persistence.memory;
import com.shenzhenenergy.newplatform.persistence.shared.DomainRow;
import java.sql.Timestamp;
/** memory_vector_job 的明确列模型；公共版本及墓碑继承 DomainRow。 */
public final class MemoryVectorJobRow extends DomainRow {
    public String memoryId;
    public String sourceMemoryId;
    public String ownerPrincipalId;
    public String operation;
    public String jobStatus;
    public int attempts;
    public Timestamp nextAttemptAt;
    public String vectorCollection;
    public String vectorEndpoint;
    public String vectorCredentialRef;
    public String embeddingModelId;
    public String embeddingRevisionId;
    public Long embeddingModelVersion;
    public Integer vectorDimension;
    public String expectedContentHash;
    public String expectedContentRevisionToken;
    public String errorCode;
    public String errorMessage;
    /** 向量任务业务创建ISO时间，独立于行created_at。 */
    public String jobCreatedAtIso;
    /** 向量任务业务状态更新时间，独立于行updated_at。 */
    public String stateUpdatedAtIso;
    /** 来源以ISO表达退避时间时保留原值，数值毫秒仍由next_attempt_at表达。 */
    public String nextAttemptAtIso;
}
