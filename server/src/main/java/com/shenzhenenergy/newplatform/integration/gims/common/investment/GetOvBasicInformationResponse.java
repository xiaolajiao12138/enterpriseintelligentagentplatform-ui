package com.shenzhenenergy.newplatform.integration.gims.common.investment;

import java.util.List;

/**
 * 查询海外项目基本信息的分页响应，对应投资发展平台 getOvBasicInformation。
 */
public class GetOvBasicInformationResponse {

    /**
     * 外部业务响应码。
     */
    public Long code;

    /**
     * 外部业务响应消息。
     */
    public String msg;

    /**
     * 满足条件的项目总数。
     */
    public Long total;

    /**
     * 当前页海外项目初期研判信息。
     */
    public List<OvDocInitialScreeningEntity> list;
}
