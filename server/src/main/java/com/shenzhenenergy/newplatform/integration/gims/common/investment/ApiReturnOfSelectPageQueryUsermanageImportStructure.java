package com.shenzhenenergy.newplatform.integration.gims.common.investment;

import java.util.ArrayList;
import java.util.List;

/**
 * 按部门分页查询人员接口响应，对应原平台 ApiReturnOfSelectPageQueryUsermanageImportStructure。
 */
public class ApiReturnOfSelectPageQueryUsermanageImportStructure {

    /**
     * 当前页用户数据。
     */
    public List<SeeeUserInfoBoUsermanageImportStructure> data = new ArrayList<>();

    /**
     * 接口调用是否成功。
     */
    public Boolean success;

    /**
     * 业务响应码。
     */
    public Long code;

    /**
     * 业务响应消息。
     */
    public String msg;

    /**
     * 符合筛选条件的总记录数。
     */
    public Long total;

    /**
     * 响应时间戳。
     */
    public String timestamp;
}
