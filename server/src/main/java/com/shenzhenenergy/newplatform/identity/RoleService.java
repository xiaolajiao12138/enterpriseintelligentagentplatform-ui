package com.shenzhenenergy.newplatform.identity;

import com.shenzhenenergy.newplatform.core.ApiException;
import com.shenzhenenergy.newplatform.core.Values;
import com.shenzhenenergy.newplatform.operations.OperationAudit;
import com.shenzhenenergy.newplatform.operations.OperationAuditService;
import com.shenzhenenergy.newplatform.persistence.access.AccessData;
import com.shenzhenenergy.newplatform.persistence.access.AuthorizationAuditSnapshots;
import com.shenzhenenergy.newplatform.persistence.access.BundleMenuData;
import com.shenzhenenergy.newplatform.persistence.identity.IdentityData;
import com.shenzhenenergy.newplatform.persistence.role.RoleData;
import com.shenzhenenergy.newplatform.persistence.role.RoleRow;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 角色定义及角色分配本阶段仅平台管理员维护。 */
@Service
public class RoleService {
    public static final Set<String> CAPABILITIES=Set.of("RESOURCE_CREATE","BUNDLE_MANAGE","AUTHORIZATION_ASSIGN");
    private static final Set<String> ACTIONS=Set.of("USE","VIEW","EDIT","PUBLISH","ASSIGN");
    private final RoleData roles;
    private final AccessData bundles;
    private final BundleMenuData menus;
    private final IdentityData identities;
    private final UserHubService users;
    private final AccessService access;
    private final OperationAuditService audit;
    private final AuthorizationAuditSnapshots snapshots;

