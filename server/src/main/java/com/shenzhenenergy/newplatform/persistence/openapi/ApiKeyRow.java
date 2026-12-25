package com.shenzhenenergy.newplatform.persistence.openapi;

import com.shenzhenenergy.newplatform.persistence.shared.DomainRow;
import java.sql.Timestamp;

/** 平台API Key的明确数据库列，不保存聚合JSON。 */
public final class ApiKeyRow extends DomainRow {
    public String principalId;
    public String name;
    public String ownerOrgId;
    public String description;
    public String secretDigest;
    public String secretPrefix;
    public boolean enabled;
    public Timestamp expiresAt;
    public Timestamp revokedAt;
    public String createdBy;
    public Timestamp businessCreatedAt;
    public Timestamp businessUpdatedAt;
}
