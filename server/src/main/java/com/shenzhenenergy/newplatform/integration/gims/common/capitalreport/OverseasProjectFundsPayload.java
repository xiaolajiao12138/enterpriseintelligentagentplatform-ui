package com.shenzhenenergy.newplatform.integration.gims.common.capitalreport;

import java.math.BigDecimal;
import java.util.List;

/**
 * 境外项目资金汇总主体，项目和组织字段仅用于受保护的渲染上下文。
 * 汇总金额均由上游接口计算并返回，单位为元。
 */
public record OverseasProjectFundsPayload(
        String factoryFullName,
        String projCode,
        String projName,
        String topUrl,
        List<OverseasProjectFundsSubject> summaryList,
        BigDecimal totalInvestment,
        BigDecimal totalExpenditure,
        String totalProportion,
        BigDecimal totalAmountSigned,
        BigDecimal totalContractAmount,
        BigDecimal totalReimbursementAmount) {
}
