package com.shenzhenenergy.newplatform.persistence.operations;

import com.shenzhenenergy.newplatform.persistence.shared.DomainRow;

/** 服务端维护的摘要链水位，与审计事件在同一事务追加。 */
public final class AuditHeadRow extends DomainRow {
    public long sequence;
    public String hash, auditEventId;
}
