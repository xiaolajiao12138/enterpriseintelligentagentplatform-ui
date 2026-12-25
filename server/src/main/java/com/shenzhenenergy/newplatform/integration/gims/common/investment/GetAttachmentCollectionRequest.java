package com.shenzhenenergy.newplatform.integration.gims.common.investment;

/**
 * 按项目编码查询附件集合的接口入参。
 */
public class GetAttachmentCollectionRequest {

    /**
     * 待查询的单个项目编码，新版接口使用字符串而非列表。
     */
    public String code;

    /**
     * 附件阶段：查全部时显式发送 JSON null，0 项目信息、1 项目立项、2 前期工作、3 投资决策、4 建前准备。
     */
    public Integer type;
}
