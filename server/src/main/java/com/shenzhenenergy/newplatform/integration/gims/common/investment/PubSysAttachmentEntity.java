package com.shenzhenenergy.newplatform.integration.gims.common.investment;

import java.time.ZonedDateTime;

/**
 * 投资发展平台附件实体，字段名保持原平台 PubSysAttachmentEntity 结构。
 */
public class PubSysAttachmentEntity {

    /**
     * 主键ID。
     */
    public Long id;
    /**
     * 项目编码。
     */
    public String fCode;
    /**
     * 表单附件关联ID。
     */
    public Long attachmentMapId;
    /**
     * 附件地址。
     */
    public String attachmentUrl;
    /**
     * 附件名称。
     */
    public String attachmentName;
    /**
     * 附件类型（如：pdf, docx, jpg）
     */
    public String attachmentType;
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
     * 是否删除：0=否，1=是。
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
    /**
     * 归档状态。
     */
    public Long archivedStatus = 0L;
}
