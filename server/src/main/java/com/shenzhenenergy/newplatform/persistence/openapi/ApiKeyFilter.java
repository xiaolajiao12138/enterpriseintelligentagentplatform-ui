package com.shenzhenenergy.newplatform.persistence.openapi;

import java.sql.Timestamp;

/** Key列表筛选与状态计算时点；不参与Key认证、范围判断或凭证维护。 */
public record ApiKeyFilter(String q, String name, String status, Timestamp at) {}
