package com.shenzhenenergy.newplatform.integration.gims.common.investment;

import java.time.LocalDate;

/**
 * 查询部门信息接口的部门数据，对应原平台 DepartmentInfoVoUsermanageImportStructure。
 */
public class DepartmentInfoVoUsermanageImportStructure {

    /**
     * 部门 ID。
     */
    public String id;

    /**
     * 部门名称。
     */
    public String name;

    /**
     * 部门编码。
     */
    public String code;

    /**
     * 公司 ID。
     */
    public Long companyId;

    /**
     * 上级部门 ID。
     */
    public String parentId;

    /**
     * 部门层级。
     */
    public Long level;

    /**
     * 是否叶子部门。
     */
    public Long isLeaf;

    /**
     * 上级部门名称。
     */
    public String parentName;

    /**
     * 部门状态。
     */
    public String state;

    /**
     * 部门描述。
     */
    public String description;

    /**
     * 数据来源。
     */
    public String source;

    /**
     * 部门简称。
     */
    public String departShort;

    /**
     * 排序序号。
     */
    public Long sort;

    /**
     * 部门全称。
     */
    public String fullName;

    /**
     * 公司名称。
     */
    public String companyName;

    /**
     * 创建日期。
     */
    public LocalDate createdTime;

    /**
     * 更新日期。
     */
    public LocalDate updatedTime;

    /**
     * 删除标记。
     */
    public Long deleted;

    /**
     * 部门类型。
     */
    public String type;

    /**
     * 外部部门 ID。
     */
    public String deptId;

    /**
     * 上级负责人。
     */
    public String superLeader;

    /**
     * 层级 ID。
     */
    public String hierarchyId;

    /**
     * 当前负责人。
     */
    public String thisLeader;
}
