package com.shenzhenenergy.newplatform.identity;

import com.shenzhenenergy.newplatform.core.ApiException;
import com.shenzhenenergy.newplatform.persistence.role.RoleMapper;
import com.shenzhenenergy.newplatform.persistence.role.RoleData;
import com.shenzhenenergy.newplatform.persistence.role.RoleRow;
import com.shenzhenenergy.newplatform.persistence.shared.PersistenceSupport;
import com.shenzhenenergy.newplatform.persistence.shared.TransactionMapper;
import com.shenzhenenergy.newplatform.persistence.identity.IdentityData;
import com.shenzhenenergy.newplatform.persistence.identity.IdentityMapper;
import com.shenzhenenergy.newplatform.persistence.identity.OrganizationRow;
import com.shenzhenenergy.newplatform.persistence.operations.OperationsData;
import com.shenzhenenergy.newplatform.persistence.operations.OperationsMapper;
import com.shenzhenenergy.newplatform.persistence.operations.AuditRow;
import com.shenzhenenergy.newplatform.persistence.operations.AuditHeadRow;
import com.shenzhenenergy.newplatform.operations.AuditChainService;
import com.shenzhenenergy.newplatform.operations.OperationAuditService;
import com.shenzhenenergy.newplatform.persistence.access.AuthorizationAuditSnapshots;
import com.shenzhenenergy.newplatform.persistence.access.AccessData;
import com.shenzhenenergy.newplatform.persistence.access.AccessMapper;
import com.shenzhenenergy.newplatform.persistence.assets.AssetData;
import com.shenzhenenergy.newplatform.core.RecordDocument;
import com.shenzhenenergy.newplatform.persistence.role.RoleAssignmentRow;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.*;
import java.lang.reflect.Proxy;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.transaction.support.AbstractPlatformTransactionManager;
import org.springframework.transaction.support.DefaultTransactionStatus;

/** 当前 RoleService 源码的无服务保护回归探针。 */
public final class PlatformAdminProbe {
    private static int checks;
    private static int passed;

    public static void main(String[] args) {
        for (Map<String,Object> body : definitions()) rejectsProtected(body, "管理员定义编辑");
        rejectsProtected(Map.of("systemRole", "PLATFORM_ADMIN"), "伪造系统标记");
        rejectsProtected(Map.of("platformAdmin", true), "伪造管理员标记");
        ordinaryRoleStillEditable();
        versionConflictStillApplies();
        nonAdminStillDenied();
        seedDescriptions();
        forgedNewRoleFlags();
        assignmentAndRevocationRemainAvailable();
        existingAuthorizationBoundaries();
        System.out.println("PLATFORM_ADMIN_PASSED checks=" + checks + " passed=" + passed
                + " services=NOT_STARTED database=NOT_CONNECTED");
    }

    private static List<Map<String,Object>> definitions() {
        List<Map<String,Object>> values = new ArrayList<>();
        values.add(Map.of("code", "ADMIN", "name", "平台管理员", "description", "原值", "enabled", true,
                "capabilities", List.of(), "bundles", List.of(), "recordVersion", 7));
        values.add(Map.of("code", "ADMIN_CHANGED", "name", "平台管理员", "description", "原值", "enabled", true,
                "capabilities", List.of(), "bundles", List.of(), "recordVersion", 7));
        values.add(Map.of("code", "ADMIN", "name", "改名", "description", "修改说明", "enabled", true,
                "capabilities", List.of("RESOURCE_CREATE"), "bundles", List.of(), "recordVersion", 7));
        values.add(Map.of("code", "ADMIN", "name", "平台管理员", "description", "原值", "enabled", false,
                "capabilities", List.of(), "bundles", List.of(), "recordVersion", 7));
        values.add(Map.of("code", "ADMIN", "name", "平台管理员", "description", "原值", "enabled", true,
                "capabilities", List.of(), "bundles", List.of(Map.of("bundleId", "bundle", "actions", List.of("USE"))), "recordVersion", 7));
        return values;
    }

