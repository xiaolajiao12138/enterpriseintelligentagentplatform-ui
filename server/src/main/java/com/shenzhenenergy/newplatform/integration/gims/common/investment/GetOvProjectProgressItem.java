package com.shenzhenenergy.newplatform.integration.gims.common.investment;

import java.util.List;

/**
 * 单个项目的各阶段进展查询结果。
 */
public class GetOvProjectProgressItem {

    /**
     * 项目编码。
     */
    public String code;

    /**
     * 项目各阶段进展。
     */
    public List<GetOvProjectProgressPhaseItem> list;
}
