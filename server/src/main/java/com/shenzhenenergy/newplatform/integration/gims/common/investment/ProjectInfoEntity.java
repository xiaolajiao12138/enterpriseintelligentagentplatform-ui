package com.shenzhenenergy.newplatform.integration.gims.common.investment;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.ZonedDateTime;

/**
 * 投资发展平台项目基本信息实体，字段名保持原平台 ProjectInfoEntity 结构。
 */
public class ProjectInfoEntity {

    /**
     * id。
     */
    public Long id;
    /**
     * 项目编号。
     */
    public String fCode;
    /**
     * 项目名称。
     */
    public String fName;
    /**
     * 项目名称（外文）
     */
    public String foreigLanguage;
    /**
     * 业务板块。
     */
    public String businessSegment;
    /**
     * 投资类型。
     */
    public String fTzxmlx;
    /**
     * 项目国别。
     */
    public String fXmgb = "国外";
    /**
     * 是否符合战略方向。
     */
    public String strategicDirection;
    /**
     * 投资项目所在国家。
     */
    public String fXmszgj;
    /**
     * 项目负责人。
     */
    public String projectLeader;
    /**
     * 项目开发单位。
     */
    public String developmentUnit;
    /**
     * 项目联络人。
     */
    public String fXmllr;
    /**
     * 项目概况。
     */
    public String fXmgy;
    /**
     * 项目预计周期（月）
     */
    public BigDecimal expectedProjectCycleMonths;
    /**
     * 项目阶段。
     */
    public String fXmjd;
    /**
     * 是否删除。
     */
    public Long isDeleted = 0L;
    /**
     * 投资项目所在国家编码。
     */
    public String fXmszgjbm;
    /**
     * 投资项目所在省份。
     */
    public String fXmszsf;
    /**
     * 投资项目所在省份编码。
     */
    public String fXmszsfbm;
    /**
     * 投资项目所在城市。
     */
    public String fXmszcs;
    /**
     * 投资项目所在城市编码。
     */
    public String fXmszcsbm;
    /**
     * 投资项目所在区县。
     */
    public String fXmszqx;
    /**
     * 投资项目所在区县编码。
     */
    public String fXmszqxbm;
    /**
     * 项目所在详细地址。
     */
    public String fXmszxxdz;
    /**
     * 项目总投资。
     */
    public BigDecimal fXmztz;
    /**
     * 是否为非主业项目。
     */
    public String isNonMainBusiness;
    /**
     * 项目计划开工时间。
     */
    public LocalDate fXmjhkgsj;
    /**
     * 项目计划完工时间。
     */
    public LocalDate fXmjhwgsj;
    /**
     * 项目入库时间。
     */
    public LocalDate warehouseTime;
    /**
     * 立项批复时间。
     */
    public LocalDate initiationApprovalTime;
    /**
     * 控股/参股。
     */
    public String controlType;
    /**
     * 控股/参股比例。
     */
    public BigDecimal controlRatio;
    /**
     * 产能名称。
     */
    public String fCnmc;
    /**
     * 产能单位。
     */
    public String fCndw;
    /**
     * 产能单位编码。
     */
    public String fCndwbm;
    /**
     * 产能数量（接口字符型）
     */
    public String fCnsl;
    /**
     * 单位产能（接口字符型）
     */
    public String fDwcn;
    /**
     * 合计产能（接口字符型）
     */
    public String fHjcn;
    /**
     * 创建者。
     */
    public String createdBy;
    /**
     * 更新时间。
     */
    public ZonedDateTime updatedAt;
    /**
     * 更新者。
     */
    public String updatedBy;
    /**
     * 删除时间。
     */
    public ZonedDateTime deletedAt;
    /**
     * 删除者。
     */
    public String deletedBy;
    /**
     * 项目期数。
     */
    public String projectPeriodNum;
    /**
     * 主业目录。
     */
    public String mainBusinessCatalog;
    /**
     * 决策类型。
     */
    public String decisionType;
    /**
     * 决策层级。
     */
    public String decisionLevel;
    /**
     * 投资形式。
     */
    public String investmentForm;
    /**
     * （国资委）所属板块。
     */
    public String sasacSubSector;
    /**
     * 项目获取渠道。
     */
    public String projAcqChannel;
    /**
     * 是否需报市国资委立项决策。
     */
    public Boolean needRptMunSasac;
    /**
     * 所属行业。
     */
    public String industryBelonging;
    /**
     * 是否工业投资。
     */
    public Boolean isIndustrialInv;
    /**
     * 是否工业技改投资。
     */
    public Boolean isTechUpgradeInv;
    /**
     * 行业分类。
     */
    public String industryClassification;
    /**
     * 控股方。
     */
    public String controllingShareholder;
    /**
     * 标的公司名称。
     */
    public String targetCompanyName;
    /**
     * 标的公司所属行业。
     */
    public String targetCompanyIndustry;
    /**
     * 主要资产和经营行为均在境外。
     */
    public Boolean majorAssetsOpsOverseas;
    /**
     * 项目国家编码。
     */
    public String projecrCountryCode;
    /**
     * 创建时间。
     */
    public ZonedDateTime createdTime;
    /**
     * 投资类型id。
     */
    public Long statusId;
    /**
     * 项目负责人名称。
     */
    public String projectLeaderName;
    /**
     * 项目终止。
     */
    public Long projectSuspensionState;
    /**
     * 终止内容。
     */
    public String projectSuspensionContent;
    /**
     * 创建时间。
     */
    public ZonedDateTime createAt;
    /**
     * 排序权重。
     */
    public Long sortWeight;
    /**
     * 项目联络人名称。
     */
    public String fXmllrName;
    /**
     * 组织编码。
     */
    public String organizationCode;
    /**
     * 地域分布。
     */
    public String geographicalDistribution;
}
