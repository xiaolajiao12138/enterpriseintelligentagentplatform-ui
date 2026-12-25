package com.shenzhenenergy.newplatform.persistence.identity;

import java.util.List;

/**
 * 组织目录筛选；scopeRoots为null时不限制，空列表无可选组织。
 */
public record OrganizationListFilter(String q, String parentId, List<String> scopeRoots) {
    /**
     * 内部全目录调用保留既有签名，HTTP入口必须显式传服务端范围。
     */
    public OrganizationListFilter(String q, String parentId) {
        this(q, parentId, null);
    }

    public OrganizationListFilter {
        if (scopeRoots != null) scopeRoots = List.copyOf(scopeRoots);
    }
}
