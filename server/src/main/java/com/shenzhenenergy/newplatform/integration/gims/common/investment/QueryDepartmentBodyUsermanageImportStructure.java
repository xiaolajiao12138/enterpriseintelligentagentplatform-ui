package com.shenzhenenergy.newplatform.integration.gims.common.investment;

/**
 * 查询部门信息接口入参，对应原平台 QueryDepartmentBodyUsermanageImportStructure。
 */
public class QueryDepartmentBodyUsermanageImportStructure {

    /**
     * 部门 ID。
     */
    public String id;

    /**
     * 部门名称。
     */
    public String name;

    /**
     * 上级部门 ID。
     */
    public String parentId;

    /**
     * 用户 ID。
     */
    public String userId;

    /**
     * 公司 ID。
     */
    public Long companyId;

    /**
     * 部门层级。
     */
    public Long level;
}
