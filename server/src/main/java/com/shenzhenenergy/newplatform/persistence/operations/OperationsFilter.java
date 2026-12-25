package com.shenzhenenergy.newplatform.persistence.operations;

import java.sql.Timestamp;

/** 固定治理查询条件；身份上界与业务筛选分别绑定，不接受动态表名或SQL片段。 */
public final class OperationsFilter {
    public String principalId, userId, orgId, resourceId, status, action, module;
    /**
     * 详情入口同样先应用主体范围，再按唯一审计ID读取。
     */
    public String auditId;
    /** 通用文本仅匹配诊断元数据，不检索消息、提示或审计原始证据。 */
    public String q;
    public Timestamp from, to;
    public Timestamp beforeAt;
    public String beforeId;
    public boolean mcpOnly;
    /** 页面使用LIMIT/OFFSET，旧全量导出仍以beforeAt/beforeId分批读取。 */
    public Integer limit = 200;
    public int offset;
}
