package com.shenzhenenergy.newplatform.integration.gims.common.context;

/**
 * 跨服务调用上下文 header 常量，避免各模块手写不一致的 trace/user/tenant 名称。
 */
public final class CallerContextHeaders {

    /**
     * 全链路追踪 ID。
     */
    public static final String TRACE_ID = "X-Trace-Id";

    /**
     * 入口请求 ID。
     */
    public static final String REQUEST_ID = "X-Request-Id";

    /**
     * Agent 或工具运行 ID。
     */
    public static final String RUN_ID = "X-Run-Id";

    /**
     * 租户标识。
     */
    public static final String TENANT_ID = "X-Tenant-Id";

    /**
     * 用户标识。
     */
    public static final String USER_ID = "X-User-Id";

    /**
     * 内部调用 token，用于未接入统一 IAM 前的服务间保护。
     */
    public static final String INTERNAL_TOKEN = "X-Internal-Token";

    private CallerContextHeaders() {
        // 常量类不允许实例化。
    }
}
