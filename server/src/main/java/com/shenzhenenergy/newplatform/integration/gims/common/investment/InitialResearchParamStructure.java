package com.shenzhenenergy.newplatform.integration.gims.common.investment;

import java.util.ArrayList;
import java.util.List;

/**
 * 项目信息创建或修改接口入参，对应投资发展平台 InitialResearchParamStructure。
 */
public class InitialResearchParamStructure {

    /**
     * 项目基本信息。
     */
    public ProjectInfoEntity projectInfo;

    /**
     * 海外项目基本信息。
     */
    public OvProjectInfoEntity ovProjectInfo;

    /**
     * 股东方列表数据。
     */
    public List<OvProjectInfoShareholdersEntity> ovProjectInfoShareholders = new ArrayList<>();

    /**
     * 合作方列表，新建项目默认发送空集合。
     */
    public List<OvProjectInfoPartnersEntity> OvProjectInfoPartners = new ArrayList<>();

    /**
     * 初期研判总表。
     */
    public OvDocInitialScreeningEntity ovDocInitialScreening;

    /**
     * 需要删除的股东方数据。
     */
    public List<OvProjectInfoShareholdersEntity> delectProjectInfoShareholders = new ArrayList<>();

    /**
     * 需要删除的合作方数据，新建项目按外部契约发送 null。
     */
    public List<OvProjectInfoPartnersEntity> deleteOvProjectInfoPartners;

    /**
     * 项目编码。
     */
    public String code;

    /**
     * 临时新增或更新标识，1 表示新增，0 表示更新。
     */
    public String isId;

    /**
     * 资产信息表。
     */
    public OvProjectInfoInvestEntity ovProjectInfoInvest;

    /**
     * 新建项目固定阶段列表。
     */
    public List<OvProjectProgressEntity> ovProjectProgressList = new ArrayList<>();

    /**
     * 判断附件是否需要重新创建并物理删除原数据，false 表示不删除。
     */
    public Boolean judgingAttachments = false;

    /**
     * 货币结算列表。
     */
    public List<OvCurrencySettlementEntity> settlementList = new ArrayList<>();

    /**
     * 被删除的文件集合。
     */
    public List<String> deletedFileList = new ArrayList<>();

    /**
     * 被删除的货币结算列表。
     */
    public List<OvCurrencySettlementEntity> deletedSettlementList = new ArrayList<>();

    /**
     * 附件是否发生修改。
     */
    public Boolean attachmentModification = false;

    /**
     * 要更新的附件列表。
     */
    public List<PubSysAttachmentEntity> pubSysAttachment = new ArrayList<>();
}
