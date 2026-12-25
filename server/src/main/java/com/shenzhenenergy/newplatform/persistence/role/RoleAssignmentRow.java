package com.shenzhenenergy.newplatform.persistence.role;

import com.shenzhenenergy.newplatform.persistence.shared.DomainRow;

/** 个人或组织角色分配，个人授权不随调岗改写。 */
public final class RoleAssignmentRow extends DomainRow {
    public String roleId;
    public String roleName;
    public String subjectType;
    public String subjectUserId;
    public String subjectOrgId;
    /**
     * 查询时关联本地已同步资料的名称，不作为授权身份或持久化字段。
     */
    public String subjectName;
    public String orgScope;
    public String grantedBy;
}
