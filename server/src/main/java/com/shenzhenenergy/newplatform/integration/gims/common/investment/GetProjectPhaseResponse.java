package com.shenzhenenergy.newplatform.integration.gims.common.investment;

import java.util.List;

/**
 * 根据项目编码查询当前项目阶段的外部业务响应。
 */
public class GetProjectPhaseResponse {

    /**
     * 外部业务响应码。
     */
    public Long code;

    /**
     * 外部业务响应信息。
     */
    public String msg;

    /**
     * 项目当前阶段列表。
     */
    public List<GetProjectPhaseItem> list;
}