    private static void rejectsProtected(Map<String,Object> body, String label) {
        RoleFixture fixture = new RoleFixture(adminRow());
        RoleRow before = fixture.state.row;
        List<String> capabilitiesBefore = List.copyOf(fixture.state.capabilities);
        List<String> bundlesBefore = List.copyOf(fixture.state.bundleIds);
        List<String> actionsBefore = List.copyOf(fixture.state.actions);
        Throwable thrown = thrown(() -> service(fixture).save(actor(true), "platform-admin", body));
        if (thrown == null)
            throw new AssertionError(label + "应返回409 SYSTEM_ROLE_IMMUTABLE，实际=已接受，角色行写="
                    + fixture.state.roleWrites + "，关系写=" + fixture.state.relationWrites + "，审计记录=" + fixture.auditEvents());
        if (!(thrown instanceof ApiException error))
            throw new AssertionError(label + "应返回409 SYSTEM_ROLE_IMMUTABLE，实际=" + thrown.getClass().getSimpleName()
                    + "，持久化写调用=" + fixture.state.roleWrites + fixture.state.relationWrites, thrown);
        equal(409, error.status(), label + " HTTP 状态");
        equal("SYSTEM_ROLE_IMMUTABLE", error.code(), label + "错误码");
        equal("平台管理员为系统预置角色，不可编辑", error.getMessage(), label + "消息");
        equal(0, fixture.state.roleWrites, label + "不写角色行");
        check(fixture.state.row == before && fixture.state.row.version == 7, label + "角色行与row_version保持原样");
        equal(0, fixture.state.relationWrites, label + "不改资格、资源包或动作");
        equal(capabilitiesBefore, fixture.state.capabilities, label + "资格快照不变");
        equal(bundlesBefore, fixture.state.bundleIds, label + "资源包快照不变");
        equal(actionsBefore, fixture.state.actions, label + "动作快照不变");
        equal(0, fixture.auditEvents(), label + "不调用成功审计入口");
    }

    private static void ordinaryRoleStillEditable() {
        RoleFixture fixture = new RoleFixture(row("custom", "CUSTOM", ""));
        Map<String,Object> body = Map.of("code", "CUSTOM", "name", "普通角色", "description", "更新", "enabled", true,
                "capabilities", List.of(), "bundles", List.of(), "recordVersion", 7);
        Map<String,Object> result = service(fixture).save(actor(true), "custom", body);
        equal("普通角色", result.get("name"), "普通角色保存结果");
        equal(8L, result.get("recordVersion"), "普通角色乐观锁版本递增");
        equal(1, fixture.state.roleWrites, "普通角色行写一次");
        equal(1, fixture.auditEvents(), "普通角色保存调用既有审计入口");
    }

    private static void versionConflictStillApplies() {
        RoleFixture fixture = new RoleFixture(row("custom", "CUSTOM", ""));
        Map<String,Object> body = Map.of("code", "CUSTOM", "name", "普通角色", "enabled", true,
                "capabilities", List.of(), "bundles", List.of(), "recordVersion", 6);
        ApiException error = expect(ApiException.class, () -> service(fixture).save(actor(true), "custom", body));
        equal("VERSION_CONFLICT", error.code(), "普通角色版本冲突语义保留");
        equal(0, fixture.state.roleWrites, "版本冲突前不写");
    }

    private static void nonAdminStillDenied() {
        RoleFixture fixture = new RoleFixture(adminRow());
        ApiException error = expect(ApiException.class, () -> service(fixture).save(actor(false), "platform-admin", Map.of()));
        equal(403, error.status(), "非管理员仍拒绝");
        equal("PERMISSION_DENIED", error.code(), "非管理员错误码不变");
        equal(0, fixture.state.reads, "调用者校验先于角色读取");
    }

    private static void seedDescriptions() {
        RoleFixture fixture = new RoleFixture(null);
        fixture.roles.seed("platform-admin", "ADMIN", "平台管理员", "PLATFORM_ADMIN", List.of(), null);
        equal("系统预置，不可编辑，无需资源包", fixture.state.row.description, "新建管理员说明体现保护语义");
        RoleFixture member = new RoleFixture(null);
        member.roles.seed("platform-member", "MEMBER", "平台成员", "", List.of(), null);
        equal("平台预置，可由管理员维护", member.state.row.description, "其他种子说明不变");
    }

