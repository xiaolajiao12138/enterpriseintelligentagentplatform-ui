package com.shenzhenenergy.newplatform.integration.gims.common.capitalreport;

import java.util.List;

/**
 * 项目科目明细接口 `/rest/getProjectDetailsTable` 的结构化响应。
 */
public record ProjectDetailsTableResponse(Long code, String msg, List<ProjectDetailsTableEntry> list) {
}
