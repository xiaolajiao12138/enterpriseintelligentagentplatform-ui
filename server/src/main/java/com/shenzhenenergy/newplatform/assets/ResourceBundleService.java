package com.shenzhenenergy.newplatform.assets;

import com.shenzhenenergy.newplatform.core.ApiException;
import com.shenzhenenergy.newplatform.core.PageRequest;
import com.shenzhenenergy.newplatform.core.PageResult;
import com.shenzhenenergy.newplatform.core.RecordDocument;
import com.shenzhenenergy.newplatform.core.Values;
import com.shenzhenenergy.newplatform.identity.AccessService;
import com.shenzhenenergy.newplatform.identity.Actor;
import com.shenzhenenergy.newplatform.identity.NavigationService;
import com.shenzhenenergy.newplatform.identity.UserHubService;
import com.shenzhenenergy.newplatform.operations.OperationAudit;
import com.shenzhenenergy.newplatform.operations.OperationAuditService;
import com.shenzhenenergy.newplatform.persistence.access.AccessData;
import com.shenzhenenergy.newplatform.persistence.access.AuthorizationAuditSnapshots;
import com.shenzhenenergy.newplatform.persistence.access.BundleMenuData;
import com.shenzhenenergy.newplatform.persistence.assets.AssetData;
import com.shenzhenenergy.newplatform.persistence.assets.ResourceCatalogMapper;
import com.shenzhenenergy.newplatform.persistence.identity.IdentityData;
import com.shenzhenenergy.newplatform.persistence.openapi.OpenApiData;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 管理命名资源包及其授权来源，运行时通过包成员动态计算权限。 */
@Service
public class ResourceBundleService {
    private static final List<String> ACTIONS = List.of("USE", "VIEW", "EDIT", "PUBLISH", "ASSIGN");

    private final AccessData store;
    private final AssetData assets;
    private final IdentityData identity;
    private final UserHubService users;
    private final OpenApiData openapi;
    private final AccessService access;
    private final OperationAuditService audit;
    private final AuthorizationAuditSnapshots snapshots;
    private final BundleMenuData menus;
    private final NavigationService navigation;
    private final ResourceCatalogMapper catalog;

    /**
     * 资源包、资源与身份分别使用明确领域存储，成功审计在业务短事务末尾追加。
     */
    public ResourceBundleService(AccessData store, AssetData assets, IdentityData identity, UserHubService users, OpenApiData openapi, AccessService access, OperationAuditService audit, BundleMenuData menus, NavigationService navigation, ResourceCatalogMapper catalog, AuthorizationAuditSnapshots snapshots) {
        this.store = store;
        this.assets = assets;
        this.identity = identity;
        this.users = users;
        this.openapi = openapi;
        this.access = access;
        this.audit = audit;
        this.snapshots = snapshots;
        this.menus = menus;
        this.navigation = navigation;
        this.catalog = catalog;
    }

    /** 列出当前可管理的资源包，并附带存储版本供并发编辑检测。 */
    public List<Map<String, Object>> list(Actor actor) {
        List<RecordDocument> bundles=store.manageableResourceBundles(actor, access.accessibleResourceIds(actor, "ASSIGN"));
        Map<String,List<String>> menuIds=menus.byBundles(bundles.stream().map(RecordDocument::id).toList());
        return bundles.stream()
                .map(bundle->bundleView(bundle,menuIds.getOrDefault(bundle.id(),List.of())))
                .toList();
    }

    /** 以原全部成员管理规则统计和读取资源包页，分页前不装配页外成员。 */
    public Object list(Actor actor, PageRequest page) {
        return list(actor, page, null);
    }

    /** 关键词在原可管理范围内按字面匹配；旧数组调用继续保留数组返回。 */
    public Object list(Actor actor, PageRequest page, String query) {
        String q = query == null || query.isBlank() ? null : query.trim();
        if (page == null && q == null) return list(actor);
        List<String> resourceIds = access.accessibleResourceIds(actor, "ASSIGN");
        boolean allocator = (actor.capable("BUNDLE_MANAGE") || actor.capable("AUTHORIZATION_ASSIGN"));
        long total = page == null ? 0 : catalog.countBundles(actor.userId(), actor.admin(), allocator, resourceIds, q);
        List<RecordDocument> bundles = catalog.bundleIds(actor.userId(), actor.admin(), allocator, resourceIds, q, page == null ? 0 : page.offset(), page == null ? Integer.MAX_VALUE : page.pageSize()).stream()
                .map(store::getResourceBundle).toList();
        Map<String,List<String>> menuIds = menus.byBundles(bundles.stream().map(RecordDocument::id).toList());
        List<Map<String,Object>> items = bundles.stream().map(bundle -> bundleView(bundle, menuIds.getOrDefault(bundle.id(), List.of()))).toList();
        return page == null ? items : PageResult.of(page, items, total);
    }

