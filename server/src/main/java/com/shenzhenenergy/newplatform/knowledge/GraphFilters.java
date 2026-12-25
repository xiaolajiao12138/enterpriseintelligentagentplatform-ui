package com.shenzhenenergy.newplatform.knowledge;

import com.shenzhenenergy.newplatform.core.Values;
import java.util.*;

/** 对完成来源授权后的图数据执行名称和类型筛选，避免产生悬空关系。 */
public final class GraphFilters {
    private GraphFilters() { }
    /** 名称使用忽略大小写的包含匹配，类型使用精确匹配；未提供条件时保留完整授权图。 */
    @SuppressWarnings("unchecked")
    public static Map<String, Object> apply(Map<String, Object> graph, Map<String, Object> filters) {
        List<Map<String, Object>> entities = ((List<Map<String, Object>>) graph.get("entities")).stream()
                .filter(e -> matches(e, filters, "entityName", "name", true) && matches(e, filters, "entityType", "type", false)).toList();
        Set<String> ids = new HashSet<>(); entities.forEach(e -> ids.add(Values.text(e, "id")));
        List<Map<String, Object>> relations = ((List<Map<String, Object>>) graph.get("relations")).stream()
                .filter(r -> ids.contains(Values.text(r, "fromId")) && ids.contains(Values.text(r, "toId")))
                .filter(r -> matches(r, filters, "relationName", "name", true) && matches(r, filters, "relationType", "type", false)).toList();
        return Map.of("entities", entities, "relations", relations);
    }
    private static boolean matches(Map<String, Object> item, Map<String, Object> filters, String key, String field, boolean contains) {
        String expected = Values.text(filters, key).strip();
        String value = Values.text(item, field, Values.text(item, "type"));
        return expected.isEmpty() || (contains ? value.toLowerCase(Locale.ROOT).contains(expected.toLowerCase(Locale.ROOT)) : value.equals(expected));
    }
}
