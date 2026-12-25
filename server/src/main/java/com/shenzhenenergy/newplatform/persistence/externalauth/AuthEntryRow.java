package com.shenzhenenergy.newplatform.persistence.externalauth;

import com.shenzhenenergy.newplatform.persistence.shared.DomainRow;

/** 外部认证领域类型列；凭证仅保存引用，审计不保存票据与外部响应。 */
public final class AuthEntryRow extends DomainRow {
    public String connectorId;
    public boolean enabled;
    public String credentialLocation;
    public String credentialName;
    public String defaultTarget;
    public String targetAllowlistJson;
}
