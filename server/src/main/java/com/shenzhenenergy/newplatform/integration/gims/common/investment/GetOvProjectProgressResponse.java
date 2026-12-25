package com.shenzhenenergy.newplatform.integration.gims.common.investment;

import java.util.List;

/**
 * 根据项目编码查询各项目阶段进展的外部业务响应。
 */
public class GetOvProjectProgressResponse {

    /**
     * 外部业务响应码。
     */
    public Long code;

    /**
     * 外部业务响应信息。
     */
    public String msg;

    /**
     * 按项目编码分组的阶段进展列表。
     */
    public List<GetOvProjectProgressItem> list;
}
