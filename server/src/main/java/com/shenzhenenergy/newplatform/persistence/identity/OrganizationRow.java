package com.shenzhenenergy.newplatform.persistence.identity;

import com.shenzhenenergy.newplatform.persistence.shared.DomainRow;

import java.sql.Timestamp;

/** 组织的明确数据库列，不保存聚合JSON。 */
public final class OrganizationRow extends DomainRow {
    public String directorySource;
    public String parentId;
    public String name;
    public String orgType;
    public String code;
    public String companyId;
    public String companyName;
    public String parentName;
    public String description;
    public String fullName;
    public String state;
    public Long level;
    public Integer isLeaf;
    public Integer deleted;
    public boolean enabled;
    public boolean directoryPresent;
    public Timestamp syncedAt;
    public String syncBatch;
    /**
     * 仅组织目录查询返回的投影，不持久化。
     */
    public boolean hasChildren;
    public String pathJson;
}
