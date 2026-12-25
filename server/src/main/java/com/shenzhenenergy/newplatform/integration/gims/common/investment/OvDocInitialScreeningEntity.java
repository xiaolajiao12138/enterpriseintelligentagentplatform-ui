package com.shenzhenenergy.newplatform.integration.gims.common.investment;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.ZonedDateTime;

/**
 * 投资发展平台初期研判总表实体，字段名保持原平台 OvDocInitialScreeningEntity 结构。
 */
public class OvDocInitialScreeningEntity {

    /**
     * 主键。
     */
    public Long id;
    /**
     * 创建时间。
     */
    public ZonedDateTime createdTime;
    /**
     * 更新时间。
     */
    public ZonedDateTime updatedTime;
    /**
     * 创建者。
     */
    public String createdBy;
    /**
     * 更新者。
     */
    public String updatedBy;
    /**
     * 全周期单据主表id。
     */
    public Long docFkId;
    /**
     * 项目编码（按主数据规则生成或引用）
     */
    public String fCode;
    /**
     * 项目名称（中文）
     */
    public String fName;
    /**
     * 项目名称（外文）
     */
    public String fNameEn;
    /**
     * 业务类型。
     */
    public String projectType;
    /**
     * 投资模式。
     */
    public String investmentMode;
    /**
     * 项目国别。
     */
    public String projectCountryCategory;
    /**
     * 项目所在国/区域编码。
     */
    public String projectCountryRegionCode = "国外";
    /**
     * 购电方。
     */
    public String buyerName;
    /**
     * 项目联络人。
     */
    public String projectContact;
    /**
     * 责任单位。
     */
    public String responsibleUnit;
    /**
     * 项目来源/机会介绍。
     */
    public String projectSource;
    /**
     * 项目概况。
     */
    public String projectOverview;
    /**
     * 项目建设内容。
     */
    public String constructionContent;
    /**
     * 项目负责人（投资发展部）
     */
    public String projectLeaderInvestmentDept;
    /**
     * 是否设立前期项目公司/代表处。
     */
    public String needPreCompany;
    /**
     * 必要性说明（需设立时必填）
     */
    public String needPreCompanyReason;
    /**
     * 招标日期（投标类时显示）
     */
    public LocalDate tenderDate;
    /**
     * 截标日期（投标类时显示）
     */
    public LocalDate bidDeadline;
    /**
     * 控股/参股。
     */
    public String controlType;
    /**
     * 控股/参股比例。
     */
    public BigDecimal controlRatio;
    /**
     * 运营期（年）
     */
    public BigDecimal expectedProjectCycleMoon;
    /**
     * 成本回收期（年）
     */
    public BigDecimal costRecoveryPeriodYears;
    /**
     * 电价（人民币）
     */
    public BigDecimal priceRmb;
    /**
     * 电价（美分）
     */
    public BigDecimal priceCent;
    /**
     * 产能名称（发电量、装机量等）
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
     * 占地面积（公顷）
     */
    public BigDecimal landAreaHectare;
    /**
     * 储量（亿方/万吨）
     */
    public BigDecimal reserveVolume;
    /**
     * 垃圾处理量（吨/日）
     */
    public BigDecimal wasteTreatmentTpd;
    /**
     * 垃圾处理费。
     */
    public BigDecimal wasteFee;
    /**
     * 发电小时数。
     */
    public BigDecimal powerHours;
    /**
     * 商密级别。
     */
    public String secrecyLevel;
    /**
     * 项目股东方列表。
     */
    public String shareholdersJson;
    /**
     * 项目合作方列表。
     */
    public String partnersJson;
    /**
     * 国际评级（惠誉）
     */
    public String ratingFitch;
    /**
     * 国际评级（标普）
     */
    public String ratingSp;
    /**
     * 国际评级（穆迪）
     */
    public String ratingMoodys;
    /**
     * 中信保评级（主权风险）
     */
    public String ratingSinosureSov;
    /**
     * 中信保评级（国家风险）
     */
    public String ratingSinosureCountry;
    /**
     * 预估项目总投资额（万元，人民币）
     */
    public BigDecimal totalInvestRmb;
    /**
     * 权益投资（万元，人民币）
     */
    public BigDecimal equityInvestRmb;
    /**
     * 持股比例（%）
     */
    public BigDecimal equityRatio;
    /**
     * 工程总成本（万元，人民币）
     */
    public BigDecimal totalCostRmb;
    /**
     * 项目资本金内部收益率(%)
     */
    public BigDecimal irrEquity;
    /**
     * 项目收益率(%)
     */
    public BigDecimal irrProject;
    /**
     * 债权比例(%)
     */
    public BigDecimal debtRatio;
    /**
     * 贷款资金比例(%)
     */
    public BigDecimal loanRatio;
    /**
     * 自筹资金比例(%)
     */
    public BigDecimal selfRaisedRatio;
    /**
     * 结算货币。
     */
    public String settlementCurrency;
    /**
     * 汇率。
     */
    public BigDecimal exchangeRate;
    /**
     * 融资利率(%)
     */
    public BigDecimal financeRate;
    /**
     * 融资比例(%)
     */
    public BigDecimal financeRatio;
    /**
     * 建设期（年）
     */
    public BigDecimal constructionYears;
    /**
     * 运营期（年) 废弃。
     */
    public BigDecimal operationYears;
    /**
     * 创建时间。
     */
    public ZonedDateTime createdAt;
    /**
     * 修改时间。
     */
    public ZonedDateTime updatedAt;
    /**
     * 是否删除。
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
     * 是否为主业项目。
     */
    public String isMainBusiness;
    /**
     * 主业目录。
     */
    public String mainBusinessCatalog;
    /**
     * 决策类型。
     */
    public String decisionType = "企业自主决策";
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
    public String projectCountryCode;
    /**
     * 项目简称。
     */
    public String fXmjc;
    /**
     * 符合发展战略方向。
     */
    public String isStrategyAligned;
    /**
     * 项目地点。
     */
    public String projectLocation;
    /**
     * 项目期数。
     */
    public String projectPhase;
    /**
     * 项目规模。
     */
    public BigDecimal projectScale;
    /**
     * 生物质颗粒（万吨/年）
     */
    public BigDecimal biomassPellets;
    /**
     * 生物质热量（大卡/吨）
     */
    public BigDecimal biomassPelletHeat;
    /**
     * 是否控股。
     */
    public String controlling;
    /**
     * 发电量（度）
     */
    public BigDecimal powerGeneration;
    /**
     * 折算后总投资。
     */
    public BigDecimal totalConvertedInvestment;
    /**
     * 我方总投资（万元）
     */
    public BigDecimal totalInvestmentOwnside;
    /**
     * 投资收益。
     */
    public BigDecimal investmentReturn;
    /**
     * 投资回收期。
     */
    public BigDecimal investmentPaybackPeriod;
    /**
     * 资金来源，多选。
     */
    public String fundSource;
    /**
     * 企业自有资金（万元）
     */
    public BigDecimal enterpriseOwnFunds;
    /**
     * 政府投资资金（万元）
     */
    public BigDecimal governmentInvestmentFunds;
    /**
     * 其他资金（万元）
     */
    public BigDecimal otherFunds;
    /**
     * 合作银行。
     */
    public String partnerBank;
    /**
     * 融资成本(万元)
     */
    public BigDecimal financingCost;
    /**
     * 净资产收益率(%)
     */
    public BigDecimal returnOnEquity;
    /**
     * 地域分布。
     */
    public String geographicalDistribution;
    /**
     * 投资类型id。
     */
    public Long statusId;
    /**
     * 项目负责人名称。
     */
    public String projectLeaderInvestmentDeptName;
    /**
     * 责任单位名称。
     */
    public String responsibleUnitName;
    /**
     * 联络人名称。
     */
    public String projectContactName;
    /**
     * 工程费投资。
     */
    public BigDecimal engineeringCostInvestment;
    /**
     * 单位工程费投资。
     */
    public BigDecimal unitEngineeringCostInvestment;
    /**
     * 计价货币。
     */
    public String pricingCurrency;
    /**
     * 创建人名称。
     */
    public String cratedByName;
    /**
     * 投产日期。
     */
    public LocalDate productionDate;
    /**
     * 股权交割日期。
     */
    public LocalDate equityDeliveryDate;
}