    public RoleService(RoleData roles, AccessData bundles, BundleMenuData menus, IdentityData identities, UserHubService users, AccessService access, OperationAuditService audit, AuthorizationAuditSnapshots snapshots) {
        this.roles = roles;
        this.bundles = bundles;
        this.menus = menus;
        this.identities = identities;
        this.users = users;
        this.access = access;
        this.audit = audit;
        this.snapshots = snapshots;
    }
    public List<Map<String,Object>> list(Actor actor){admin(actor);return roles.list();}
    public Map<String,Object> save(Actor actor,String id,Map<String,Object> body){
        admin(actor);String roleId=id==null?Values.id():id;
        return roles.locked(roleId,()->{
            RoleRow old=id==null?null:roles.get(id);
            if (old != null && "PLATFORM_ADMIN".equals(old.systemRole))
                throw new ApiException(409, "SYSTEM_ROLE_IMMUTABLE", "平台管理员为系统预置角色，不可编辑");
            if(body.containsKey("systemRole")||body.containsKey("platformAdmin"))throw invalid("系统角色标记由服务端控制");
            String code=Values.text(body,"code").trim();String name=Values.text(body,"name").trim();
            if(!code.matches("[A-Za-z][A-Za-z0-9_-]{0,79}")||name.isBlank()||name.length()>160)throw invalid("角色编码需为字母开头的1至80位标识，名称为1至160字");
            if(old!=null&&!old.code.equals(code))throw invalid("角色编码创建后不能修改");
            if(old!=null&&Values.number(body,"recordVersion",-1)!=old.version)throw new ApiException(409,"VERSION_CONFLICT","角色已修改，请刷新后保存");
            if(!(body.get("enabled") instanceof Boolean))throw invalid("enabled必须为布尔值");
            Map<String, Object> previous = old == null ? null : roles.view(old);
            List<Map<String, Object>> audiences = old == null ? List.of() : roles.assignments(roleId, null, null);
            List<String> capabilities=Values.strings(body,"capabilities").stream().distinct().toList();if(!CAPABILITIES.containsAll(capabilities))throw invalid("存在未知平台功能资格");
            if(!(body.get("bundles") instanceof List<?> bindings))throw invalid("bundles必须为数组");
            List<Map<String,Object>> selected=new ArrayList<>();Set<String> ids=new HashSet<>();Set<String> menuIds=new HashSet<>();
            for (Object value : bindings) {
                Map<String, Object> binding = bundles.map(value);
                String bundleId = Values.text(binding, "bundleId");
                if (!ids.add(bundleId)) throw invalid("同一资源包只能绑定一次");
                List<String> actions = Values.strings(binding, "actions").stream().distinct().toList();
                if (actions.isEmpty() || !ACTIONS.containsAll(actions)) throw invalid("每个资源包需选择有效操作");
                selected.add(Map.of("bundleId", bundleId, "actions", actions));
            }
            Map<String, Object> nextDefinition = Map.of("bundles", selected);
            var states = snapshots.roleBundleStates(previous == null ? List.of(nextDefinition) : List.of(previous, nextDefinition));
            List<OperationAudit.Bundle> before = previous == null ? List.of() : snapshots.roleBundles(previous, states);
            List<OperationAudit.Bundle> after = snapshots.roleBundles(nextDefinition, states);
            after.forEach(bundle -> bundle.menus().forEach(menu -> menuIds.add(menu.id())));
            if(Values.bool(body,"enabled",true)){
                Map<String,List<String>> previousActions=new HashMap<>();
                if (old != null && old.enabled) for (Object value : (List<?>) previous.get("bundles")) {
                    var binding = bundles.map(value);
                    previousActions.put(Values.text(binding, "bundleId"), Values.strings(binding, "actions"));
                }
                for (var snapshot : after) {
                    List<String> added = snapshot.actions().stream().filter(action -> !previousActions.getOrDefault(snapshot.id(), List.of()).contains(action)).toList();
                    if (added.isEmpty()) continue;
                    for (var audience : audiences)
                        access.requireBundleTransfer(actor, snapshot.resources().stream().map(OperationAudit.Resource::id).toList(), !snapshot.menus().isEmpty(), added, Values.text(audience, "subjectType"), Values.text(audience, "subjectId"));
                }
            }
            if(capabilities.contains("BUNDLE_MANAGE")&&!menuIds.contains("resource-bundles"))throw invalid("资源包管理资格需配套资源包菜单");
            if(capabilities.contains("AUTHORIZATION_ASSIGN")&&!menuIds.contains("organization"))throw invalid("授权分配资格需配套组织与授权菜单");
            Map<String,Object> input=new LinkedHashMap<>(body);input.put("code",code);input.put("name",name);input.put("capabilities",capabilities);input.put("bundles",selected);
            var result = roles.save(roleId, actor.userId(), input, old);
            List<OperationAudit.Change> changes = new ArrayList<>();
            List<String> fields = new ArrayList<>();
            if (previous == null || !Values.text(previous, "name").equals(name)) {
                changes.add(new OperationAudit.Change("name", previous == null ? null : Values.text(previous, "name"), name));
                fields.add("name");
            }
            if (previous == null || old.enabled != Values.bool(input, "enabled", true)) {
                changes.add(new OperationAudit.Change("enabled", previous == null ? null : String.valueOf(old.enabled), String.valueOf(Values.bool(input, "enabled", true))));
                fields.add("enabled");
            }
            List<String> oldCapabilities = previous == null ? List.of() : Values.strings(previous, "capabilities");
            if (!Set.copyOf(oldCapabilities).equals(Set.copyOf(capabilities))) {
                changes.add(new OperationAudit.Change("capabilities", String.join(",", oldCapabilities), String.join(",", capabilities)));
                fields.add("capabilities");
            }
            if (previous == null || !Values.text(previous, "description").equals(Values.text(input, "description")))
                fields.add("description");
            if (!bindingActions(before).equals(bindingActions(after))) fields.add("bundles");
            var operation = OperationAudit.success(actor, target(result)).withChanges(changes, fields)
                    .withBundles(AuthorizationAuditSnapshots.change(before, after), roleAudiences(roleId, name, audiences, before, after));
            audit.success(actor, "ROLE_SAVED", operation);
            return result;
        });
    }
    public List<Map<String,Object>> assignments(Actor actor,String roleId,String type,String subject){admin(actor);return roles.assignments(roleId,type,subject);}
    public Map<String,Object> assign(Actor actor,Map<String,Object> body){
        admin(actor);String roleId=Values.text(body,"roleId"),type=Values.text(body,"subjectType"),subject=Values.text(body,"subjectId"),scope=Values.text(body,"orgScope","SELF");
        if(!Set.of("USER","ORG").contains(type)||subject.isBlank()||!Set.of("SELF","SUBTREE").contains(scope))throw invalid("授权主体和组织范围无效");
        if ("USER".equals(type)) {
            users.requireAvailableUser(subject);
            if (!Values.bool(identities.getUser(subject).data(), "enabled", false))
                throw invalid("不能向停用人员新增角色");
            scope = "SELF";
        } else identities.getOrganization(subject);
        String assignedScope=scope;
        return roles.locked(roleId,()->{var role=roles.get(roleId);if(!role.enabled)throw invalid("角色已停用");var definition=roles.view(role);
            var bundleSnapshots = snapshots.roleBundles(definition);
            requireRoleTransfer(actor, bundleSnapshots, type, subject);
            var result = roles.assign(roleId, type, subject, assignedScope, actor.userId());
            var operation = assignment(actor, definition, bundleSnapshots, result);
            audit.success(actor, "ROLE_ASSIGNED", operation);
            return result;
        });
    }

