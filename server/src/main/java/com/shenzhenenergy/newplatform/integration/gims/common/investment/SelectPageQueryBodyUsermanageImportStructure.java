package com.shenzhenenergy.newplatform.integration.gims.common.investment;

/**
 * 按部门分页查询人员接口入参，对应原平台 SelectPageQueryBodyUsermanageImportStructure。
 */
public class SelectPageQueryBodyUsermanageImportStructure {

    /**
     * 用户 ID。
     */
    public String userId;

    /**
     * 用户唯一标识。
     */
    public String userName;

    /**
     * 用户显示名称，可能重复。
     */
    public String displayName;

    /**
     * 手机号码。
     */
    public String phone;

    /**
     * 部门 ID 集合。
     */
    public String departmentIds;

    /**
     * 部门名称集合。
     */
    public String departmentNames;

    /**
     * 岗位 ID 集合。
     */
    public String positionIds;

    /**
     * 岗位名称集合。
     */
    public String positionNames;

    /**
     * 是否递归查询子部门。
     */
    public String deptRecursive;

    /**
     * 公司 ID 集合。
     */
    public String companyIds;

    /**
     * 公司名称集合。
     */
    public String companyNames;

    /**
     * 角色 ID 集合。
     */
    public String roleIds;

    /**
     * 角色编码集合。
     */
    public String roleCodes;

    /**
     * 角色名称集合。
     */
    public String roleNames;

    /**
     * 用户 ID 集合。
     */
    public String userIds;

    /**
     * 用户状态。
     */
    public String state;

    /**
     * 页码，从 1 开始。
     */
    public Long page;

    /**
     * 每页记录数。
     */
    public Long size;
}
