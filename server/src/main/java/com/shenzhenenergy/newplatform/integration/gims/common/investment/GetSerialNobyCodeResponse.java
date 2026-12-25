package com.shenzhenenergy.newplatform.integration.gims.common.investment;

/**
 * 根据开发单位编码生成完整新项目编码的接口响应。
 */
public class GetSerialNobyCodeResponse {

    /**
     * 外部业务响应码。
     */
    public Long code;

    /**
     * 外部业务响应消息。
     */
    public String msg;

    /**
     * 外部平台生成的完整新项目编码。
     */
    public String result;
}