    /** 创建资源包；每个成员必须具有ASSIGN权限，空包只保留命名和编辑能力。 */
    public Map<String, Object> create(Actor actor, Map<String, Object> body) {
        access.requireCapability(actor,"BUNDLE_MANAGE");
        return store.locked("resource-bundle:create:" + actor.userId(), () -> {
            Map<String, Object> input = validatedBundle(actor, body, null);
            String id = Values.id();
            Instant now = Instant.now();
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("id", id);
            data.put("name", input.get("name"));
            data.put("description", input.get("description"));
            data.put("resourceIds", input.get("resourceIds"));
            data.put("createdBy", actor.userId());
            data.put("updatedAt", now.toString());
            RecordDocument saved = store.createResourceBundle(id, actor.userId(), id, data);
            menus.replace(id,Values.strings(input,"menuIds"));
            var after = snapshots.bundle(saved, List.of(), true);
            Map<String, Object> view = bundleView(saved);
            audit.success(actor, "RESOURCE_BUNDLE_CREATED", OperationAudit.success(actor, target(saved))
                    .withBundles(AuthorizationAuditSnapshots.change(List.of(), List.of(after)), List.of()));
            return view;
        });
    }

    /** 更新包成员前校验既有授权在所有新成员上仍可由当前操作者转授。 */
    public Map<String, Object> update(Actor actor, String id, Map<String, Object> body) {
        return store.locked("resource-bundle:" + id, () -> {
            RecordDocument old = store.getResourceBundle(id);
            List<String> oldMembers = Values.strings(old.data(), "resourceIds");
            access.requireCapability(actor,"BUNDLE_MANAGE");
            requireBundleManager(actor, old);
            if (Values.number(body, "recordVersion", -1) != old.version()) {
                throw new ApiException(409, "VERSION_CONFLICT", "资源包已更新，请刷新后保存");
            }
            var before = snapshots.bundle(old, List.of(), true);
            var audiences = snapshots.audiences(id);
            Map<String, Object> input = validatedBundle(actor, body, old.data());
            List<String> newMembers = Values.strings(input, "resourceIds");
            Set<String> oldMenus = new HashSet<>(before.menus().stream().map(OperationAudit.Menu::id).toList());
            boolean addingMenus=Values.strings(input,"menuIds").stream().anyMatch(menu->!oldMenus.contains(menu));
            // 菜单新增同样属于资源转授；失去分配角色的包创建者仍可移除旧成员，但不能扩权。
            if(addingMenus)requireAllocator(actor);
            validateExistingGrants(actor, id, oldMembers, newMembers, addingMenus);


            Map<String, Object> data = new LinkedHashMap<>(old.data());
            data.put("name", input.get("name"));
            data.put("description", input.get("description"));
            data.put("resourceIds", newMembers);
            data.put("updatedAt", Instant.now().toString());
            RecordDocument saved = store.saveResourceBundle(id, old.ownerId(), id, data);
            menus.replace(id,Values.strings(input,"menuIds"));
            var after = snapshots.bundle(saved, List.of(), true);
            List<OperationAudit.Change> changes = new ArrayList<>();
            List<String> fields = new ArrayList<>();
            if (!before.name().equals(after.name())) {
                changes.add(new OperationAudit.Change("name", before.name(), after.name()));
                fields.add("name");
            }
            if (!Values.text(old.data(), "description").equals(Values.text(saved.data(), "description")))
                fields.add("description");
            if (!oldMembers.equals(newMembers)) fields.add("resourceIds");
            if (!before.menus().equals(after.menus())) fields.add("menuIds");
            Map<String, Object> view = bundleView(saved);
            audit.success(actor, "RESOURCE_BUNDLE_UPDATED", OperationAudit.success(actor, target(saved))
                    .withChanges(changes, fields).withBundles(AuthorizationAuditSnapshots.change(List.of(before), List.of(after)), audiences));
            return view;
        });
    }

