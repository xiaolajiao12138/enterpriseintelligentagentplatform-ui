package com.shenzhenenergy.newplatform.integration.gims.common.investment;

/**
 * 项目信息创建或修改接口处理后的响应。
 */
public class CreateAndPutProjectInformationResponse {

    /**
     * 业务响应码。
     */
    public Long code;

    /**
     * 业务响应消息。
     */
    public String msg;

    /**
     * 已从原始 JSON 字符串解析出的业务结果。
     */
    public CreateAndPutProjectInformationResult result;
}
