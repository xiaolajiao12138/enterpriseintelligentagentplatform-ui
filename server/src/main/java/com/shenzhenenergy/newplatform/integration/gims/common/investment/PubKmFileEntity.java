package com.shenzhenenergy.newplatform.integration.gims.common.investment;

import java.time.ZonedDateTime;

/**
 * 投资发展平台知识库文档实体，完整保留 getLoadDocData 返回的源字段及类型。
 */
public class PubKmFileEntity {

    /**
     * 主键。
     */
    public Long id;

    /**
     * 创建者。
     */
    public String createdBy;

    /**
     * 更新者。
     */
    public String updatedBy;

    /**
     * 知识库分类id。
     */
    public Long categoryFkId;

    /**
     * 文件名称。
     */
    public String fileName;

    /**
     * 文件路径。
     */
    public String fileUrl;

    /**
     * 上传时间。
     */
    public ZonedDateTime uploadTime;

    /**
     * 上传人。
     */
    public String uploader;

    /**
     * 文件大小。
     */
    public Long sizeBytes;

    /**
     * 是否删除，沿用外部平台默认值 0。
     */
    public Long isDeleted = 0L;

    /**
     * 创建时间。
     */
    public ZonedDateTime createdAt;

    /**
     * 更新时间。
     */
    public ZonedDateTime updatedAt;

    /**
     * 版本。
     */
    public String version;

    /**
     * 模板名称。
     */
    public String modelName;

    /**
     * 阶段名称。
     */
    public String stageName;

    /**
     * 文件类型（模板/上传）。
     */
    public String fileType;

    /**
     * 文件说明。
     */
    public String description;

    /**
     * 模板id。
     */
    public Long modelId;

    /**
     * item的id。
     */
    public Long itemId;

    /**
     * 是否必填。
     */
    public String needed;

    /**
     * 子节点对齐方向。
     */
    public String align;
}
