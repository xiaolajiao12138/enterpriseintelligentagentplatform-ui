package com.shenzhenenergy.newplatform.persistence.memory;
import com.shenzhenenergy.newplatform.persistence.shared.DomainRow;
import java.sql.Timestamp;
/** personal_memory 的明确列模型；公共版本及墓碑继承 DomainRow。 */
public final class MemoryRow extends DomainRow {
    public String ownerPrincipalId;
    public String content;
    public String contentHash;
    public String contentRevisionToken;
    public Timestamp contentUpdatedAt;
    public String memoryStatus;
    public String indexStatus;
    public String vectorCollection;
    public Integer vectorDimension;
    public String embeddingModelId;
    public String embeddingRevisionId;
    public Long embeddingModelVersion;
    public String vectorEndpoint;
    public String vectorCredentialRef;
    /** 记忆原始创建ISO时间，独立于行created_at。 */
    public String memoryCreatedAtIso;
    /** 记忆接口原始更新时间，不从内容token或行时间推导。 */
    public String memoryUpdatedAtIso;
    /** 内容时间原始ISO值；content_updated_at仅用于查询。 */
    public String contentUpdatedAtIso;
}
