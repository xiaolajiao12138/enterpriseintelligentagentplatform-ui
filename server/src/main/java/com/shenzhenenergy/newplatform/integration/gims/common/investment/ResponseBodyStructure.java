package com.shenzhenenergy.newplatform.integration.gims.common.investment;

/**
 * 投资发展平台通用业务响应体，对应原始 ResponseBodyStructure。
 */
public class ResponseBodyStructure {

    /**
     * 业务响应码。
     */
    public Long code;

    /**
     * 业务响应消息。
     */
    public String msg;

    /**
     * 业务响应结果，原平台以 JSON 字符串承载复杂结果。
     */
    public String result;
}
