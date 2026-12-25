package com.shenzhenenergy.newplatform.integration.gims.common.capitalreport;

import java.time.Instant;

/**
 * 当前会话中可供用户确认的授权项目候选，不向模型暴露其真实项目编码。
 *
 * @param workflowId     所属工作流标识。
 * @param ordinal        用户在对话中可回复的有序序号。
 * @param projectId      服务端保存的真实项目编码。
 * @param projectName    对用户展示的项目名称。
 * @param disambiguation 用户可见的辅助区分信息。
 * @param expiresAt      候选失效时间。
 * @param consumedAt     候选被确认消费的时间。
 */
public record CapitalReportProjectCandidate(
        String workflowId,
        int ordinal,
        String projectId,
        String projectName,
        String disambiguation,
        Instant expiresAt,
        Instant consumedAt) {
}
