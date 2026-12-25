package com.shenzhenenergy.newplatform.persistence.operations;

import com.shenzhenenergy.newplatform.persistence.shared.DomainRow;
import java.sql.Timestamp;

/** 审计事实的查询列与原始摘要证据；hashBodyJson 仅供原链校验，不是业务 payload。 */
public final class AuditRow extends DomainRow {
    /** 固定11个正文列的存在位；不承载字段值，不代替原始审计摘要。 */
    public int bodyFieldMask;
    public String actorRef, runId, executionRef, resourceRef, apiKeyId, requestId, module, actionCode;
    public Timestamp occurredAt;
    public Long durationMs;
    public String errorCode, errorType, toolName, details;
    public Long chainSequence;
    public String previousHash, eventHash;
    public Integer hashFormatVersion;
    public String hashBodyJson;
}
