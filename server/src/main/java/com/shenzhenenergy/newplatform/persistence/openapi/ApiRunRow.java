package com.shenzhenenergy.newplatform.persistence.openapi;
/** Key审计的明确SQL查询条件或投影，不保存任意JSON字段。 */
public final class ApiRunRow {
    public String id;
    public String resourceId;
    public String status;
    public java.sql.Timestamp acceptedAt;
    public java.sql.Timestamp startedAt;
    public java.sql.Timestamp finishedAt;
    public String errorCode;
    public String apiKeyId;
    public String requestId;
}
