package com.shenzhenenergy.newplatform.integration.gims.common.investment;

import java.util.List;

/**
 * 查询海外项目基本信息的分页请求，对应投资发展平台 getOvBasicInformation。
 */
public class GetOvBasicInformationRequest {

    /**
     * 可选项目编码列表；为空时按分页条件查询。
     */
    public List<String> code;

    /**
     * 页码，从 1 开始。
     */
    public Long page;

    /**
     * 每页记录数。
     */
    public Long size;
}
