package com.shenzhenenergy.newplatform.persistence.openapi;
/** Key审计的明确SQL查询条件或投影，不保存任意JSON字段。 */
public final class ApiRequestFilter {
    public java.sql.Timestamp from;
    public java.sql.Timestamp to;
    public String keyId;
    public String path;
    public String method;
    public String requestId;
    public Integer httpStatus;
    public String outcome;
    /** 明细展示文本的字面包含搜索，不读取请求正文或凭证。 */
    public String q;
    /** 可选模型标识/名称/提供方模型筛选，通过存在性关联保持请求计数不重复。 */
    public String model;
}
