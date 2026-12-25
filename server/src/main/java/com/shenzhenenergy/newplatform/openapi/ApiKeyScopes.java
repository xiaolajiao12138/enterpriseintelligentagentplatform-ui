package com.shenzhenenergy.newplatform.openapi;

import java.util.List;

/**
 * API Key接口范围的兼容壳。
 * 当前Key默认开放全部HTTP接口，真正的资源准入由各领域服务按资源实时校验；
 * 目录和数据库字段仅保留给旧客户端及历史数据迁移，不参与运行时授权。
 */
public final class ApiKeyScopes {
    private ApiKeyScopes(){}

    public static List<Scope> catalog() {
        return List.of();
    }

    /**
     * 旧管理请求的兼容入口：不再校验或拒绝任何范围值。
     */
    public static void validate(List<String> scopes) {
    }

    /**
     * 旧运行调用的兼容入口：接口范围不再作为Key的准入条件。
     */
    public static void require(List<String> scopes, String method, String path) {
    }

    /**
     * 旧范围接口仍保留路径，但不再向新客户端提供可选择的范围。
     */
    public record Endpoint(String method, String path) {
    }

    public record Scope(String id, String label, List<Endpoint> endpoints) {
    }
}