    /** 逻辑删除资源包和授权墓碑，不复制或删除任何resource-grant。 */
    public void delete(Actor actor, String id) {
        store.locked("resource-bundle:" + id, () -> {
            RecordDocument bundle = store.getResourceBundle(id);
            access.requireCapability(actor,"BUNDLE_MANAGE");
            requireBundleManager(actor, bundle);
            var before = snapshots.bundle(bundle, List.of(), true);
            var audiences = snapshots.audiences(id);
            List<RecordDocument> grants = grantsFor(id);
            store.deleteResourceBundle(id);
            menus.replace(id, List.of());
            for (RecordDocument grant : grants) store.deleteBundleGrant(grant.id());
            audit.success(actor, "RESOURCE_BUNDLE_DELETED", OperationAudit.success(actor, target(bundle))
                    .withBundles(AuthorizationAuditSnapshots.change(List.of(before), List.of()), audiences));
            return null;
        });
    }

    /** 返回当前可管理资源包的授权记录；权限按成员动态生效。 */
    public List<Map<String, Object>> grants(Actor actor, String bundleId) {
        if (bundleId == null || bundleId.isBlank()) throw invalid("bundleId不能为空");
        RecordDocument bundle = store.getResourceBundle( bundleId);
        requireBundleManager(actor, bundle);
        return grantsFor(bundleId).stream().map(RecordDocument::data).toList();
    }

    /** 沿用原包管理权限后读取授权来源页，省略分页仍返回旧数组。 */
    public Object grants(Actor actor, String bundleId, PageRequest page) {
        if (page == null) return grants(actor, bundleId);
        if (bundleId == null || bundleId.isBlank()) throw invalid("bundleId不能为空");
        requireBundleManager(actor, store.getResourceBundle(bundleId));
        long total = catalog.countBundleGrants(bundleId);
        List<Map<String,Object>> items = catalog.bundleGrantIds(bundleId, page.offset(), page.pageSize()).stream()
                .map(store::getBundleGrant).map(RecordDocument::data).toList();
        return PageResult.of(page, items, total);
    }

    /** 新增包授权；授权动作和组织范围必须均在当前管理者可转授范围内。 */
    public Map<String, Object> grant(Actor actor, Map<String, Object> body) {
        String bundleId = Values.text(body, "bundleId");
        access.requireCapability(actor, "AUTHORIZATION_ASSIGN");
        RecordDocument targetBundle = store.getResourceBundle(bundleId);
        requireBundleManager(actor, targetBundle);
        String requestedType = Values.text(body, "subjectType");
        if (!Set.of("USER", "ORG").contains(requestedType)) throw invalid("授权主体必须为USER或ORG");
        String requestedSubject = Values.text(body, "subjectId");
        if (requestedSubject.isBlank()) throw invalid("subjectId不能为空");
        if ("USER".equals(requestedType)) users.requireAvailableUser(requestedSubject);
        return store.locked("resource-bundle:" + bundleId, () -> {
            RecordDocument bundle = store.getResourceBundle( bundleId);
            String subjectType = Values.text(body, "subjectType");
            String subjectId = Values.text(body, "subjectId");
            if (!Set.of("USER", "ORG").contains(subjectType)) throw invalid("授权主体必须为USER或ORG");
            if (subjectId.isBlank()) throw invalid("subjectId不能为空");
            if (subjectType.equals("ORG")) identity.getOrganization(subjectId); else identity.getUser(subjectId);
            List<String> actions = Values.strings(body, "actions").stream().distinct().toList();
            if (actions.isEmpty() || !ACTIONS.containsAll(actions)) throw invalid("至少选择一项有效权限");
            var snapshot = snapshots.bundle(bundle, actions, false);
            access.requireBundleTransfer(actor, snapshot.resources().stream().map(OperationAudit.Resource::id).toList(), !snapshot.menus().isEmpty(), actions, subjectType, subjectId);

            String orgScope = Values.text(body, "orgScope", "SELF");
            if (!Set.of("SELF", "SUBTREE").contains(orgScope)) throw invalid("组织范围必须为SELF或SUBTREE");
            if (subjectType.equals("USER")) orgScope = "SELF";
            Map<String, Object> data = createGrant(actor, bundleId, subjectType, subjectId, orgScope, actions);
            var operation = assignment(actor, bundle, snapshot, data);
            audit.success(actor, "RESOURCE_BUNDLE_GRANTED", operation);
            return data;
        });
    }

