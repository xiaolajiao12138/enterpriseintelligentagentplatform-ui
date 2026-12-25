package com.shenzhenenergy.newplatform.integration.gims.common.investment;

import java.util.List;

/**
 * 获取用户名下项目编码接口处理后的响应。
 */
public class GetPermissionLogicResponse {

    /**
     * 业务响应码。
     */
    public Long code;

    /**
     * 业务响应消息。
     */
    public String msg;

    /**
     * 已从原始 JSON 字符串数组解析出的项目编码列表。
     */
    public List<String> result;
}
