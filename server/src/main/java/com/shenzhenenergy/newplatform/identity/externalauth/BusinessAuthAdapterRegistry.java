package com.shenzhenenergy.newplatform.identity.externalauth;

import com.shenzhenenergy.newplatform.core.ApiException;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 按业务标识注册代码实现；不提供通用配置或其他业务的回退。
 */
@Component
public class BusinessAuthAdapterRegistry {
    private final Map<String, BusinessAuthAdapter> adapters;

    public BusinessAuthAdapterRegistry(List<BusinessAuthAdapter> implementations) {
        Map<String, BusinessAuthAdapter> registered = new LinkedHashMap<>();
        for (var adapter : implementations) {
            String code = adapter.businessCode();
            if (!code.matches("[a-z][a-z0-9-]{0,79}") || registered.putIfAbsent(code, adapter) != null)
                throw new IllegalStateException("业务认证标识无效或重复");
        }
        this.adapters = Map.copyOf(registered);
    }

    public BusinessAuthAdapter require(String code) {
        BusinessAuthAdapter adapter = adapters.get(code);
        if (adapter == null)
            throw new ApiException(503, "AUTH_ADAPTER_UNAVAILABLE", "该业务系统尚未完成认证接入，暂不能启用或登录");
        return adapter;
    }
}