    /**
     * 所选组织在同一个角色短事务中分配；任一组织或已有分配冲突使整批回滚。
     */
    public Map<String, Object> assignBatch(Actor actor, Map<String, Object> body) {
        admin(actor);
        if (!Set.of("roleId", "subjectType", "subjectIds", "orgScope").containsAll(body.keySet())
                || !(body.get("roleId") instanceof String roleId) || roleId.isBlank() || roleId.length() > 240
                || !"ORG".equals(body.get("subjectType"))
                || !(body.get("orgScope") instanceof String scope) || !Set.of("SELF", "SUBTREE").contains(scope))
            throw invalid("批量角色分配仅支持组织，需提供有效角色和组织范围");
        if (!(body.get("subjectIds") instanceof List<?> values) || values.isEmpty() || values.size() > 100)
            throw invalid("subjectIds必须为1至100个组织标识的数组");
        List<String> subjects = new ArrayList<>();
        Set<String> unique = new HashSet<>();
        for (Object value : values) {
            if (!(value instanceof String subject) || subject.isBlank() || subject.length() > 240 || !unique.add(subject))
                throw invalid("组织标识必须为不重复的1至240位非空字符串");
            subjects.add(subject);
        }
        List<Map<String, Object>> items = roles.locked(roleId, () -> {
            var role = roles.get(roleId);
            if (!role.enabled) throw invalid("角色已停用");
            var definition = roles.view(role);
            var bundleSnapshots = snapshots.roleBundles(definition);
            List<Map<String, Object>> assigned = new ArrayList<>();
            List<OperationAudit> operations = new ArrayList<>();
            for (String subject : subjects) {
                identities.getOrganization(subject);
                requireRoleTransfer(actor, bundleSnapshots, "ORG", subject);
                var item = roles.assign(roleId, "ORG", subject, scope, actor.userId());
                assigned.add(item);
                operations.add(assignment(actor, definition, bundleSnapshots, item));
            }
            audit.success(actor, "ROLE_ASSIGNED", operations);
            return assigned;
        });
        return Map.of("items", items, "count", items.size());
    }

    private void requireRoleTransfer(Actor actor, List<OperationAudit.Bundle> bundleSnapshots, String type, String subject) {
        for (var bundle : bundleSnapshots)
            access.requireBundleTransfer(actor, bundle.resources().stream().map(OperationAudit.Resource::id).toList(), !bundle.menus().isEmpty(), bundle.actions(), type, subject);
    }

    public void revoke(Actor actor, String id) {
        admin(actor);
        var assignment = roles.assignment(id);
        roles.locked(assignment.roleId, () -> {
            var current = roles.assignment(id);
            var definition = roles.view(roles.get(current.roleId));
            var relation = Map.<String, Object>of("id", current.id, "subjectType", current.subjectType,
                    "subjectId", "USER".equals(current.subjectType) ? current.subjectUserId : current.subjectOrgId, "orgScope", current.orgScope);
            var operation = assignment(actor, definition, snapshots.roleBundles(definition), relation);
            roles.revoke(id);
            audit.success(actor, "ROLE_ASSIGNMENT_REVOKED", operation);
            return null;
        });
    }

    private OperationAudit.Target target(Map<String, Object> role) {
        return new OperationAudit.Target("PLATFORM_ROLE", Values.text(role, "id"), Values.text(role, "name"), Values.number(role, "recordVersion", 0), null, null);
    }

    private OperationAudit assignment(Actor actor, Map<String, Object> role, List<OperationAudit.Bundle> bundleSnapshots, Map<String, Object> relation) {
        String type = Values.text(relation, "subjectType"), id = Values.text(relation, "subjectId");
        return OperationAudit.success(actor, target(role)).withAssignment(new OperationAudit.Assignment("PLATFORM_ROLE",
                Values.text(relation, "id"), new OperationAudit.Subject(type, id, identities.auditSubjectName(type, id)),
                Values.text(relation, "orgScope"), bundleSnapshots, Values.strings(role, "capabilities")));
    }

    private Map<String, List<String>> bindingActions(List<OperationAudit.Bundle> snapshots) {
        Map<String, List<String>> result = new LinkedHashMap<>();
        for (var bundle : snapshots) result.put(bundle.id(), bundle.actions().stream().sorted().toList());
        return result;
    }

    private List<OperationAudit.Audience> roleAudiences(String roleId, String roleName, List<Map<String, Object>> relations,
                                                        List<OperationAudit.Bundle> before, List<OperationAudit.Bundle> after) {
        Map<String, OperationAudit.Bundle> affected = new LinkedHashMap<>();
        before.forEach(bundle -> affected.put(bundle.id(), bundle));
        after.forEach(bundle -> affected.put(bundle.id(), bundle));
        List<OperationAudit.Audience> result = new ArrayList<>();
        for (var relation : relations) {
            var subject = new OperationAudit.Subject(Values.text(relation, "subjectType"), Values.text(relation, "subjectId"), Values.text(relation, "subjectName"));
            if (affected.isEmpty())
                result.add(new OperationAudit.Audience("PLATFORM_ROLE", Values.text(relation, "id"), subject, Values.text(relation, "orgScope"), roleId, roleName, "", List.of()));
            for (var bundle : affected.values())
                result.add(new OperationAudit.Audience("PLATFORM_ROLE", Values.text(relation, "id"), subject,
                        Values.text(relation, "orgScope"), roleId, roleName, bundle.id(), bundle.actions()));
        }
        return result;
    }

    private void admin(Actor actor){if(!actor.admin())throw new ApiException(403,"PERMISSION_DENIED","仅平台管理员可维护角色及角色分配");}
    private ApiException invalid(String message){return new ApiException(400,"VALIDATION_FAILED",message);}
}
