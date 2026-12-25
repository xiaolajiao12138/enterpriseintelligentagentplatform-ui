package com.shenzhenenergy.newplatform.integration.gims.common.investment;

import java.util.List;

/**
 * 项目模板配置项数据。
 */
public class TemplateConfigurationData {

    /**
     * 工作内容。
     */
    public String workContent;

    /**
     * 工作主要内容。
     */
    public String mainContent;

    /**
     * 负责部门。
     */
    public String responsibleUnit;

    /**
     * 前置条件。
     */
    public String predecessor;

    /**
     * 材料清单。
     */
    public List<TemplateConfigurationMaterial> billMaterials;

    /**
     * 办理指引。
     */
    public List<TemplateConfigurationGuideline> guidelinesHandling;
}
