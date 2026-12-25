package com.shenzhenenergy.newplatform.integration.gims.common.investment;

/**
 * 查询项目模板配置项数据的外部业务响应。
 */
public class GetTemplateConfigurationResponse {

    /**
     * 外部业务响应码。
     */
    public Long code;

    /**
     * 外部业务响应信息。
     */
    public String msg;

    /**
     * 模板配置项数据。
     */
    public TemplateConfigurationData data;
}
