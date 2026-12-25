package com.shenzhenenergy.newplatform.integration.gims.common.investment;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

/**
 * 按项目、科目和期间查询合同明细的外部业务响应，对应投资发展平台 queryContractDataNew。
 */
public class QueryContractDataNewResponse {

    /**
     * 外部业务响应码。
     */
    public Long code;

    /**
     * 外部业务响应信息。
     */
    public String msg;

    /**
     * 合同明细列表。
     */
    public List<QueryContractDataNewRecord> list;

    /**
     * 外部平台返回的合同总金额。
     */
    public BigDecimal contractTotal;

    /**
     * 合同明细中 mon_money 字段的合计，即当月完成总金额。
     */
    public BigDecimal monthlyCompletedTotal;

    /**
     * 合同明细中 cmon_comp_money 字段的合计，即累计完成总金额。
     */
    public BigDecimal cumulativeCompletedTotal;

    /**
     * 按合同编号汇总的累计完成金额，key 为 contract_code，value 为 cmon_comp_money 合计。
     */
    public Map<String, BigDecimal> cumulativeCompletedTotalByContractCode;

    /**
     * 按合同编号汇总的当月完成金额，key 为 contract_code，value 为 mon_money 合计。
     */
    public Map<String, BigDecimal> monthlyCompletedTotalByContractCode;
}
