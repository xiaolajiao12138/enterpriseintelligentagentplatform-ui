package com.shenzhenenergy.newplatform.persistence.identity;

import com.shenzhenenergy.newplatform.persistence.shared.DomainRow;
import java.sql.Timestamp;

/** 登录会话的明确数据库列，不保存聚合JSON。 */
public final class LoginSessionRow extends DomainRow {
    public String authConnectorId;
    public String authEntryId;
    public String externalIdentityId;
    public boolean authSourceEnabled = true;
    public String userId;
    public String sessionKind;
    public String name;
    public Timestamp expiresAt;
}
