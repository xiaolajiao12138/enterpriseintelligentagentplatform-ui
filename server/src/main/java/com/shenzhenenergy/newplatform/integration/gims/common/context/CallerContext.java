package com.shenzhenenergy.newplatform.integration.gims.common.context;

/**
 * 跨服务调用方上下文，统一承载租户、用户和链路追踪字段。
 *
 * @param tenantId  租户标识。
 * @param userId    用户标识。
 * @param traceId   链路追踪 ID。
 * @param requestId 入口请求 ID。
 * @param runId     单次 Agent 或工具运行 ID。
 */
public record CallerContext(
        String tenantId,
        String userId,
        String traceId,
        String requestId,
        String runId
) {
    /**
     * 空值归一化为空字符串，方便写入日志和 header 时避免 null 判断分散。
     */
    public CallerContext {
        tenantId = tenantId == null ? "" : tenantId;
        userId = userId == null ? "" : userId;
        traceId = traceId == null ? "" : traceId;
        requestId = requestId == null ? "" : requestId;
        runId = runId == null ? "" : runId;
    }
}
