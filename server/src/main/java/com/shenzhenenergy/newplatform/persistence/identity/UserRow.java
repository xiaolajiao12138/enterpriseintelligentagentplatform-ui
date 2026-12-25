package com.shenzhenenergy.newplatform.persistence.identity;

import com.shenzhenenergy.newplatform.persistence.shared.DomainRow;

import java.sql.Timestamp;

/** 人员的明确数据库列，不保存聚合JSON。 */
public final class UserRow extends DomainRow {
    public String profileSource;
    public String lastLoginConnectorCode;
    public String lastLoginEntryCode;
    public Timestamp lastLoginAt;
    public boolean externalAuthAvailable;
    public String displayName;
    public boolean enabled;
    public String userName;
    public String workNo;
    public String phone;
    public String email;
    public String telPhone;
    public String sex;
    public String state;
    public Integer deleted;
    /**
     * 用户中心原始元资料，不参与平台角色或授权计算。
     */
    public String companyIds;
    public String companyNames;
    public String positionIds;
    public String positionNames;
    public Timestamp profileSyncedAt;
    public Timestamp membershipSyncedAt;
    /** 单条SELECT聚合的组织/角色数组，仅作一致快照查询投影，不持久化JSON。 */
    public String orgIdsJson;
    public String rolesJson;
    public String capabilitiesJson;
    public String roleNamesJson;
    public boolean platformAdmin;
}
