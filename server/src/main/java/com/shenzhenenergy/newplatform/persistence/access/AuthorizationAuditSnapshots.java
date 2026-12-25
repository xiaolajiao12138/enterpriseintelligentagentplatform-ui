package com.shenzhenenergy.newplatform.persistence.access;

import com.shenzhenenergy.newplatform.core.ApiException;
import com.shenzhenenergy.newplatform.core.RecordDocument;
import com.shenzhenenergy.newplatform.core.Values;
import com.shenzhenenergy.newplatform.identity.NavigationService;
import com.shenzhenenergy.newplatform.operations.OperationAudit.Audience;
import com.shenzhenenergy.newplatform.operations.OperationAudit.Bundle;
import com.shenzhenenergy.newplatform.operations.OperationAudit.BundleChange;
import com.shenzhenenergy.newplatform.operations.OperationAudit.Menu;
import com.shenzhenenergy.newplatform.operations.OperationAudit.Resource;
import com.shenzhenenergy.newplatform.operations.OperationAudit.Subject;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

/**
 * 仅装配本次事务内读取的授权配置，不保存配置正文或计算未来有效权限。
 */
@Component
public final class AuthorizationAuditSnapshots {
    private final AccessData access;

    public AuthorizationAuditSnapshots(AccessData access) {
        this.access = access;
    }

    public static BundleChange change(List<Bundle> before, List<Bundle> after) {
        Map<String, Resource> oldResources = new LinkedHashMap<>(), newResources = new LinkedHashMap<>();
        Map<String, Menu> oldMenus = new LinkedHashMap<>(), newMenus = new LinkedHashMap<>();
        before.forEach(bundle -> {
            bundle.resources().forEach(resource -> oldResources.putIfAbsent(resource.id(), resource));
            bundle.menus().forEach(menu -> oldMenus.putIfAbsent(menu.id(), menu));
        });
        after.forEach(bundle -> {
            bundle.resources().forEach(resource -> newResources.putIfAbsent(resource.id(), resource));
            bundle.menus().forEach(menu -> newMenus.putIfAbsent(menu.id(), menu));
        });
        return new BundleChange(before, after,
                newResources.values().stream().filter(resource -> !oldResources.containsKey(resource.id())).toList(),
                oldResources.values().stream().filter(resource -> !newResources.containsKey(resource.id())).toList(),
                newMenus.values().stream().filter(menu -> !oldMenus.containsKey(menu.id())).toList(),
                oldMenus.values().stream().filter(menu -> !newMenus.containsKey(menu.id())).toList());
    }

    /**
     * 配置维护保留已清理成员；新授予仅快照当前有效直接成员。
     */
    public Bundle bundle(RecordDocument record, List<String> actions, boolean includeCleaned) {
        return withActions(readBundles(List.of(record.id()), includeCleaned).get(record.id()), actions);
    }

    /**
     * 同一批授权共用逐包资源、菜单和名称，避免按受众重复查询。
     */
    private Map<String, Bundle> readBundles(List<String> ids, boolean includeCleaned) {
        if (ids.isEmpty()) return Map.of();
        Map<String, BundleAuditResourceRow> metadata = new LinkedHashMap<>();
        Map<String, List<Resource>> resources = new LinkedHashMap<>();
        Map<String, List<Menu>> selectedMenus = new LinkedHashMap<>();
        Map<String, String> names = new LinkedHashMap<>();
        for (var menu : NavigationService.menuCatalog()) names.put(menu.id(), menu.label());
        for (BundleAuditResourceRow row : access.auditBundleResources(ids)) {
            metadata.putIfAbsent(row.bundleId, row);
            if ("RESOURCE".equals(row.memberKind) && (includeCleaned || row.active))
                resources.computeIfAbsent(row.bundleId, key -> new ArrayList<>()).add(new Resource(row.id, row.type, row.name));
            if ("MENU".equals(row.memberKind))
                selectedMenus.computeIfAbsent(row.bundleId, key -> new ArrayList<>()).add(new Menu(row.id, names.getOrDefault(row.id, "")));
        }
        Map<String, Bundle> result = new LinkedHashMap<>();
        for (String id : ids) {
            BundleAuditResourceRow row = metadata.get(id);
            if (row == null) throw new ApiException(404, "NOT_FOUND", "记录不存在或已删除");
            result.put(id, new Bundle(id, row.bundleName, row.bundleVersion, List.of(),
                    List.copyOf(resources.getOrDefault(id, List.of())), List.copyOf(selectedMenus.getOrDefault(id, List.of()))));
        }
        return result;
    }

    public List<Bundle> roleBundles(Map<String, Object> definition) {
        return roleBundles(definition, roleBundleStates(List.of(definition)));
    }

    /**
     * 角色配置前后共享同次包快照，单纯改名不会归因并发包成员变化。
     */
    public Map<String, Bundle> roleBundleStates(List<Map<String, Object>> definitions) {
        var ids = new LinkedHashSet<String>();
        for (var definition : definitions)
            for (Object value : (List<?>) definition.get("bundles"))
                ids.add(Values.text(access.map(value), "bundleId"));
        return readBundles(List.copyOf(ids), false);
    }

    public List<Bundle> roleBundles(Map<String, Object> definition, Map<String, Bundle> states) {
        List<Bundle> result = new ArrayList<>();
        for (Object value : (List<?>) definition.get("bundles")) {
            Map<String, Object> binding = access.map(value);
            String id = Values.text(binding, "bundleId");
            result.add(withActions(states.get(id), Values.strings(binding, "actions")));
        }
        return List.copyOf(result);
    }

    private Bundle withActions(Bundle bundle, List<String> actions) {
        return new Bundle(bundle.id(), bundle.name(), bundle.version(), actions, bundle.resources(), bundle.menus());
    }

    /**
     * 已存在但当前停用的关系同样保留，便于追溯配置变动影响的来源。
     */
    public List<Audience> audiences(String bundleId) {
        Map<String, Map<String, Object>> relations = new LinkedHashMap<>();
        Map<String, List<String>> actions = new LinkedHashMap<>();
        for (Map<String, Object> row : access.auditBundleAudiences(List.of(bundleId))) {
            String key = Values.text(row, "source") + ":" + Values.text(row, "id") + ":" + Values.text(row, "bundleId");
            relations.putIfAbsent(key, row);
            actions.computeIfAbsent(key, value -> new ArrayList<>()).add(Values.text(row, "action"));
        }
        return relations.entrySet().stream().map(entry -> {
            Map<String, Object> row = entry.getValue();
            return new Audience(Values.text(row, "source"), Values.text(row, "id"),
                    new Subject(Values.text(row, "subjectType"), Values.text(row, "subjectId"), Values.text(row, "subjectName")),
                    Values.text(row, "orgScope"), Values.text(row, "roleId"), Values.text(row, "roleName"),
                    Values.text(row, "bundleId"), actions.get(entry.getKey()));
        }).toList();
    }
}
