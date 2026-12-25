package com.shenzhenenergy.newplatform.integration.gims.common.investment;

import java.util.List;

/**
 * 项目阶段进展查询结果中的单个阶段记录。
 */
public class GetOvProjectProgressPhaseItem {

    /**
     * 项目编码。
     */
    public String fCode;

    /**
     * 阶段名称。
     */
    public String fLabel;

    /**
     * 阶段完成比例，外部系统以字符串表示小数。
     */
    public String fProgress;

    /**
     * 工作内容。
     */
    public List<String> workList;
}
