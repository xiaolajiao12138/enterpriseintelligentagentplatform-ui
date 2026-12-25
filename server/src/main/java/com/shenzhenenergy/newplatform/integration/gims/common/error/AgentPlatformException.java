package com.shenzhenenergy.newplatform.integration.gims.common.error;

import com.shenzhenenergy.newplatform.core.ApiException;

import java.util.Map;

/**
 * 旧 GIMS 客户端使用的异常形状，映射到新平台统一的 ApiException。
 * 保留旧 errorCode/details 访问方式，迁移客户端方法时不重复改写业务错误分支。
 */
public class AgentPlatformException extends ApiException {
    private final AgentPlatformErrorCode errorCode;
    private final String traceId;
    private final String requestId;
    private final String runId;
    private final Map<String, Object> details;

    public AgentPlatformException(AgentPlatformErrorCode errorCode, String message) {
        this(errorCode, message, null, null, null, Map.of());
    }

    public AgentPlatformException(AgentPlatformErrorCode errorCode, String message,
                                  String traceId, String requestId, String runId,
                                  Map<String, Object> details) {
        super(status(errorCode), errorCode == null ? AgentPlatformErrorCode.INTERNAL_ERROR.name() : errorCode.name(), message);
        this.errorCode = errorCode == null ? AgentPlatformErrorCode.INTERNAL_ERROR : errorCode;
        this.traceId = traceId;
        this.requestId = requestId;
        this.runId = runId;
        this.details = details == null ? Map.of() : Map.copyOf(details);
    }

    public AgentPlatformErrorCode errorCode() {
        return errorCode;
    }

    public String traceId() {
        return traceId;
    }

    public String requestId() {
        return requestId;
    }

    public String runId() {
        return runId;
    }

    public Map<String, Object> details() {
        return details;
    }

    private static int status(AgentPlatformErrorCode code) {
        if (code == null) return 500;
        return switch (code) {
            case VALIDATION_FAILED -> 400;
            case PERMISSION_DENIED -> 403;
            case DEPENDENCY_NOT_CONFIGURED -> 424;
            case TIMEOUT -> 504;
            case RATE_LIMITED -> 429;
            case DOWNSTREAM_UNAVAILABLE -> 502;
            default -> 500;
        };
    }
}
