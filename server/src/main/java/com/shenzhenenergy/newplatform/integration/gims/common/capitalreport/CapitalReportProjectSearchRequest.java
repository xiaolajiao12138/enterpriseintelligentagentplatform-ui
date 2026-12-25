package com.shenzhenenergy.newplatform.integration.gims.common.capitalreport;

/**
 * 资金报表项目名称查询的受限输入；真实项目编码由服务端授权结果注入。
 *
 * @param projectName 用户输入的项目名称或关键字。
 */
public record CapitalReportProjectSearchRequest(String projectName) {
}
