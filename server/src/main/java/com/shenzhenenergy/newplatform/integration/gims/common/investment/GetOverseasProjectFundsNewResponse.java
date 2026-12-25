package com.shenzhenenergy.newplatform.integration.gims.common.investment;

/**
 * 查询新版境外项目资金汇总的外部业务响应，对应投资发展平台 getOverseasProjectFundsNew。
 */
public class GetOverseasProjectFundsNewResponse {

    /**
     * 外部业务响应码。
     */
    public Long code;

    /**
     * 外部业务响应信息。
     */
    public String msg;

    /**
     * 境外项目资金汇总数据。
     */
    public GetOverseasProjectFundsNewData list;
}
