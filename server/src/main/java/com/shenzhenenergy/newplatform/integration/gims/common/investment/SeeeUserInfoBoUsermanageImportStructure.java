package com.shenzhenenergy.newplatform.integration.gims.common.investment;

/**
 * 按部门分页查询人员接口的用户数据，对应原平台 SeeeUserInfoBoUsermanageImportStructure。
 */
public class SeeeUserInfoBoUsermanageImportStructure {

    /**
     * 记录 ID。
     */
    public String id;

    /**
     * 用户 ID。
     */
    public String userId;

    /**
     * 用户唯一标识。
     */
    public String userName;

    /**
     * 用户显示名称。
     */
    public String displayName;

    /**
     * 工号。
     */
    public String workNo;

    /**
     * 手机号码。
     */
    public String phone;

    /**
     * 电子邮箱。
     */
    public String email;

    /**
     * 固定电话。
     */
    public String telPhone;

    /**
     * 性别。
     */
    public String sex;

    /**
     * 用户状态。
     */
    public String state;

    /**
     * 数据来源。
     */
    public String source;

    /**
     * 排序序号。
     */
    public Long sort;

    /**
     * 岗位 ID 集合。
     */
    public String positionIds;

    /**
     * 岗位名称集合。
     */
    public String positionNames;

    /**
     * 部门 ID 集合。
     */
    public String departmentIds;

    /**
     * 部门名称集合。
     */
    public String departmentNames;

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
     * 删除标记。
     */
    public Long deleted;

    /**
     * 用户扩展信息，样例未提供其内部结构。
     */
    public Object userInfoExtBo;

    /**
     * 用户教育信息，样例未提供其内部结构。
     */
    public Object userEducationBo;
}
