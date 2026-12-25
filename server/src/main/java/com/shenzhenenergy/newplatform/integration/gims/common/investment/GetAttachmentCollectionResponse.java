package com.shenzhenenergy.newplatform.integration.gims.common.investment;

import java.util.List;

/**
 * 按项目编码查询附件集合的接口响应。
 */
public class GetAttachmentCollectionResponse {

    /**
     * 外部业务响应码。
     */
    public Long code;

    /**
     * 外部业务响应消息。
     */
    public String msg;

    /**
     * 各业务节点下的附件路径集合。
     */
    public List<AttachmentCollectionItem> list;
}
