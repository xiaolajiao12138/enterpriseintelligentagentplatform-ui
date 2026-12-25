package com.shenzhenenergy.newplatform.knowledge;

import java.time.Instant;
import java.util.Set;

/**
 * 投资平台返回的已解析项目授权；外部字符串响应不得继续向领域层传播。
 */
public record ProjectAuthorization(Set<String> allowedProjectIds, Instant evaluatedAt) {
    public ProjectAuthorization {
        allowedProjectIds = Set.copyOf(allowedProjectIds);
        if (evaluatedAt == null) throw new IllegalArgumentException("evaluatedAt不能为空");
    }

    public boolean allows(String projectId) {
        return projectId != null && allowedProjectIds.contains(projectId);
    }
}
