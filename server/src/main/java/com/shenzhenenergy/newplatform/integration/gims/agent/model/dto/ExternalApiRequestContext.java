package com.shenzhenenergy.newplatform.integration.gims.agent.model.dto;

/**
 * GIMS 出站请求的可选链路和用户上下文。
 */
public record ExternalApiRequestContext(
        String traceId,
        String requestId,
        String runId,
        String tenantId,
        String userId
) {
    public ExternalApiRequestContext {
        traceId = text(traceId);
        requestId = text(requestId);
        runId = text(runId);
        tenantId = text(tenantId);
        userId = text(userId);
    }

    public static ExternalApiRequestContext empty() {
        return new ExternalApiRequestContext("", "", "", "", "");
    }

    private static String text(String value) {
        return value == null ? "" : value.trim();
    }
}
