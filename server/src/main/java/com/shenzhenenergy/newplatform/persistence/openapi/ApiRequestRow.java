package com.shenzhenenergy.newplatform.persistence.openapi;

import com.shenzhenenergy.newplatform.persistence.shared.DomainRow;
import java.sql.Timestamp;

/** Key请求审计的明确数据库列，不保存聚合JSON。 */
public final class ApiRequestRow extends DomainRow {
    public String apiKeyId;
    public String requestId;
    public String traceId;
    public String httpMethod;
    public String requestPath;
    public int httpStatus;
    public String errorCode;
    public String outcome;
    public long durationMs;
    public Timestamp requestedAt;
}
