package com.shenzhenenergy.newplatform.knowledge;

import com.shenzhenenergy.newplatform.core.ApiException;
import com.shenzhenenergy.newplatform.core.Values;

import java.util.Map;

/**
 * 知识库可用的固定策略；策略协议由平台代码维护，不接受用户自定义脚本或地址。
 */
public enum KnowledgePolicy {
    PLATFORM_ONLY,
    INVESTMENT_PROJECT_V1;

    /**
     * 策略资源沿用封闭资源模型中的只读工具子类型。
     */
    public static final String RESOURCE_KIND = "KNOWLEDGE_POLICY";

    /**
     * 只有显式配置策略字段时才启用策略；历史知识库保持平台原有权限行为。
     */
    public static boolean configured(Map<String, ?> config) {
        return config.containsKey("policyType") || config.containsKey("policyResourceId") || config.containsKey("projectId");
    }

    /**
     * 缺少策略字段的历史知识库按平台权限兼容解释。
     */
    public static KnowledgePolicy resolve(Map<String, ?> config) {
        String value = Values.text(config, "policyType").trim();
        if (value.isEmpty()) return PLATFORM_ONLY;
        try {
            return valueOf(value);
        } catch (IllegalArgumentException error) {
            throw new ApiException(400, "VALIDATION_FAILED", "知识库策略无效");
        }
    }

    /**
     * 只允许项目策略携带项目编号，普通策略不保留项目范围。
     */
    public static void validate(Map<String, Object> config, boolean creating) {
        if (!configured(config)) return;
        if (Values.text(config, "policyType").trim().isEmpty())
            throw new ApiException(400, "VALIDATION_FAILED", "选择策略后必须填写策略类型");
        KnowledgePolicy policy = resolve(config);
        String policyResourceId = Values.text(config, "policyResourceId").trim();
        if (policyResourceId.isEmpty())
            throw new ApiException(400, "VALIDATION_FAILED", "选择策略后必须绑定策略资源");
        String projectId = Values.text(config, "projectId").trim();
        if (policy == INVESTMENT_PROJECT_V1 && projectId.isEmpty())
            throw new ApiException(400, "VALIDATION_FAILED", "项目策略知识库必须绑定一个项目");
        if (policy == PLATFORM_ONLY && !projectId.isEmpty())
            throw new ApiException(400, "VALIDATION_FAILED", "普通知识库不能绑定投资项目");
        config.put("policyResourceId", policyResourceId);
        config.put("policyType", policy.name());
        if (policy == PLATFORM_ONLY) config.remove("projectId");
        else config.put("projectId", projectId);
        if (!creating && policy == INVESTMENT_PROJECT_V1 && projectId.isEmpty())
            throw new ApiException(400, "VALIDATION_FAILED", "项目策略知识库缺少绑定项目");
    }

    /**
     * 校验策略资源自身，只接受平台已实现的固定策略代码。
     */
    public static KnowledgePolicy validateResource(Map<String, Object> config) {
        if (!RESOURCE_KIND.equals(Values.text(config, "kind")))
            throw new ApiException(400, "VALIDATION_FAILED", "不是知识策略资源");
        if (!Values.bool(config, "readOnly", false))
            throw new ApiException(400, "VALIDATION_FAILED", "知识策略资源必须是只读资源");
        String value = Values.text(config, "policyType").trim();
        if (value.isEmpty()) throw new ApiException(400, "VALIDATION_FAILED", "策略资源缺少固定策略代码");
        KnowledgePolicy policy;
        try {
            policy = valueOf(value);
        } catch (IllegalArgumentException error) {
            throw new ApiException(400, "VALIDATION_FAILED", "策略资源代码未被平台开放");
        }
        config.put("policyType", policy.name());
        return policy;
    }

    public boolean investmentProject() {
        return this == INVESTMENT_PROJECT_V1;
    }
}
