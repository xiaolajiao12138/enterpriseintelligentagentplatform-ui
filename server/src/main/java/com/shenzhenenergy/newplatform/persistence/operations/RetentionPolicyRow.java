package com.shenzhenenergy.newplatform.persistence.operations;

import com.shenzhenenergy.newplatform.persistence.shared.DomainRow;

/** 五类保留日数及策略维护者；零表示永久保留。 */
public final class RetentionPolicyRow extends DomainRow {
    public String maintainedByRef;
    public int sessionDays, fileDays, knowledgeDays, usageDays, auditDays;
}
