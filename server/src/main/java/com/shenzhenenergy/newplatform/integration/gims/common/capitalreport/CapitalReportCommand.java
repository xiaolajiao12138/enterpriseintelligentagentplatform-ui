package com.shenzhenenergy.newplatform.integration.gims.common.capitalreport;

/**
 * 资金报表 Agent 可以提交给工作流编排器的受限命令。
 */
public enum CapitalReportCommand {

    /**
     * 启动或恢复当前会话的资金报表流程。
     */
    START,
    /**
     * 提交用户提供的项目名称。
     */
    SUBMIT_PROJECT_NAME,
    /**
     * 提交用户确认的项目候选序号或完整名称。
     */
    CONFIRM_PROJECT,
    /**
     * 请求查询已确认项目的真实资金数据。
     */
    QUERY_CAPITAL_DATA,
    /**
     * 请求渲染和校验当前数据快照。
     */
    RENDER_AND_VALIDATE,
    /**
     * 提交对当前 HTML 的只读复审结果。
     */
    SUBMIT_REVIEW,
    /**
     * 请求发布已获得资格的生成物。
     */
    PUBLISH,
    /**
     * 查询当前流程状态，不推进业务状态机。
     */
    GET_STATUS,
    /**
     * 请求创建新会话重新处理其他业务。
     */
    REQUEST_NEW_BUSINESS_SESSION
}
