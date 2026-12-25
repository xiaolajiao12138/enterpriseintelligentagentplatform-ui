package com.shenzhenenergy.newplatform.integration.gims.common.investment;

import java.util.ArrayList;
import java.util.List;

/**
 * 查询海外项目股东信息的列表项，对应原平台 AnonymousStructure50cececb。
 */
public class OvProjectInfoShareholdersResultItem {

    /**
     * 当前股东从根节点到父节点的股东名称链路。
     */
    public List<String> equityStructure = new ArrayList<>();

    /**
     * 当前股东的完整业务信息。
     */
    public OvProjectInfoShareholdersEntity ovProjectInfoShareholders;
}
