package com.shenzhenenergy.newplatform.persistence.access;

import com.shenzhenenergy.newplatform.persistence.shared.DomainRow;
import java.sql.Timestamp;

/** 直接资源授权的明确数据库列，不保存聚合JSON。 */
public final class ResourceGrantRow extends DomainRow {
    public String resourceId;
    public String subjectType;
    public String subjectUserId;
    public String subjectOrgId;
    public String orgScope;
    public String grantedBy;
    public Timestamp grantedAt;
}
