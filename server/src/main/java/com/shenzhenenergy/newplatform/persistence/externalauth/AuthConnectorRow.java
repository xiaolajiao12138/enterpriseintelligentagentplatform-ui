package com.shenzhenenergy.newplatform.persistence.externalauth;

import com.shenzhenenergy.newplatform.persistence.shared.DomainRow;

/**
 * 业务连接配置；鉴权、请求和转换规则由代码维护。
 */
public final class AuthConnectorRow extends DomainRow {
    public String code;
    public String name;
    public boolean enabled;
    public String verifyUrl;
    public int timeoutSeconds;
    public String organizationBindingMode;
    public String rootOrgId;
    /**
     * 仅查询投影，用于已绑定顶级组织的名称回显。
     */
    public String rootOrgName;
}
