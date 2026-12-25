package com.shenzhenenergy.newplatform.persistence.openapi;
/** Key审计的明确SQL查询条件或投影，不保存任意JSON字段。 */
public final class ApiUsageSummary {
    public long calls;
    public long settledCalls;
    public long unknownCalls;
    public long reservedCalls;
    public long inputTokens;
    public long outputTokens;
    public long totalTokens;
    public boolean tokenTotalsKnown;
}
