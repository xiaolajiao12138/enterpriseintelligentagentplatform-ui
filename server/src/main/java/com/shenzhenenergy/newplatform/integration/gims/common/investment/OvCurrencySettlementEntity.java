package com.shenzhenenergy.newplatform.integration.gims.common.investment;

import java.math.BigDecimal;
import java.time.ZonedDateTime;

/**
 * 投资发展平台货币结算实体，字段名保持原平台 OvCurrencySettlementEntity 结构。
 */
public class OvCurrencySettlementEntity {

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
    public String code;
    /**
     * 结算比例。
     */
    public BigDecimal settlementRatio;
    /**
     * 结算货币。
     */
    public String settlementCurrency;
    /**
     * 汇率。
     */
    public BigDecimal exchangeRate;
    /**
     * 折算后金额。
     */
    public BigDecimal convertedAmount;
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
     * 备注。
     */
    public String remark;
}
