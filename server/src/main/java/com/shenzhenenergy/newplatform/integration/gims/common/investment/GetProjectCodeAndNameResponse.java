package com.shenzhenenergy.newplatform.integration.gims.common.investment;

import java.util.List;

/**
 * 查询项目编码和项目名称接口响应。
 */
public class GetProjectCodeAndNameResponse {

    /**
     * 外部业务响应码。
     */
    public Long code;

    /**
     * 外部业务响应消息。
     */
    public String msg;

    /**
     * 匹配的项目编码和项目名称列表。
     */
    public List<GetProjectCodeAndNameItem> list;
}
