package com.shenzhenenergy.newplatform.persistence.role;

import com.shenzhenenergy.newplatform.persistence.shared.DomainRow;

/** 平台角色主行，系统语义由服务端预置，不接受客户端指定。 */
public final class RoleRow extends DomainRow {
    public String code;
    public String name;
    public String description;
    public boolean enabled;
    public String systemRole;
    public String createdBy;
}
