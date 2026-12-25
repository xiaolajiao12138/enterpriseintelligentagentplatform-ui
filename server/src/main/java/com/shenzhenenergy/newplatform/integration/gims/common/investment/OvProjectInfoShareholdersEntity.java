package com.shenzhenenergy.newplatform.integration.gims.common.investment;

import java.math.BigDecimal;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.List;

/**
 * 投资发展平台股东方实体，字段名保持原平台 OvProjectInfoShareholdersEntity 结构。
 */
public class OvProjectInfoShareholdersEntity {

    /**
     * id。
     */
    public Long id;
    /**
     * code。
     */
    public String code;
    /**
     * 股东名称。
     */
    public String shareholderName;
    /**
     * businessLicenseNumber。
     */
    public String businessLicenseNumber;
    /**
     * shareholdingRatio。
     */
    public BigDecimal shareholdingRatio;
    /**
     * estimatedInvestmentAmount。
     */
    public BigDecimal estimatedInvestmentAmount;
    /**
     * summary。
     */
    public String summary;
    /**
     * responsibility。
     */
    public String responsibility;
    /**
     * shdParentId。
     */
    public String shdParentId;
    /**
     * deleted。
     */
    public Long deleted = 0L;
    /**
     * deletedAt。
     */
    public ZonedDateTime deletedAt;
    /**
     * deletedBy。
     */
    public String deletedBy;
    /**
     * createdTime。
     */
    public ZonedDateTime createdTime;
    /**
     * createdBy。
     */
    public String createdBy;
    /**
     * updatedTime。
     */
    public ZonedDateTime updatedTime;
    /**
     * updatedBy。
     */
    public String updatedBy;
    /**
     * createAt。
     */
    public ZonedDateTime createAt;
    /**
     * updateAt。
     */
    public ZonedDateTime updateAt;
    /**
     * type。
     */
    public String type;
    /**
     * shdParentIds。
     */
    public List<String> shdParentIds = new ArrayList<>();
    /**
     * 股东方作用。
     */
    public String shareholderEffect;
    /**
     * 币种。
     */
    public String currency = "CNY";
    /**
     * 排序。
     */
    public Long sort;
    /**
     * 父股东主键层级。
     */
    public List<Long> shdParentIdList = new ArrayList<>();
    /**
     * 股东架构排序。
     */
    public Long shareholderSort;
    /**
     * 股东架构层级排序。
     */
    public Long shareholderLevel;
    /**
     * 股东架构连接和子节点集合。
     */
    public String shareholderLevelExtraEdges;
    /**
     * 股东架构背景颜色。
     */
    public String shareholderBgColor;
    /**
     * 股东架构文字颜色。
     */
    public String shareholderTextColor;
}
