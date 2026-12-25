package com.shenzhenenergy.newplatform.integration.gims.common.investment;

import java.time.Instant;
import java.util.List;

/**
 * 投资发展平台附件集合明细。
 */
public class AttachmentCollectionItem {

    /**
     * 项目编码。
     */
    public String code;

    /**
     * 附件所属业务节点名称。
     */
    public String name;

    /**
     * 可用于下载附件的相对请求路径列表。
     */
    public List<String> file;

    /**
     * 附件集合最后更新时间。
     */
    public Instant updateAt;
}
