package com.shenzhenenergy.newplatform.persistence.openapi;
/** Key审计的明确SQL查询条件或投影，不保存任意JSON字段。 */
public final class ApiUsageRow {
    public String id;
    public String callId;
    public String runId;
    public String apiKeyId;
    public String requestId;
    public String modelId;
    public String modelName;
    public String model;
    public Long modelVersion;
    public String capability;
    public String status;
    public String outcome;
    public java.sql.Timestamp startedAt;
    public java.sql.Timestamp finishedAt;
    public String errorCode;
    public Long inputTokens;
    public Long outputTokens;
    public Long totalTokens;
}
