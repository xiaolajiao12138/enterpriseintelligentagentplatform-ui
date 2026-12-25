package com.shenzhenenergy.newplatform.integration.gims.common.capitalreport;

import java.util.List;

/**
 * 资金报表工作流向 Agent 和前端返回的结构化状态，不承载项目编码、资金正文或固定对话话术。
 *
 * @param workflowId     工作流标识。
 * @param runId          当前运行标识。
 * @param status         当前工作流状态。
 * @param allowedActions 当前状态允许的下一步工作流动作；Agent 自主决定是否调用。
 * @param retryable      当前状态是否允许在依赖恢复后继续。
 */
public record CapitalReportWorkflowResponse(
        String workflowId,
        String runId,
        CapitalReportWorkflowStatus status,
        List<String> allowedActions,
        boolean retryable) {

    /**
     * 规范化允许动作集合，避免调用方修改响应内容或处理空值。
     */
    public CapitalReportWorkflowResponse {
        allowedActions = allowedActions == null ? List.of() : List.copyOf(allowedActions);
    }
}
