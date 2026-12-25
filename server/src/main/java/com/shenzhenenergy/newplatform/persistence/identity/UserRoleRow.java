package com.shenzhenenergy.newplatform.persistence.identity;
import com.shenzhenenergy.newplatform.persistence.shared.DomainRow;
/** 人员角色，多值字段独立成行并保留顺序及来源元数据。 */
public final class UserRoleRow extends DomainRow {
    public String userId;
    public String roleCode;
    public int ordinal;
}
