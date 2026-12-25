package com.shenzhenenergy.newplatform.persistence.externalauth;

import com.shenzhenenergy.newplatform.persistence.shared.DomainRow;

/** 外部认证领域类型列；凭证仅保存引用，审计不保存票据与外部响应。 */
public final class AuthLoginEventRow extends DomainRow {
    /** 仅查询投影，不持久化额外用户正文。 */
    public String userDisplayName;
    public String connectorName;
    public String connectorId;
    public String entryCode;
    public String userId;
    public String sessionId;
    public String outcome;
    public String errorCode;
    public String requestId;
    public String traceId;
    public long durationMs;
}
