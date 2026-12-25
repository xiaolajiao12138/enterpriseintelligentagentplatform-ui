package com.shenzhenenergy.newplatform.persistence.identity;

import java.util.List;

/**
 * 人员列表查询条件；scopeRoots为服务端许可根，null不限制、空列表无范围。
 * 组织筛选包含有效本级与全部有效下级，不改变授权SELF/SUBTREE语义。
 */
public record IdentityListFilter(String q, String orgId, String role, Boolean enabled, List<String> scopeRoots) {
    /**
     * 内部既有调用保持原签名；HTTP入口必须显式传服务端范围。
     */
    public IdentityListFilter(String q, String orgId, String role, Boolean enabled) {
        this(q, orgId, role, enabled, null);
    }

    public IdentityListFilter {
        if (scopeRoots != null) scopeRoots = List.copyOf(scopeRoots);
    }
}
