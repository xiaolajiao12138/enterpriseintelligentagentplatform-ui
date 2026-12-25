package com.shenzhenenergy.newplatform.integration.gims.common.capitalreport;

import java.math.BigDecimal;
import java.util.List;

/**
 * 资金汇总接口返回的科目树节点，金额均以元为单位。
 */
public record OverseasProjectFundsSubject(
        String subjCode,
        String subjName,
        String vyear,
        Long period,
        String sealTime,
        BigDecimal amtValue,
        String url,
        List<OverseasProjectFundsSubject> children,
        BigDecimal monthlyTotalAmount,
        BigDecimal totalAnnualAmount) {
}
