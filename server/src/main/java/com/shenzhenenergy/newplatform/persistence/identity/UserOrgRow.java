package com.shenzhenenergy.newplatform.persistence.identity;
import com.shenzhenenergy.newplatform.persistence.shared.DomainRow;
/** 人员组织成员，多值字段独立成行并保留顺序及来源元数据。 */
public final class UserOrgRow extends DomainRow {
    public String userId;
    public String orgId;
    public int ordinal;
}
