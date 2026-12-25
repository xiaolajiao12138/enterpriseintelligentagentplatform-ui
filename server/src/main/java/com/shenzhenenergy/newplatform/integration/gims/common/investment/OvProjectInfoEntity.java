package com.shenzhenenergy.newplatform.integration.gims.common.investment;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.ZonedDateTime;

/**
 * 投资发展平台海外项目基本信息实体，字段名保持原平台 OvProjectInfoEntity 结构。
 */
public class OvProjectInfoEntity {

    /**
     * id。
     */
    public Long id;
    /**
     * 项目编码。
     */
    public String code;
    /**
     * 是否控股。
     */
    public String controlling;
    /**
     * 购电方。
     */
    public String buyerName;
    /**
     * 项目来源/机会介绍。
     */
    public String projectSource;
    /**
     * 项目建设内容。
     */
    public String constructionContent;
    /**
     * 招标日期（投标类时显示）
     */
    public LocalDate tenderDate;
    /**
     * 截标日期（投标类时显示）
     */
    public LocalDate bidDeadline;
    /**
     * 电价（人民币）
     */
    public BigDecimal priceRmb;
    /**
     * 电价（美分）
     */
    public BigDecimal priceCent;
    /**
     * 商密级别。
     */
    public String secrecyLevel;
    /**
     * 项目地址。
     */
    public String projectAddress;
    /**
     * 项目期数。
     */
    public String issueNumber;
    /**
     * 国际评级（惠誉）
     */
    public String fitch;
    /**
     * 国际评级（标誉）
     */
    public String brandReputation;
    /**
     * 国际评级（穆迪）
     */
    public String moody;
    /**
     * 中信保评级（主权风险）
     */
    public String sovereignRisk;
    /**
     * 中信保评级（国家风险）
     */
    public String countryRisk;
    /**
     * 是否删除。
     */
    public Long deleted = 0L;
    /**
     * 责任单位。
     */
    public String responsibleUnit;
    /**
     * 是否设立前期项目公司/代表处。
     */
    public String needPreCompany;
    /**
     * 必要性说明（需设立时必填）
     */
    public String needPreCompanyReason;
    /**
     * 占地面积（公顷）
     */
    public BigDecimal landAreaHectares;
    /**
     * 垃圾处理量（吨/日）
     */
    public BigDecimal wasteTreatmentCapacity;
    /**
     * 垃圾处理费。
     */
    public BigDecimal wasteTreatmentFee;
    /**
     * 发电小时数。
     */
    public BigDecimal powerGenerationHours;
    /**
     * 生物质颗粒（万吨/年）
     */
    public BigDecimal biomassPelletYield;
    /**
     * 生物质热量（大卡/吨）
     */
    public BigDecimal biomassHeatValue;
    /**
     * 储量（亿方/万吨）
     */
    public BigDecimal reserves;
    /**
     * 创建者。
     */
    public String createdBy;
    /**
     * 更新者。
     */
    public String updatedBy;
    /**
     * 创建时间。
     */
    public ZonedDateTime createdAt;
    /**
     * 修改时间。
     */
    public ZonedDateTime updatedAt;
    /**
     * 删除时间。
     */
    public ZonedDateTime deletedAt;
    /**
     * 删除人。
     */
    public String deletedBy;
}