    /**
     * 所选组织共享包锁与一个短事务，逐组织复核当前目录和转授边界。
     */
    public Map<String, Object> grantBatch(Actor actor, Map<String, Object> body) {
        access.requireCapability(actor, "AUTHORIZATION_ASSIGN");
        if (!Set.of("bundleId", "subjectType", "subjectIds", "orgScope", "actions").containsAll(body.keySet())
                || !(body.get("bundleId") instanceof String bundleId) || bundleId.isBlank() || bundleId.length() > 240
                || !"ORG".equals(body.get("subjectType"))
                || !(body.get("orgScope") instanceof String scope) || !Set.of("SELF", "SUBTREE").contains(scope))
            throw invalid("批量资源包分配仅支持组织，需提供有效资源包和组织范围");
        if (!(body.get("subjectIds") instanceof List<?> values) || values.isEmpty() || values.size() > 100)
            throw invalid("subjectIds必须为1至100个组织标识的数组");
        List<String> subjects = new ArrayList<>();
        Set<String> unique = new HashSet<>();
        for (Object value : values) {
            if (!(value instanceof String subject) || subject.isBlank() || subject.length() > 240 || !unique.add(subject))
                throw invalid("组织标识必须为不重复的1至240位非空字符串");
            subjects.add(subject);
        }
        if (!(body.get("actions") instanceof List<?> requestedActions) || requestedActions.isEmpty())
            throw invalid("至少选择一项有效权限");
        List<String> actions = new ArrayList<>();
        for (Object value : requestedActions) {
            if (!(value instanceof String action) || !ACTIONS.contains(action)) throw invalid("存在无效权限");
            if (!actions.contains(action)) actions.add(action);
        }
        List<Map<String, Object>> items = store.locked("resource-bundle:" + bundleId, () -> {
            RecordDocument bundle = store.getResourceBundle(bundleId);
            requireBundleManager(actor, bundle);
            var snapshot = snapshots.bundle(bundle, actions, false);
            List<String> members = snapshot.resources().stream().map(OperationAudit.Resource::id).toList();
            List<Map<String, Object>> granted = new ArrayList<>();
            List<OperationAudit> operations = new ArrayList<>();
            for (String subject : subjects) {
                identity.getOrganization(subject);
                access.requireBundleTransfer(actor, members, !snapshot.menus().isEmpty(), actions, "ORG", subject);
                Map<String, Object> item = createGrant(actor, bundleId, "ORG", subject, scope, actions);
                granted.add(item);
                operations.add(assignment(actor, bundle, snapshot, item));
            }
            audit.success(actor, "RESOURCE_BUNDLE_GRANTED", operations);
            return granted;
        });
        return Map.of("items", items, "count", items.size());
    }

    private Map<String, Object> createGrant(Actor actor, String bundleId, String subjectType, String subjectId, String orgScope, List<String> actions) {
        String id = Values.id();
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("id", id);
        data.put("bundleId", bundleId);
        data.put("subjectType", subjectType);
        data.put("subjectId", subjectId);
        data.put("orgScope", orgScope);
        data.put("actions", actions);
        data.put("grantedBy", actor.userId());
        data.put("createdAt", Instant.now().toString());
        store.createBundleGrant(id, actor.userId(), bundleId, data);
        return data;
    }

    /** 按bundle锁撤销单一授权来源，其他包及直接授权保持独立。 */
    public void revoke(Actor actor, String id) {
        RecordDocument grant = store.getBundleGrant(id);
        String bundleId = Values.text(grant.data(), "bundleId");
        store.locked("resource-bundle:" + bundleId, () -> {
            RecordDocument bundle = store.getResourceBundle(bundleId);
            RecordDocument currentGrant = store.getBundleGrant(id);
            requireBundleManager(actor, bundle);
            access.requireCapability(actor,"AUTHORIZATION_ASSIGN");
            if (!actor.admin() && !access.canRevokeSubject(actor, Values.text(currentGrant.data(), "subjectType"), Values.text(currentGrant.data(), "subjectId"))) {
                throw new ApiException(403, "PERMISSION_DENIED", "授权主体不在管理范围");
            }
            var snapshot = snapshots.bundle(bundle, Values.strings(currentGrant.data(), "actions"), false);
            var operation = assignment(actor, bundle, snapshot, currentGrant.data());
            store.deleteBundleGrant(id);
            audit.success(actor, "RESOURCE_BUNDLE_GRANT_REVOKED", operation);
            return null;
        });
    }

