package com.shenzhenenergy.newplatform.integration.gims.common.investment;

/**
 * 按 IAM 用户唯一标识查询用户信息接口响应，对应原平台 GetUserIamResultStructure。
 */
public class GetUserIamResponse {

    /**
     * 业务响应码。
     */
    public Long code;

    /**
     * 业务响应消息。
     */
    public String msg;

    /**
     * 匹配到的用户信息；未查询到用户时由下游返回空值。
     */
    public SeeeUserInfoBoUsermanageImportStructure data;
}
