package com.shenzhenenergy.newplatform.persistence.externalauth;

import com.shenzhenenergy.newplatform.persistence.shared.DomainRow;

/** 外部认证领域类型列；凭证仅保存引用，审计不保存票据与外部响应。 */
public final class AuthConfigEventRow extends DomainRow {
    public String actorId;
    public String entityType;
    public String entityId;
    public String beforeJson;
    public String afterJson;
}
