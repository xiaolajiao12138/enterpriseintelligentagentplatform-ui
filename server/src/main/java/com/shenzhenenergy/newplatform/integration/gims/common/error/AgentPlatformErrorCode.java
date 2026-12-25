package com.shenzhenenergy.newplatform.integration.gims.common.error;

/**
 * Agent 平台统一错误码，跨 REST、SSE 和工具调用链路表达同一类失败语义。
 */
public enum AgentPlatformErrorCode {

    /**
     * 同一会话已有另一轮后台生成，用户等待或明确停止后再提交。
     */
    SESSION_BUSY(false),
    /**
     * 原生事件或其可恢复展示超过可靠链路容量限制。
     */
    PAYLOAD_TOO_LARGE(false),
    /**
     * 已提交水位内缺少恢复事件，需要重新读取服务端快照。
     */
    RECOVERY_GAP(false),
    PROCESS_RESTART(false),
    POOL_REJECTED(true),
    DB_WRITE_FAILED(true),

    /**
     * 查询成功但业务上没有匹配数据。
     */
    NO_DATA(false),

    /**
     * 请求参数或业务校验不通过，调用方修改请求后可重试。
     */
    VALIDATION_FAILED(false),

    /**
     * 显式 Agent 编码未注册，禁止静默 fallback 到 default-chat。
     */
    AGENT_NOT_FOUND(false),

    /**
     * 工具、SDK 或平台能力尚未接入真实执行器。
     */
    NOT_IMPLEMENTED(false),

    /**
     * 外部平台地址、凭证或适配器缺失。
     */
    DEPENDENCY_NOT_CONFIGURED(false),

    /**
     * 调用方没有访问当前工具或资源的权限。
     */
    PERMISSION_DENIED(false),

    /**
     * 当前会话已关闭长期记忆查询或写入能力。
     */
    MEMORY_DISABLED(false),

    /**
     * 当前运行已被用户显式取消或因客户端断开而终止。
     */
    CANCELLED(false),

    /**
     * 请求触发入口限流。
     */
    RATE_LIMITED(true),

    /**
     * 同一用户、项目和报备单位已有活动中的投资资料接入任务。
     */
    TASK_ALREADY_IN_PROGRESS(false),

    /**
     * 投资资料任务命中短时间重复提交冷却窗口。
     */
    SUBMISSION_THROTTLED(true),

    /**
     * 投资资料任务中没有任何可进入解析链的有效文档。
     */
    NO_SUPPORTED_DOCUMENT(false),

    /**
     * Agent 模型调用失败，不能伪装为无推荐。
     */
    MODEL_FAILED(false),

    /**
     * Agent 模型输出未通过 JSON Schema、候选或证据白名单校验。
     */
    MODEL_OUTPUT_INVALID(false),

    /**
     * 候选窗口边界过于接近，无法生成安全默认推荐。
     */
    CANDIDATE_AMBIGUOUS(false),

    /**
     * 人工确认结果版本与当前持久化版本不一致。
     */
    MATCH_RESULT_CONFLICT(false),

    /**
     * 投资资料匹配结果已经整批确认并永久锁定。
     */
    MATCH_CONFIRMATION_LOCKED(false),

    /**
     * 下游调用超时。
     */
    TIMEOUT(true),

    /**
     * 下游服务不可用或返回不可恢复错误。
     */
    DOWNSTREAM_UNAVAILABLE(true),

    /**
     * 新闻搜索已完成，但部分候选的发布时间不能确定窗口归属；是覆盖提示，不代表下游故障。
     */
    NEWS_DATE_UNCERTAIN(false),

    /**
     * 未分类内部异常。
     */
    INTERNAL_ERROR(true);

    private final boolean retryable;

    AgentPlatformErrorCode(boolean retryable) {
        this.retryable = retryable;
    }

    /**
     * 返回该错误在默认语义下是否建议调用方重试。
     *
     * @return true 表示可在退避或人工确认后重试。
     */
    public boolean retryable() {
        return retryable;
    }
}
