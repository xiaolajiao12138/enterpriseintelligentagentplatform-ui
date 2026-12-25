package com.shenzhenenergy.newplatform.persistence.access;

import com.shenzhenenergy.newplatform.persistence.shared.DomainRow;
import java.sql.Timestamp;

/** 资源包授权的明确数据库列，不保存聚合JSON。 */
public final class BundleGrantRow extends DomainRow {
    public String bundleId;
    public String subjectType;
    public String subjectUserId;
    public String subjectOrgId;
    public String orgScope;
    public String grantedBy;
    public Timestamp grantedAt;
}
