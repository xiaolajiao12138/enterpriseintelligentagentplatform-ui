package com.shenzhenenergy.newplatform.integration.gims.common.capitalreport;

import java.time.Instant;

/**
 * 外部资金数据不可变快照的引用和完整性信息，不包含资金正文。
 *
 * @param dataRef       数据快照引用。
 * @param workflowId    所属工作流标识。
 * @param dataHash      经规范化数据计算的 SHA-256 hash。
 * @param dataAsOf      数据时点。
 * @param sourceSummary 已脱敏的来源摘要。
 * @param createdAt     快照创建时间。
 */
public record CapitalReportDataReference(
        String dataRef,
        String workflowId,
        String dataHash,
        Instant dataAsOf,
        String sourceSummary,
        Instant createdAt) {
}
