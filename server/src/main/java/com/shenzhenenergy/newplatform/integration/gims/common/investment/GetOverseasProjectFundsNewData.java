package com.shenzhenenergy.newplatform.integration.gims.common.investment;

import java.math.BigDecimal;
import java.util.List;

/**
 * 新版境外项目资金汇总主体，对应投资发展平台 OverseasProjectFundsStructureStructure。
 */
public class GetOverseasProjectFundsNewData {

    /**
     * 组织全称。
     */
    public String factoryFullName;

    /**
     * 项目编码。
     */
    public String projCode;

    /**
     * 项目名称。
     */
    public String projName;

    /**
     * 项目汇总科目树。
     */
    public List<GetOverseasProjectFundsNewSummary> summaryList;

    /**
     * 项目投资总额。
     */
    public BigDecimal totalInvestment;

    /**
     * 项目支出总额。
     */
    public BigDecimal totalExpenditure;

    /**
     * 支出总额占投资总额比例。
     */
    public String totalProportion;

    /**
     * 合同签署总额。
     */
    public BigDecimal totalAmountSigned;

    /**
     * 合同已支付总额。
     */
    public BigDecimal totalContractAmount;

    /**
     * 费用报销已支付总额。
     */
    public BigDecimal totalReimbursementAmount;

    /**
     * 科目明细请求地址。
     */
    public String topUrl;
}
