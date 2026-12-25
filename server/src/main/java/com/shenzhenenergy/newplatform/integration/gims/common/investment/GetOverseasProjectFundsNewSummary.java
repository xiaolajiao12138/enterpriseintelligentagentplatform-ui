package com.shenzhenenergy.newplatform.integration.gims.common.investment;

import java.math.BigDecimal;
import java.util.List;

/**
 * 新版境外项目资金汇总的递归科目节点，对应投资发展平台 SummaryListStructureStructure。
 */
public class GetOverseasProjectFundsNewSummary {

    /**
     * 科目编码。
     */
    public String subjCode;

    /**
     * 科目名称。
     */
    public String subjName;

    /**
     * 年份。
     */
    public Long vyear;

    /**
     * 期间。
     */
    public Long period;

    /**
     * 组织封存时间。
     */
    public String sealTime;

    /**
     * 辅助账原币金额。
     */
    public BigDecimal amtValue;

    /**
     * 科目明细请求地址。
     */
    public String url;

    /**
     * 子级科目节点。
     */
    public List<GetOverseasProjectFundsNewSummary> children;

    /**
     * 月金额。
     */
    public BigDecimal monthlyTotalAmount;

    /**
     * 年金额。
     */
    public BigDecimal totalAnnualAmount;
}
