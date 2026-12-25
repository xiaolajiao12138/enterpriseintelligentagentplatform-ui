package com.shenzhenenergy.newplatform.integration.gims.common.investment;

/**
 * 查询海外全生命周期字段中文解释的响应，对应投资发展平台 GetParameterKeyValueResultStructure。
 */
public class GetParameterKeyValueResponse {

    /**
     * 外部业务响应码。
     */
    public Long code;
    /**
     * 外部业务响应消息。
     */
    public String msg;
    /**
     * 按 type 返回的字段编码与中文解释。
     */
    public GetParameterKeyValueData data;
}