    private Map<String, Object> validatedBundle(Actor actor, Map<String, Object> body, Map<String, Object> previous) {
        if (!body.containsKey("name") || !body.containsKey("resourceIds")) throw invalid("name和resourceIds为必填字段");
        String name = Values.text(body, "name").trim();
        if (name.isEmpty() || name.length() > 160) throw invalid("资源包名称需为1至160字");
        String description = Values.text(body, "description", previous == null ? "" : Values.text(previous, "description"));
        List<String> resourceIds = Values.strings(body, "resourceIds").stream().map(String::trim).filter(value -> !value.isBlank()).distinct().toList();
        requireMembers(actor,previous==null?resourceIds:resourceIds.stream().filter(id->!Values.strings(previous,"resourceIds").contains(id)).toList());
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("name", name);
        result.put("description", description);
        result.put("resourceIds", resourceIds);
        // 兼容旧客户端省略菜单字段的编辑；显式空列表才移除菜单成员。
        List<String> selectedMenus=body.containsKey("menuIds")?Values.strings(body,"menuIds"):previous==null?List.of():menus.menuIds(Values.text(previous,"id"));
        result.put("menuIds",navigation.validateMenuIds(selectedMenus));
        return result;
    }

    private void validateExistingGrants(Actor actor,String bundleId,List<String> oldMembers,List<String> members,boolean addingMenus){
        List<String> added=members.stream().filter(id->!oldMembers.contains(id)).toList();
        if(added.isEmpty()&&!addingMenus)return;
        for(var audience:store.bundleAudiences(bundleId))access.requireTransfer(actor,added,List.of(Values.text(audience,"action")),Values.text(audience,"subjectType"),Values.text(audience,"subjectId"));
    }

    private void requireMembers(Actor actor, List<String> resourceIds) {
        for (String resourceId : resourceIds) {
            assets.getResource(resourceId);
            access.require(actor, resourceId, "ASSIGN");
        }
    }

    private void requireBundleManager(Actor actor, RecordDocument bundle) {
        List<String> resourceIds = Values.strings(bundle.data(), "resourceIds");
        boolean cleanupOnlyPackage = store.activeBundleResourceIds(bundle.id()).isEmpty() && !store.hasBundleMenus(bundle.id());
        // 删除引用不阻止管理剩余内容；真正空包仅由管理员或创建者继续维护。
        if (cleanupOnlyPackage && !actor.admin() && !actor.userId().equals(Values.text(bundle.data(), "createdBy"))) {
            throw new ApiException(403, "PERMISSION_DENIED", "暂无有效内容的资源包仅允许管理员或创建者维护");
        }
        if (!actor.admin() && !cleanupOnlyPackage && !(actor.capable("BUNDLE_MANAGE") || actor.capable("AUTHORIZATION_ASSIGN"))) {
            throw new ApiException(403, "PERMISSION_DENIED", "缺少资源包管理或授权分配资格");
        }
        requireExistingMembers(actor, resourceIds);
    }

    private void requireExistingMembers(Actor actor, List<String> resourceIds) {
        for (String resourceId : resourceIds) {
            // 删除资源保留在旧包中的引用供负责人清理；仍有效的成员始终要求ASSIGN。
            if (assets.findResource(resourceId).isPresent()) access.require(actor, resourceId, "ASSIGN");
        }
    }

    private List<RecordDocument> grantsFor(String bundleId) {
        return store.bundleGrantsFor(bundleId);
    }

    private Map<String, Object> bundleView(RecordDocument record) {
        return bundleView(record,menus.menuIds(record.id()));
    }

    private Map<String, Object> bundleView(RecordDocument record,List<String> menuIds) {
        Map<String, Object> view = new LinkedHashMap<>(record.data());
        view.put("recordVersion", record.version());
        view.put("menuIds",menuIds);
        view.put("audiences",store.bundleAudiences(record.id()));
        List<Map<String, Object>> cleaned = store.cleanedBundleResources(record.id());
        view.put("cleanedResources", cleaned);
        view.put("unavailableResourceIds", cleaned.stream().map(item -> Values.text(item, "id")).toList());
        return view;
    }

    private void requireAllocator(Actor actor){access.requireCapability(actor,"AUTHORIZATION_ASSIGN");
    }

    private OperationAudit.Target target(RecordDocument bundle) {
        return new OperationAudit.Target("RESOURCE_BUNDLE", bundle.id(), Values.text(bundle.data(), "name"), bundle.version(), null, null);
    }

    private OperationAudit assignment(Actor actor, RecordDocument bundle, OperationAudit.Bundle snapshot, Map<String, Object> relation) {
        String type = Values.text(relation, "subjectType"), id = Values.text(relation, "subjectId");
        var subject = new OperationAudit.Subject(type, id, identity.auditSubjectName(type, id));
        return OperationAudit.success(actor, target(bundle)).withAssignment(new OperationAudit.Assignment("DIRECT_BUNDLE",
                Values.text(relation, "id"), subject, Values.text(relation, "orgScope"), List.of(snapshot), List.of()));
    }

    private ApiException invalid(String message) {
        return new ApiException(400, "VALIDATION_FAILED", message);
    }
}
