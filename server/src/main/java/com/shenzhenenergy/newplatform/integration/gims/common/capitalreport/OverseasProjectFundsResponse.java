package com.shenzhenenergy.newplatform.integration.gims.common.capitalreport;

/**
 * 境外项目资金汇总接口 `/rest/getOverseasProjectFunds` 的结构化响应。
 */
public record OverseasProjectFundsResponse(
        Long code,
        String msg,
        OverseasProjectFundsPayload list) {
}
