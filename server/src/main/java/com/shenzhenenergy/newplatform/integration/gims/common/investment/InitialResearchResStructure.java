package com.shenzhenenergy.newplatform.integration.gims.common.investment;

import java.util.ArrayList;
import java.util.List;

/**
 * 查询项目详细信息接口返参，对应投资发展平台 InitialResearchResStructure。
 */
public class InitialResearchResStructure {

    /**
     * 初期研判总表。
     */
    public OvDocInitialScreeningEntity ovDocInitialScreening;

    /**
     * 海外股东信息。
     */
    public List<OvProjectInfoShareholdersEntity> ovProjectInfoShareholders = new ArrayList<>();

    /**
     * 投资信息。
     */
    public OvProjectInfoInvestEntity ovProjectInfoInvest;

    /**
     * 海外支付列表。
     */
    public List<OvCurrencySettlementEntity> ovCurrencySettlement = new ArrayList<>();

    /**
     * 项目基本信息，包含保存或更新所需的实体主键。
     */
    public ProjectInfoEntity projectInfo;

    /**
     * 海外项目基本信息，包含保存或更新所需的实体主键。
     */
    public OvProjectInfoEntity ovProjectInfo;
}
