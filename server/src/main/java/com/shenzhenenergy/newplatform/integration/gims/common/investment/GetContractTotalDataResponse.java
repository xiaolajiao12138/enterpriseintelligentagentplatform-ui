package com.shenzhenenergy.newplatform.integration.gims.common.investment;

import java.math.BigDecimal;

/**
 * 查询项目合同签署与支付总额的外部业务响应，对应投资发展平台 getcontractTotalData。
 */
public class GetContractTotalDataResponse {

    /**
     * 外部业务响应码。
     */
    public Long code;

    /**
     * 外部业务响应信息。
     */
    public String msg;

    /**
     * 合同签署总额。
     */
    public BigDecimal contractSigningTotal;

    /**
     * 合同已支付总额。
     */
    public BigDecimal contractPaymentTotal;
}