    private static void forgedNewRoleFlags() {
        for (String field : List.of("systemRole", "platformAdmin")) {
            RoleFixture fixture = new RoleFixture(null);
            Map<String,Object> body = new LinkedHashMap<>();
            body.put("code", "CUSTOM"); body.put("name", "普通角色"); body.put("enabled", true);
            body.put("capabilities", List.of()); body.put("bundles", List.of()); body.put(field, "systemRole".equals(field) ? "PLATFORM_ADMIN" : true);
            ApiException error = expect(ApiException.class, () -> service(fixture).save(actor(true), null, body));
            equal("VALIDATION_FAILED", error.code(), "新角色伪造" + field + "仍拒绝");
            equal(0, fixture.state.roleWrites + fixture.state.relationWrites, "伪造" + field + "不写入");
        }
        RoleFixture sameName = new RoleFixture(row("ordinary", "ADMIN_COPY", ""));
        sameName.state.row.name = "平台管理员";
        var body = Map.<String,Object>of("code", "ADMIN_COPY", "name", "平台管理员", "enabled", true,
                "capabilities", List.of(), "bundles", List.of(), "recordVersion", 7);
        Map<String,Object> result = service(sameName).save(actor(true), "ordinary", body);
        equal("平台管理员", result.get("name"), "同名普通角色仍可编辑");
    }

    private static void assignmentAndRevocationRemainAvailable() {
        RoleFixture fixture = new RoleFixture(row("platform-admin", "ADMIN", "PLATFORM_ADMIN"));
        fixture.state.capabilities.clear(); fixture.state.bundleIds.clear(); fixture.state.actions.clear();
        Map<String,Object> assigned = fixture.service().assign(actor(true), Map.of("roleId", "platform-admin",
                "subjectType", "ORG", "subjectId", "synthetic-org", "orgScope", "SUBTREE"));
        equal("SUBTREE", assigned.get("orgScope"), "管理员角色分配继续支持组织范围");
        equal(1, fixture.state.assignmentWrites, "管理员角色分配成功写一次");
        fixture.service().revoke(actor(true), String.valueOf(assigned.get("id")));
        equal(1, fixture.state.revocationWrites, "管理员角色撤销仍可用");
    }

    private static void existingAuthorizationBoundaries() {
        Actor admin = actor(true);
        IdentityService identities = new IdentityService(null, null, null, null, "disabled", "") {
            @Override public Actor current(Actor supplied) { return supplied; }
        };
        boolean[] directoryAdmin = {false};
        String[] directoryAction = {""};
        AccessMapper mapper = (AccessMapper) Proxy.newProxyInstance(AccessMapper.class.getClassLoader(), new Class<?>[]{AccessMapper.class}, (proxy, method, args) -> {
            if (method.getName().equals("keyBundleIdsForResource")) return List.of();
            if (method.getName().equals("accessibleResourceIds")) { directoryAction[0] = (String) args[2]; directoryAdmin[0] = (boolean) args[3]; return List.of("known-resource"); }
            return method.getReturnType() == boolean.class ? false : method.getReturnType() == int.class ? 0 : List.of();
        });
        AccessData data = new AccessData(mapper, null);
        RecordDocument enabled = new RecordDocument("resource", "known-resource", "owner", "known-resource", Map.of("status", "ACTIVE", "publishedVersion", 1), 1, "", "");
        RecordDocument disabled = new RecordDocument("resource", "disabled-resource", "owner", "disabled-resource", Map.of("status", "DISABLED", "publishedVersion", 1), 1, "", "");
        AssetData assets = new AssetData(null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null) {
            @Override public Optional<RecordDocument> findResource(String id) { return Optional.ofNullable("known-resource".equals(id) ? enabled : "disabled-resource".equals(id) ? disabled : null); }
        };
        AccessService access = new AccessService(data, assets, null, identities);
        check(admin.capable("ANY_PLATFORM_CAPABILITY"), "真实Actor管理员资格放行");
        check(access.can(admin, "known-resource", "EDIT"), "真实AccessService已知动作放行");
        check(!access.can(admin, "known-resource", "UNKNOWN"), "真实AccessService未知动作拒绝");
        check(!access.can(admin, "disabled-resource", "USE"), "真实AccessService停用资源USE拒绝");
        equal(List.of("known-resource"), access.accessibleResourceIds(admin, "VIEW"), "管理员目录资源ID经现有AccessData查询");
        check(directoryAdmin[0] && "VIEW".equals(directoryAction[0]), "目录查询沿用管理员参数和已知动作");
        Actor key = new Actor("api-key:synthetic", "Key", List.of(), List.of(), List.of(), true, Map.of(), "synthetic", "");
        check(!key.admin(), "API Key不继承管理员标记");
        check(!access.can(key, "known-resource", "USE"), "真实AccessService Key无绑定包不继承管理员USE");
        check(access.canManageSubject(admin, "ORG", "outside-org"), "管理员组织范围放行");
        NavigationService navigation = new NavigationService(null, identities, data);
        check(!navigation.navigation(admin).menuIds().isEmpty(), "真实Navigation管理员菜单放行");
        equal(List.of(), navigation.navigation(key).menuIds(), "Navigation不向Key继承管理员菜单");
        ApiException owner = expect(ApiException.class, () -> access.requireOwner(admin, "another-user"));
        equal("PERMISSION_DENIED", owner.code(), "requireOwner继续拒绝他人私人内容");
        ApiException unbound = expect(ApiException.class, () -> access.requireUse(new ExecutionScope(admin, "", "entry", Map.of()), "dependency"));
        equal("DEPENDENCY_NOT_BOUND", unbound.code(), "执行上下文未绑定依赖仍拒绝");
    }

