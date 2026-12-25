package com.shenzhenenergy.newplatform.integration.gims.common.investment;

import java.time.ZonedDateTime;

/**
 * 新建项目固定阶段进度实体，对应外部接口 ovProjectProgressList 元素。
 */
public class OvProjectProgressEntity {

    /**
     * 阶段记录主键。
     */
    public Long id;
    /**
     * 项目编码。
     */
    public String fCode;
    /**
     * 阶段数值。
     */
    public Long fValue;
    /**
     * 阶段名称。
     */
    public String fLabel;
    /**
     * 阶段图标。
     */
    public String fIcon;
    /**
     * 操作图标。
     */
    public String fActionIcon;
    /**
     * 阶段完成进度。
     */
    public Long fProgress = 0L;
    /**
     * 阶段类型，0 表示项目主阶段。
     */
    public Long phaseType = 0L;
    /**
     * 创建时间。
     */
    public ZonedDateTime createdAt;
    /**
     * 创建人。
     */
    public String createdBy;
    /**
     * 更新时间。
     */
    public ZonedDateTime updatedAt;
    /**
     * 更新人。
     */
    public String updatedBy;
    /**
     * 删除标记。
     */
    public Long isDeleted = 0L;
    /**
     * 删除时间。
     */
    public ZonedDateTime deletedAt;
    /**
     * 删除人。
     */
    public String deletedBy;
}
