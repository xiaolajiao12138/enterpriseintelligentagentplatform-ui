package com.shenzhenenergy.newplatform.integration.gims.common.investment;

import java.math.BigDecimal;

/**
 * 合同明细记录，对应投资发展平台 ContractRecordsInvestmentPlatformImportStructure。
 */
public class QueryContractDataNewRecord {

    /**
     * 日期（记账日期最大）。
     */
    public String getvalue_date;
    /**
     * 日期（记账日期_最小）。
     */
    public String getvalue_date1;
    /**
     * 组织。
     */
    public String organization_id;
    /**
     * 项目编码。
     */
    public String proj_code;
    /**
     * 费用类型编码。
     */
    public String expense_code;
    /**
     * 合同编号。
     */
    public String contract_code;
    /**
     * 科目编码。
     */
    public String cfkmbm1;
    /**
     * 组织名称。
     */
    public String organization_name;
    /**
     * 项目名称。
     */
    public String proj_name;
    /**
     * 费用类型名称。
     */
    public String expense_name;
    /**
     * 合同名称。
     */
    public String contract_name;
    /**
     * 科目名称。
     */
    public String cfkmmc;
    /**
     * 凭证号。
     */
    public String voucher_no;
    /**
     * 单据编号。
     */
    public String order_code;
    /**
     * 单据描述。
     */
    public String order_name;
    /**
     * 累计完成金额。
     */
    public BigDecimal cmon_comp_money;
    /**
     * 来源类型。
     */
    public String fsourcetype;
    /**
     * 财务审核人。
     */
    public String auditor_name;
    /**
     * 财务审核时间。
     */
    public String complete_time;
    /**
     * 单据类型。
     */
    public String order_type_desc;
    /**
     * 合同签订金额。
     */
    public BigDecimal contract_money_rmb;
    /**
     * 合同执行进度。
     */
    public String cmon_comp_rate;
    /**
     * 合同本年预算金额。
     */
    public BigDecimal htys_money;
    /**
     * 预算执行进度。
     */
    public String ys_rate;
    /**
     * 合同本年预算发生额。
     */
    public BigDecimal htysfs_money;
    /**
     * 合同当月完成金额。
     */
    public BigDecimal mon_money;
    /**
     * 税率。
     */
    public String tax_rate;
    /**
     * id。
     */
    public String id;
    /**
     * 父级id。
     */
    public String pid;
    /**
     * 更新时间。
     */
    public String update_time;
    /**
     * 外部平台字段 type_。
     */
    public String type_;
}
