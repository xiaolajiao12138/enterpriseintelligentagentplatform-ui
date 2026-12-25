package com.shenzhenenergy.newplatform.integration.gims.common.investment;

import java.util.List;

/**
 * 查询海外项目股东信息的响应；OpenAPI 未声明统一外层字段，保留已知通用字段。
 */
public class GetOvProjectInfoShareholdersResponse {

    /**
     * 外部业务响应码。
     */
    public Long code;

    /**
     * 外部业务响应消息。
     */
    public String msg;

    /**
     * 按项目编码查询到的股东架构列表。
     */
    public List<OvProjectInfoShareholdersResultItem> list;
}
