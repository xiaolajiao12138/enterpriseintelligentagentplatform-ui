package com.shenzhenenergy.newplatform.integration.gims.common.investment;

/**
 * 项目信息创建或修改接口处理后的 result 结构。
 */
public class CreateAndPutProjectInformationResult {

    /**
     * 项目基本信息。
     */
    public ProjectInfoEntity projectInfo;

    /**
     * 海外项目基本信息。
     */
    public OvProjectInfoEntity ovProjectInfo;

    /**
     * 初期研判总表。
     */
    public OvDocInitialScreeningEntity ovDocInitialScreening;

    /**
     * 资产信息表。
     */
    public OvProjectInfoInvestEntity ovProjectInfoInvest;
}
