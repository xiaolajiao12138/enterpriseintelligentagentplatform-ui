package com.shenzhenenergy.newplatform.integration.gims.common.capitalreport;

import java.time.Instant;

/**
 * HTML 与数据快照一一对应的校验凭证，是发布生成物的唯一业务依据。
 *
 * @param receiptId       校验凭证标识。
 * @param workflowId      所属工作流标识。
 * @param dataRef         已校验的数据快照引用。
 * @param templateVersion 渲染策略或模板版本。
 * @param dataHash        数据快照 hash。
 * @param htmlHash        HTML 内容 hash。
 * @param relativePath    AgentScope 输出目录下的相对路径。
 * @param reviewStatus    当前复审和发布资格状态。
 * @param createdAt       凭证创建时间。
 * @param reviewedAt      最后复审时间。
 */
public record CapitalReportValidationReceipt(
        String receiptId,
        String workflowId,
        String dataRef,
        String templateVersion,
        String dataHash,
        String htmlHash,
        String relativePath,
        CapitalReportReviewStatus reviewStatus,
        Instant createdAt,
        Instant reviewedAt) {
}
