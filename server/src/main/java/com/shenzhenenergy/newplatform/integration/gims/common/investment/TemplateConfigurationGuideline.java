package com.shenzhenenergy.newplatform.integration.gims.common.investment;

import java.util.List;

/**
 * 模板配置项中的单条办理指引。
 */
public class TemplateConfigurationGuideline {

    /**
     * 排序序号。
     */
    public Long sort;

    /**
     * 办理事项。
     */
    public String name;

    /**
     * 关联文件地址。
     */
    public List<TemplateConfigurationGuidelineFile> fileList;

    /**
     * 联系人。
     */
    public List<TemplateConfigurationContact> contactPerson;
}