    private static RoleService service(RoleFixture fixture) { return fixture.service(); }
    private static RoleService service(RoleData roles) {
        return new RoleService(roles, null, null, null, null, null, null, null);
    }
    private static Actor actor(boolean admin) {
        return new Actor("synthetic", "合成管理员", List.of(), List.of(), List.of(), admin, Map.of(), "", "");
    }
    private static RoleRow adminRow() { return row("platform-admin", "ADMIN", "PLATFORM_ADMIN"); }
    private static RoleRow row(String id, String code, String systemRole) {
        RoleRow row = new RoleRow(); row.id = id; row.code = code; row.systemRole = systemRole;
        row.version = 7; row.statusCd = "VALID"; row.enabled = true; return row;
    }

    private static final class RoleFixture {
        final State state = new State();
        final PersistenceSupport support;
        final IdentityData identity;
        final PlatformTransactionManager tx;
        final AuditState auditState = new AuditState();
        final RoleData roles;
        RoleFixture(RoleRow row) {
            state.row = row;
            if (row != null && row.statusCd == null) row.statusCd = "VALID";
            if (row == null || !"PLATFORM_ADMIN".equals(row.systemRole)) {
                state.capabilities.clear(); state.bundleIds.clear(); state.actions.clear();
            }
            TransactionMapper transactionMapper = (TransactionMapper) Proxy.newProxyInstance(TransactionMapper.class.getClassLoader(), new Class<?>[]{TransactionMapper.class}, (proxy, method, args) -> null);
            tx = new AbstractPlatformTransactionManager() {
                private Object current;
                protected Object doGetTransaction() { return current == null ? new Object() : current; }
                protected boolean isExistingTransaction(Object transaction) { return current != null; }
                protected void doBegin(Object transaction, TransactionDefinition definition) { current = transaction; }
                protected void doCommit(DefaultTransactionStatus status) { }
                protected void doRollback(DefaultTransactionStatus status) { }
                protected void doCleanupAfterCompletion(Object transaction) { current = null; }
            };
            support = new PersistenceSupport(new ObjectMapper(), transactionMapper, new TransactionTemplate(tx));
            IdentityMapper identityMapper = (IdentityMapper) Proxy.newProxyInstance(IdentityMapper.class.getClassLoader(), new Class<?>[]{IdentityMapper.class}, (proxy, method, args) -> method.getName().equals("findOrganization") ? organization() : null);
            identity = new IdentityData(identityMapper, support);
            RoleMapper mapper = (RoleMapper) Proxy.newProxyInstance(RoleMapper.class.getClassLoader(), new Class<?>[]{RoleMapper.class}, (proxy, method, args) -> {
                String name = method.getName();
                if (name.equals("find")) { state.reads++; return state.row; }
                if (name.equals("codeExists")) return false;
                if (name.equals("capabilities")) return state.capabilities;
                if (name.equals("actions")) return state.actions;
                if (name.equals("bundles")) return state.bundleIds.stream().map(bundleId -> Map.<String,Object>of("bundleId", bundleId, "bundleName", bundleId)).toList();
                if (name.equals("assignments")) return state.assignments.values().stream().toList();
                if (name.equals("insert")) { state.roleWrites++; state.row = (RoleRow) args[0]; return 1; }
                if (name.equals("update")) { state.roleWrites++; state.row = (RoleRow) args[0]; return 1; }
                if (name.startsWith("clear") || name.equals("capability") || name.equals("bundle") || name.equals("action")) { state.relationWrites++; return 1; }
                if (name.equals("assigned")) return false;
                if (name.equals("assign")) { state.assignmentWrites++; state.assignments.put(((RoleAssignmentRow) args[0]).id, (RoleAssignmentRow) args[0]); return 1; }
                if (name.equals("assignment")) return state.assignments.get(args[0]);
                if (name.equals("revoke")) { state.revocationWrites++; state.assignments.remove(args[0]); return 1; }
                if (method.getReturnType() == boolean.class) return false;
                if (method.getReturnType() == int.class) return 0;
                return null;
            });
            roles = new RoleData(mapper, support);
            OperationsMapper operationsMapper = (OperationsMapper) Proxy.newProxyInstance(OperationsMapper.class.getClassLoader(), new Class<?>[]{OperationsMapper.class}, (proxy, method, args) -> switch (method.getName()) {
                case "findAudit" -> auditState.audits.get(args[0]);
                case "findAuditHead" -> auditState.head;
                case "chainedAuditCount" -> (long) auditState.audits.size();
                case "runExists" -> false;
                case "auditOrganizations" -> List.of();
                case "insertAudit" -> { AuditRow audit = (AuditRow) args[0]; auditState.audits.put(audit.id, audit); yield 1; }
                case "insertAuditHead", "updateAuditHead" -> { auditState.head = (AuditHeadRow) args[0]; yield 1; }
                case "insertAuditOrganization" -> 1;
                default -> method.getReturnType() == boolean.class ? false : method.getReturnType() == int.class ? 0 : method.getReturnType() == long.class ? 0L : List.of();
            });
            OperationsData operations = new OperationsData(operationsMapper, support);
            AuditChainService audit = new AuditChainService(operations, support, tx);
            this.audit = audit;
        }
        final AuditChainService audit;
        RoleService service() { var access = new AccessData(null, support); return new RoleService(roles, access, null, identity, null, null, new OperationAuditService(audit, support), new AuthorizationAuditSnapshots(access)); }
        int auditEvents() { return auditState.audits.size(); }
        private OrganizationRow organization() { OrganizationRow org = new OrganizationRow(); support.initialize(org); org.id = "synthetic-org"; org.name = org.id; org.enabled = true; org.directoryPresent = true; org.syncedAt = org.createdAt; return org; }
    }
    private static final class State {
        RoleRow row; int reads, roleWrites, relationWrites, assignmentWrites, revocationWrites;
        final List<String> capabilities = new ArrayList<>(List.of("RESOURCE_CREATE"));
        final List<String> bundleIds = new ArrayList<>(List.of("synthetic-bundle"));
        final List<String> actions = new ArrayList<>(List.of("USE", "VIEW"));
        final Map<String,RoleAssignmentRow> assignments = new LinkedHashMap<>();
    }
    private static final class AuditState {
        final Map<String,AuditRow> audits = new LinkedHashMap<>();
        AuditHeadRow head;
    }

    private static <T extends Throwable> T expect(Class<T> type, Runnable action) {
        checks++;
        try { action.run(); }
        catch (Throwable error) {
            if (type.isInstance(error)) { passed++; return type.cast(error); }
            throw new AssertionError("期望 " + type.getSimpleName() + "，实际 " + error, error);
        }
        throw new AssertionError("期望抛出 " + type.getSimpleName());
    }
    private static Throwable thrown(Runnable action) {
        checks++;
        try { action.run(); }
        catch (Throwable error) { passed++; return error; }
        return null;
    }
    private static void equal(Object expected, Object actual, String message) {
        checks++; if (!Objects.equals(expected, actual)) throw new AssertionError(message + ": expected=" + expected + " actual=" + actual); passed++;
    }
    private static void check(boolean condition, String message) { equal(true, condition, message); }
}
