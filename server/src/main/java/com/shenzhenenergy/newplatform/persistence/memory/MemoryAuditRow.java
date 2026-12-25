package com.shenzhenenergy.newplatform.persistence.memory;
import com.shenzhenenergy.newplatform.persistence.shared.DomainRow;
import java.sql.Timestamp;
/** memory_audit 的明确列模型；公共版本及墓碑继承 DomainRow。 */
public final class MemoryAuditRow extends DomainRow {
    public String memoryId;
    public String sourceMemoryId;
    public String ownerPrincipalId;
    public String actionCode;
    public String contentHash;
    public Timestamp occurredAt;
    /** 原始审计发生ISO时间；occurred_at仅用于查询。 */
    public String occurredAtIso;
}
