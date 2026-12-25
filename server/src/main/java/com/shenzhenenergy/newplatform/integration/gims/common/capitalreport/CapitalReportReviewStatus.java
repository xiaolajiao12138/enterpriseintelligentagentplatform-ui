package com.shenzhenenergy.newplatform.integration.gims.common.capitalreport;

/**
 * 资金报表 HTML 只读复审和发布资格状态。
 */
public enum CapitalReportReviewStatus {

    /**
     * HTML 已通过硬校验，等待只读复审。
     */
    VALIDATED,
    /**
     * 只读复审已通过，允许发布当前 hash 对应的文件。
     */
    APPROVED_FOR_PUBLISH,
    /**
     * 只读复审未通过，当前文件不得发布。
     */
    REJECTED
}
