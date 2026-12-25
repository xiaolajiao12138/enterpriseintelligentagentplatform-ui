package com.shenzhenenergy.newplatform.integration.gims.common.investment;

/**
 * 查询项目模板配置项数据的外部业务请求。
 */
public class GetTemplateConfigurationRequest {

    /**
     * 项目名称，外部接口字段名为 code。
     */
    public String code;

    /**
     * 项目阶段。
     */
    public String projectStageName;

    /**
     * 工作内容。
     */
    public String workContent;
}
