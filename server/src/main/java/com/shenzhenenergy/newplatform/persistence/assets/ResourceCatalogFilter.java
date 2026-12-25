package com.shenzhenenergy.newplatform.persistence.assets;

import java.util.List;

/** 资源目录的筛选字段；权限ID由服务端计算，不能由HTTP参数直接赋值。 */
public record ResourceCatalogFilter(String type, String q, String status, String category, String tag,
        String provider, String protocol, String capability, String agentRole, String retrievalMode, boolean onlyMine,
        boolean onlyFavorites, String userId, List<String> visibleIds, List<String> configurationIds,
                                    List<String> selectedIds, List<String> excludedIds, String toolKind,
                                    List<String> allowedTypes, String excludedToolKind, String excludedPolicyType) {
    public ResourceCatalogFilter(String type, String q, String status, String category, String tag,
                                 String provider, String protocol, String capability, String agentRole, String retrievalMode, boolean onlyMine,
                                 boolean onlyFavorites, String userId, List<String> visibleIds, List<String> configurationIds,
                                 List<String> selectedIds, List<String> excludedIds, String toolKind,
                                 List<String> allowedTypes, String excludedToolKind) {
        this(type, q, status, category, tag, provider, protocol, capability, agentRole, retrievalMode, onlyMine,
                onlyFavorites, userId, visibleIds, configurationIds, selectedIds, excludedIds, toolKind, allowedTypes, excludedToolKind, null);
    }

    public ResourceCatalogFilter(String type, String q, String status, String category, String tag,
                                 String provider, String protocol, String capability, String agentRole, String retrievalMode, boolean onlyMine,
                                 boolean onlyFavorites, String userId, List<String> visibleIds, List<String> configurationIds,
                                 List<String> selectedIds, List<String> excludedIds, String toolKind) {
        this(type, q, status, category, tag, provider, protocol, capability, agentRole, retrievalMode, onlyMine,
                onlyFavorites, userId, visibleIds, configurationIds, selectedIds, excludedIds, toolKind, List.of(), null);
    }
    /** 旧目录与验证探针省略子类型时继续使用完整工具目录。 */
    public ResourceCatalogFilter(String type,String q,String status,String category,String tag,String provider,String protocol,
            String capability,String agentRole,String retrievalMode,boolean onlyMine,boolean onlyFavorites,String userId,
            List<String> visibleIds,List<String> configurationIds,List<String> selectedIds,List<String> excludedIds){
        this(type,q,status,category,tag,provider,protocol,capability,agentRole,retrievalMode,onlyMine,onlyFavorites,userId,visibleIds,configurationIds,selectedIds,excludedIds,null);
    }
    /** 单值保持兼容；对话模型按 CHAT、VISION 并集分页，避免浏览器合并两页导致总数失真。 */
    public List<String> getCapabilities() {
        return capability == null ? List.of() : java.util.Arrays.stream(capability.split(","))
                .map(String::trim).filter(value -> !value.isEmpty()).distinct().toList();
    }
}
