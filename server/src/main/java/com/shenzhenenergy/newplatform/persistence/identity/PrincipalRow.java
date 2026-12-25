package com.shenzhenenergy.newplatform.persistence.identity;

import com.shenzhenenergy.newplatform.persistence.shared.DomainRow;
import java.sql.Timestamp;

/** 主体的明确数据库列，不保存聚合JSON。 */
public final class PrincipalRow extends DomainRow {
    public String principalType;
}
