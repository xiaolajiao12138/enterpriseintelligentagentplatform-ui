package com.shenzhenenergy.newplatform.integration.gims.common.investment;

import java.math.BigDecimal;
import java.time.ZonedDateTime;

/**
 * 投资发展平台资产信息实体，字段名保持原平台 OvProjectInfoInvestEntity 结构。
 */
public class OvProjectInfoInvestEntity {

    /**
     * 主键。
     */
    public Long id;
    /**
     * 创建时间。
     */
    public ZonedDateTime createdTime;
    /**
     * 更新时间。
     */
    public ZonedDateTime updatedTime;
    /**
     * 创建者。
     */
    public String createdBy;
    /**
     * 更新者。
     */
    public String updatedBy;
    /**
     * 项目编码。
     */
    public String fCode;
    /**
     * 预估项目总投资额（万元，人民币）
     */
    public BigDecimal totalInvestRmb;
    /**
     * 项目收益率(%)
     */
    public BigDecimal irrProject;
    /**
     * 结算货币（美元/人民币/当地币等，从主数据获取）
     */
    public String settlementCurrency;
    /**
     * 汇率。
     */
    public BigDecimal exchangeRate;
    /**
     * 融资比例(%)
     */
    public BigDecimal financeRatio;
    /**
     * 运营期（年）
     */
    public BigDecimal operationYears;
    /**
     * 折算后总投资。
     */
    public BigDecimal totalConvertedInvestment;
    /**
     * 资本金内部收益率(%)，根据汇率自动转化成结算货币的金额。
     */
    public BigDecimal equityIrr;
    /**
     * 创建时间。
     */
    public ZonedDateTime createdAt;
    /**
     * 更新时间。
     */
    public ZonedDateTime updatedAt;
    /**
     * 是否删除。
     */
    public Long isDeleted = 0L;
    /**
     * 删除时间。
     */
    public ZonedDateTime deletedAt;
    /**
     * 删除人。
     */
    public String deletedBy;
    /**
     * 我方总投资（万元）
     */
    public BigDecimal totalInvestmentOwnside;
    /**
     * 投资收益。
     */
    public BigDecimal investmentReturn;
    /**
     * 投资回收期。
     */
    public BigDecimal investmentPaybackPeriod;
    /**
     * 资金来源。
     */
    public String fundSource;
    /**
     * 企业自有资金（万元）
     */
    public BigDecimal enterpriseOwnFunds;
    /**
     * 政府投资资金（万元）
     */
    public BigDecimal governmentInvestmentFunds;
    /**
     * 其他资金（万元）
     */
    public BigDecimal otherFunds;
    /**
     * 合作银行。
     */
    public String partnerBank;
    /**
     * 融资成本(万元)
     */
    public BigDecimal financingCost;
    /**
     * 净资产收益率(%)
     */
    public BigDecimal returnOnEquity;
}
