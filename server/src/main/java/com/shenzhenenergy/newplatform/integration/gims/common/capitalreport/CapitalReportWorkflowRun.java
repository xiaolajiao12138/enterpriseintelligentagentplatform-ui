package com.shenzhenenergy.newplatform.integration.gims.common.capitalreport;

import java.time.Instant;

/**
 * 资金报表一次运行的权威状态快照，不承载完整资金正文。
 *
 * @param workflowId        工作流主键。
 * @param tenantId          租户标识。
 * @param userId            用户标识。
 * @param sessionId         固定绑定 Agent 的会话标识。
 * @param runId             当前运行标识。
 * @param projectId         经服务端授权确认的项目编码。
 * @param projectName       用户可见的已确认项目名称。
 * @param status            当前工作流状态。
 * @param lastSuccessStatus 最近一次成功完成的状态，用于失败恢复。
 * @param version           乐观锁版本号。
 * @param createdAt         创建时间。
 * @param updatedAt         最后更新时间。
 */
public record CapitalReportWorkflowRun(
        String workflowId,
        String tenantId,
        String userId,
        String sessionId,
        String runId,
        String projectId,
        String projectName,
        CapitalReportWorkflowStatus status,
        CapitalReportWorkflowStatus lastSuccessStatus,
        long version,
        Instant createdAt,
        Instant updatedAt) {
}
