package com.shenzhenenergy.newplatform.persistence.operations;

import com.shenzhenenergy.newplatform.persistence.shared.DomainRow;

/** 审计发生时的组织事实；ordinal 保留参与原摘要的数组顺序。 */
public final class AuditOrgRow extends DomainRow {
    public String auditId, orgId;
    public int ordinal;
}
