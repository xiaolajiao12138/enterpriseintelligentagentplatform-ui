package com.shenzhenenergy.newplatform.integration.gims.common.capitalreport;

/**
 * 资金报表工作流的权威推进状态。
 */
public enum CapitalReportWorkflowStatus {

    /**
     * 等待用户提供项目名称。
     */
    WAITING_PROJECT_NAME,
    /**
     * 等待用户确认授权项目候选。
     */
    WAITING_PROJECT_CONFIRMATION,
    /**
     * 项目已确认，尚未开始资金查询。
     */
    PROJECT_CONFIRMED,
    /**
     * 已收到 Artifact 发布成功回调。
     */
    COMPLETED,
    /**
     * 外部依赖或暂时性失败，可从最近成功状态恢复。
     */
    FAILED_RETRYABLE,
    /**
     * 参数、权限或校验失败，当前运行不可继续。
     */
    FAILED_FINAL
}
