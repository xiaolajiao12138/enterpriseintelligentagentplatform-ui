package com.shenzhenenergy.newplatform.identity;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.shenzhenenergy.newplatform.assets.*;
import com.shenzhenenergy.newplatform.core.*;
import com.shenzhenenergy.newplatform.operations.AuditChainService;
import com.shenzhenenergy.newplatform.operations.OperationAuditService;
import com.shenzhenenergy.newplatform.persistence.access.*;
import com.shenzhenenergy.newplatform.persistence.assets.AssetData;
import com.shenzhenenergy.newplatform.persistence.identity.*;
import com.shenzhenenergy.newplatform.persistence.operations.*;
import com.shenzhenenergy.newplatform.persistence.role.*;
import com.shenzhenenergy.newplatform.persistence.shared.*;
import com.shenzhenenergy.newplatform.runtime.UsageService;
import java.lang.reflect.*;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.Statement;
import java.sql.Types;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;
import org.apache.ibatis.builder.xml.XMLMapperBuilder;
import org.apache.ibatis.executor.resultset.DefaultResultSetHandler;
import org.apache.ibatis.mapping.MappedStatement;
import org.apache.ibatis.session.Configuration;
import org.apache.ibatis.session.RowBounds;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.*;
import org.springframework.web.bind.annotation.PostMapping;

/** 合成组织、真实服务和Data、可回滚Mapper替身；不连接数据库或用户中心。 */
public final class OrganizationBatchProbe {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String A = "synthetic-org-a", B = "synthetic-org-b", CHILD = "synthetic-child";
    private static final Actor ADMIN = actor(true, List.of("AUTHORIZATION_ASSIGN"));
    private static final Actor ALLOCATOR = actor(false, List.of("AUTHORIZATION_ASSIGN"));
    private static int checks;
    private static final List<String> failures = new ArrayList<>();

    public static void main(String[] args) {
        scenario("批量路由保留旧单条路由", OrganizationBatchProbe::routes);
        for (boolean role : List.of(true, false)) {
            String kind = role ? "角色" : "资源包";
            scenario(kind + "两个组织成功、顺序、SELF与SUBTREE", () -> success(role));
            scenario(kind + "批量非法输入全部拒绝", () -> invalidInput(role));
            scenario(kind + "第二组织无效整批失败", () -> invalidOrganization(role));
            scenario(kind + "持久化第二条失败回滚且无成功审计", () -> writeFailure(role, false));
            scenario(kind + "提交失败回滚且无成功审计", () -> writeFailure(role, true));
            scenario(kind + "第二条审计失败回滚整批关系与链头", () -> auditFailure(role, false));
            scenario(kind + "摘要链头失败回滚整批关系与审计", () -> auditFailure(role, true));
            scenario(kind + "单条ORG与USER兼容", () -> singles(role));
            scenario(kind + "缺少平台资格不写入", () -> deniedActor(role));
        }
        scenario("角色第二组织已分配导致全批回滚", OrganizationBatchProbe::duplicateRole);
        scenario("资源包第二组织越权整批失败", OrganizationBatchProbe::deniedOrganization);
        scenario("资源包逐资源动作转授复核", OrganizationBatchProbe::deniedResource);
        scenario("空角色仍需管理员且不扩展组织", OrganizationBatchProbe::emptyRole);
        scenario("资源包追加来源互不合并", OrganizationBatchProbe::independentSources);
        scenario("角色分配名称投影与缺名回退不增查询", OrganizationBatchProbe::assignmentSubjectNames);
        scenario("角色分配列表与单条SQL仅关联当前主体", OrganizationBatchProbe::assignmentNameSql);
        scenario("角色分配名称真实MyBatis结果映射", OrganizationBatchProbe::assignmentNameMapping);
        if (!failures.isEmpty()) {
            System.out.println("ORGANIZATION_BATCH_FAILED checks=" + checks + " failed_cases=" + failures.size());
            throw new AssertionError(String.join("; ", failures));
        }
        System.out.println("ORGANIZATION_BATCH_PASSED checks=" + checks
                + " database=IN_MEMORY upstream=NOT_CALLED business_server=NOT_STARTED");
    }

    private static void success(boolean role) {
        for (String scope : List.of("SELF", "SUBTREE")) {
            Fixture f = new Fixture();
            Map<String,Object> result = f.batch(role, body(role, List.of(B, A), scope), ADMIN);
            var items = items(result);
            equal(2, result.get("count"), "返回两条记录");
            equal(List.of(B, A), items.stream().map(row -> row.get("subjectId")).toList(), "保持输入组织顺序");
            equal(List.of(scope, scope), items.stream().map(row -> row.get("orgScope")).toList(), "显式保留组织范围");
            equal(2, f.size(role), "仅为所选组织新增两条，不展开下级");
            equal(1, new HashSet<>(f.memory.writeTransactions).size(), "两条记录共享同一主事务");
            equal(1, f.memory.commits, "主事务仅提交一次");
            equal(2, f.memory.audits.size(), "整批成功审计随主事务提交");
            equal(2, f.memory.auditBeforeCommit, "成功审计必须在主事务内追加");
            equal(1, f.memory.bundleSnapshotReads, "整批复用一次包成员快照");
            var operation = Values.object(f.support.object(f.memory.audits.values().iterator().next().details), "operation");
            equal("合成操作者", operation.get("actorName"), "保存实际操作者名称");
            var assignment = Values.object(operation, "assignment");
            equal(role ? "PLATFORM_ROLE" : "DIRECT_BUNDLE", assignment.get("source"), "保存授权来源");
            equal(items.getFirst().get("id"), assignment.get("relationshipId"), "保存本次关系ID");
            equal(B, Values.object(assignment, "subject").get("name"), "保存事务内组织名称");
            equal(0, f.userLookups, "组织批量不触发人员上游入口");
        }
    }

    private static void invalidInput(boolean role) {
        var invalid = new ArrayList<Map<String,Object>>();
        invalid.add(body(role, List.of(), "SELF"));
        invalid.add(body(role, List.of(A, A), "SELF"));
        invalid.add(body(role, java.util.stream.IntStream.range(0, 101).mapToObj(i -> "org-" + i).toList(), "SELF"));
        invalid.add(body(role, List.of(" "), "SELF"));
        invalid.add(body(role, List.of("x".repeat(241)), "SELF"));
        invalid.add(body(role, List.of(123), "SELF"));
        invalid.add(body(role, Arrays.asList(A, null), "SELF"));
        invalid.add(fields(body(role, List.of(A), "SELF"), "subjectIds", A));
        invalid.add(fields(body(role, List.of(A), "SELF"), "subjectIds", null));
        invalid.add(fields(body(role, List.of(A), "SELF"), "subjectType", "USER"));
        invalid.add(fields(body(role, List.of(A), "SELF"), "subjectId", A));
        invalid.add(fields(body(role, List.of(A), "SELF"), "subjectId", null));
        invalid.add(body(role, List.of(A), "ALL"));
        invalid.add(fields(body(role, List.of(A), "SELF"), "orgScope", null));
        if (role) invalid.add(fields(body(true, List.of(A), "SELF"), "actions", List.of("USE")));
        else {
            invalid.add(fields(body(false, List.of(A), "SELF"), "actions", List.of()));
            invalid.add(fields(body(false, List.of(A), "SELF"), "actions", List.of("DELETE")));
            invalid.add(fields(body(false, List.of(A), "SELF"), "actions", "USE"));
            invalid.add(fields(body(false, List.of(A), "SELF"), "actions", List.of(1)));
        }
        for (var body : invalid) {
            Fixture f = new Fixture();
            rejects(400, "VALIDATION_FAILED", () -> f.batch(role, body, ADMIN), "非法批量参数");
            equal(0, f.size(role), "非法参数不写入");
            equal(0, f.memory.audits.size(), "非法参数无成功审计");
            equal(0, f.userLookups, "非法USER批量不查上游");
        }
        Fixture boundary = new Fixture();
        List<String> ids = java.util.stream.IntStream.range(0, 100).mapToObj(i -> "synthetic-" + i).toList();
        ids.forEach(id -> boundary.organization(id, null));
        equal(100, boundary.batch(role, body(role, ids, "SELF"), ADMIN).get("count"), "100个组织上限可用");
        Fixture longId = new Fixture();
        longId.organization("x".repeat(240), null);
        equal(1, longId.batch(role, body(role, List.of("x".repeat(240)), "SELF"), ADMIN).get("count"), "240字符组织标识可用");
    }

    private static void invalidOrganization(boolean role) {
        for (String mode : List.of("missing", "disabled", "absent", "unsynced", "deleted")) {
            Fixture f = new Fixture();
            var org = f.memory.organizations.get(B);
            switch (mode) {
                case "missing" -> f.memory.organizations.remove(B);
                case "disabled" -> org.enabled = false;
                case "absent" -> org.directoryPresent = false;
                case "unsynced" -> org.syncedAt = null;
                case "deleted" -> org.statusCd = "DELETED";
            }
            rejects(404, "NOT_FOUND", () -> f.batch(role, body(role, List.of(A, B), "SELF"), ADMIN), mode);
            equal(0, f.size(role), "第二组织无效零新增 " + mode);
            equal(0, f.memory.audits.size(), "第二组织无效无成功审计 " + mode);
        }
    }

    private static void writeFailure(boolean role, boolean commit) {
        Fixture f = new Fixture();
        f.memory.failSecondWrite = !commit;
        f.memory.failCommit = commit;
        rejects(409, "SYNTHETIC_WRITE_FAILURE", () -> f.batch(role, body(role, List.of(A, B), "SELF"), ADMIN), "注入写入/提交失败");
        equal(0, f.size(role), "失败回滚整个主事务");
        equal(0, f.memory.actions.size(), "失败回滚包授权动作关系");
        equal(1, f.memory.rollbacks, "主事务真实执行一次回滚");
        equal(0, f.memory.audits.size(), "回滚后不产生成功审计");
    }

    private static void duplicateRole() {
        Fixture f = new Fixture();
        f.single(true, fields(Map.of(), "roleId", "role", "subjectType", "ORG", "subjectId", B, "orgScope", "SELF"));
        int auditCount = f.memory.audits.size();
        rejects(409, "ROLE_ALREADY_ASSIGNED", () -> f.batch(true, body(true, List.of(A, B), "SELF"), ADMIN), "第二组织角色已存在");
        equal(List.of(B), f.memory.assignments.values().stream().map(row -> row.subjectOrgId).toList(), "回滚第一组织新分配并保留旧分配");
        equal(auditCount, f.memory.audits.size(), "重复角色失败不留下第一组织成功审计");
    }

    private static void auditFailure(boolean role, boolean head) {
        Fixture f = new Fixture();
        f.memory.failSecondAudit = !head;
        f.memory.failHead = head;
        rejects(503, "OPERATION_AUDIT_WRITE_FAILED", () -> f.batch(role, body(role, List.of(A, B), "SELF"), ADMIN), "审计注入失败");
        equal(0, f.size(role), "审计失败回滚整批分配");
        equal(0, f.memory.actions.size(), "审计失败回滚动作关系");
        equal(0, f.memory.audits.size(), "审计失败无残留成功事件");
        equal(null, f.memory.head, "审计失败不推进链头");
        equal(1, f.memory.rollbacks, "审计失败仅回滚一次主事务");
    }

    private static void deniedOrganization() {
        Fixture f = new Fixture();
        f.memory.organizations.get(B).parentId = null;
        rejects(403, "PERMISSION_DENIED", () -> f.batch(false, body(false, List.of(A, B), "SUBTREE"), ALLOCATOR), "第二组织超出管理范围");
        equal(0, f.size(false), "越权整批零新增");
        equal(0, f.memory.audits.size(), "越权无成功审计");
    }

    private static void deniedResource() {
        Fixture f = new Fixture();
        f.members.add("synthetic-resource-2");
        f.deniedAction = "synthetic-resource-2:VIEW";
        rejects(403, "PERMISSION_DENIED", () -> f.batch(false, body(false, List.of(A, B), "SELF"), ALLOCATOR), "第二资源缺少转授动作");
        equal(0, f.size(false), "包内每个资源都需转授权限");
    }

    private static void deniedActor(boolean role) {
        Fixture f = new Fixture();
        rejects(403, "PERMISSION_DENIED", () -> f.batch(role, body(role, List.of(A, B), "SELF"), actor(false, List.of())), "无资格主体");
        equal(0, f.size(role), "无资格零写入");
    }

    private static void emptyRole() {
        Fixture f = new Fixture();
        f.roleHasBundle = false;
        equal(2, f.batch(true, body(true, List.of(A, B), "SUBTREE"), ADMIN).get("count"), "空角色也允许按所选组织分配");
        equal(List.of(A, B), f.memory.assignments.values().stream().map(row -> row.subjectOrgId).toList(), "角色不展开成员或继承其他主体");
    }

    private static void independentSources() {
        Fixture f = new Fixture();
        var old = f.single(false, fields(Map.of(), "bundleId", "bundle", "subjectType", "ORG", "subjectId", A, "actions", List.of("USE"), "orgScope", "SELF"));
        f.batch(false, body(false, List.of(A, B), "SUBTREE"), ADMIN);
        equal(3, f.memory.grants.size(), "旧grant与新批次独立保留");
        equal("SELF", f.memory.grants.get(old.get("id")).orgScope, "旧授权范围未被覆盖");
        equal(List.of("USE"), f.memory.actions.get(old.get("id")).stream().map(row -> row.actionCode).toList(), "旧动作未合并");
    }

    private static void singles(boolean role) {
        Fixture f = new Fixture();
        var org = f.single(role, fields(Map.of(), role ? "roleId" : "bundleId", role ? "role" : "bundle", "subjectType", "ORG", "subjectId", A, "orgScope", "SUBTREE", "actions", List.of("USE")));
        equal("SUBTREE", org.get("orgScope"), "旧单组织接口保留SUBTREE");
        var user = f.single(role, fields(Map.of(), role ? "roleId" : "bundleId", role ? "role" : "bundle", "subjectType", "USER", "subjectId", "star", "orgScope", "SUBTREE", "actions", List.of("USE")));
        equal("SELF", user.get("orgScope"), "旧单人员接口仍强制SELF");
        equal(1, f.userLookups, "旧单人员仍走既有可用性边界");
    }

    private static void assignmentSubjectNames() throws Exception {
        Fixture f = new Fixture();
        Map<String,Object> created = f.single(true, fields(Map.of(), "roleId", "role", "subjectType", "ORG", "subjectId", A, "orgScope", "SELF"));
        equal(A, created.get("subjectName"), "新增分配直接回退组织ID，无名称查询");
        RoleAssignmentRow org = f.memory.assignments.get(created.get("id"));
        Field subjectName = RoleAssignmentRow.class.getField("subjectName");
        subjectName.set(org, "合成组织显示名称");
        RoleAssignmentRow user = new RoleAssignmentRow();
        f.support.initialize(user); user.id = "synthetic-user-assignment"; user.roleId = "role"; user.subjectType = "USER"; user.subjectUserId = "synthetic-user";
        subjectName.set(user, "合成人员显示名称"); f.memory.assignments.put(user.id, user);
        int directoryReads = f.memory.directoryReads;
        var listed = f.roles.assignments(null, null, null);
        equal(List.of("合成组织显示名称", "合成人员显示名称"), listed.stream().map(row -> row.get("subjectName")).toList(), "列表投影保留组织和人员名称");
        equal("合成组织显示名称", subjectName.get(f.roles.assignment(org.id)), "单条读取保留组织名称");
        equal(directoryReads, f.memory.directoryReads, "列表与单条名称不逐项查询身份目录");
        equal(1, f.memory.assignmentsReads, "分配列表只执行一次Mapper查询");
        equal(1, f.memory.assignmentReads, "分配详情只执行一次Mapper查询");
        for (String name : Arrays.asList(null, "", "  ")) {
            subjectName.set(org, name); subjectName.set(user, name);
            var fallback = f.roles.assignments(null, null, null);
            equal(List.of(A, "synthetic-user"), fallback.stream().map(row -> row.get("subjectName")).toList(), "空或缺失名称回退各自主体ID");
        }
        equal(0, f.userLookups, "分配名称完全不调用人员上游入口");
    }

    private static Configuration roleMapperConfiguration() throws Exception {
        Configuration config = new Configuration(); config.setMapUnderscoreToCamelCase(true);
        Path path = Path.of("server/src/main/resources/mapper/role/RoleMapper.xml");
        try (var input = Files.newInputStream(path)) {
            new XMLMapperBuilder(input, config, path.toString(), config.getSqlFragments()).parse();
        }
        return config;
    }

    private static void assignmentNameSql() throws Exception {
        Configuration config = roleMapperConfiguration();
        for (String statement : List.of("assignments", "assignment")) {
            Map<String,Object> parameters = fields(Map.of(), "id", "probe", "roleId", "role", "subjectType", "ORG", "subjectId", A);
            var bound = config.getMappedStatement(RoleMapper.class.getName() + "." + statement).getBoundSql(parameters);
            String sql = bound.getSql().replaceAll("\\s+", " ").toLowerCase(Locale.ROOT).replace("newplatform.", "");
            check(sql.contains("left join iam_user u on") && sql.contains("left join iam_org o on"), statement + "两类主体均LEFT JOIN，不丢孤立或停用分配");
            check(sql.contains("u.id=g.subject_user_id") && sql.contains("o.id=g.subject_org_id"), statement + "只按当前分配主体主键关联");
            check(sql.contains("g.subject_type='user'") && sql.contains("g.subject_type='org'"), statement + "各类主体分别匹配，避免跨类型借名");
            check(sql.contains("u.profile_synced_at is not null") && sql.contains("o.synced_at is not null"), statement + "仅使用真实同步过的本地名称");
            check(sql.contains("u.display_name") && sql.contains("o.name") && sql.contains("as subjectname"), statement + "返回约定姓名列及subjectName别名");
            check(sql.contains("coalesce(nullif(btrim(case when") && sql.contains("coalesce(g.subject_user_id,g.subject_org_id)) as subjectname"), statement + "SQL中的缺失或空白名称同样回退主体ID");
            String where = sql.substring(sql.indexOf(" where "));
            check(!where.contains("u.") && !where.contains("o."), statement + "WHERE不按身份状态或是否存在过滤分配");
            check(!sql.contains("with recursive") && !sql.contains("from iam_org") && !sql.contains("from iam_user"), statement + "不加载或展开整个目录");
            equal(RoleAssignmentRow.class, config.getMappedStatement(RoleMapper.class.getName() + "." + statement).getResultMaps().getFirst().getType(), statement + "仍映射原分配行类型");
        }
    }

    private static void assignmentNameMapping() throws Exception {
        Configuration config = roleMapperConfiguration();
        for (String statement : List.of("assignments", "assignment")) {
            for (String type : List.of("ORG", "USER")) {
                String id = "ORG".equals(type) ? A : "synthetic-user";
                Map<String,Object> columns = fields(Map.of(), "id", "synthetic-assignment", "subject_type", type,
                        "subject_user_id", "USER".equals(type) ? id : null, "subject_org_id", "ORG".equals(type) ? id : null,
                        "subjectname", "合成映射名称", "status_cd", "VALID");
                MappedStatement mapped = config.getMappedStatement(RoleMapper.class.getName() + "." + statement);
                var handler = new DefaultResultSetHandler(null, mapped, null, null, mapped.getBoundSql(Map.of("id", "probe")), RowBounds.DEFAULT);
                RoleAssignmentRow row = (RoleAssignmentRow) handler.handleResultSets(singleRowStatement(columns)).getFirst();
                equal("合成映射名称", RoleAssignmentRow.class.getField("subjectName").get(row), statement + "真实结果处理器映射subjectName");
                equal(id, "ORG".equals(type) ? row.subjectOrgId : row.subjectUserId, statement + "原主体ID映射保持兼容");
            }
        }
    }

    /** 仅模拟JDBC单行结果集，让MyBatis真实结果处理器核对列名与Java属性；不执行SQL。 */
    private static Statement singleRowStatement(Map<String,Object> values) {
        var columns = new ArrayList<>(values.keySet());
        ResultSetMetaData metadata = (ResultSetMetaData) Proxy.newProxyInstance(ResultSetMetaData.class.getClassLoader(), new Class<?>[]{ResultSetMetaData.class}, (proxy, method, args) -> switch (method.getName()) {
            case "getColumnCount" -> columns.size();
            case "getColumnName", "getColumnLabel" -> columns.get((Integer) args[0] - 1);
            case "getColumnType" -> Types.VARCHAR;
            case "getColumnClassName" -> String.class.getName();
            default -> throw new AssertionError("未知结果集元数据方法 " + method.getName());
        });
        int[] cursor = {0}; boolean[] wasNull = {false};
        ResultSet resultSet = (ResultSet) Proxy.newProxyInstance(ResultSet.class.getClassLoader(), new Class<?>[]{ResultSet.class}, (proxy, method, args) -> switch (method.getName()) {
            case "getMetaData" -> metadata;
            case "next" -> cursor[0]++ == 0;
            case "getType" -> ResultSet.TYPE_FORWARD_ONLY;
            case "isClosed" -> false;
            case "close" -> null;
            case "wasNull" -> wasNull[0];
            case "getString", "getObject" -> { Object value = values.get(args[0] instanceof Integer index ? columns.get(index - 1) : args[0]); wasNull[0] = value == null; yield value; }
            default -> throw new AssertionError("未知结果集方法 " + method.getName());
        });
        DatabaseMetaData database = (DatabaseMetaData) Proxy.newProxyInstance(DatabaseMetaData.class.getClassLoader(), new Class<?>[]{DatabaseMetaData.class}, (proxy, method, args) -> {
            if (method.getName().equals("supportsMultipleResultSets")) return false;
            throw new AssertionError("未知数据库元数据方法 " + method.getName());
        });
        Connection connection = (Connection) Proxy.newProxyInstance(Connection.class.getClassLoader(), new Class<?>[]{Connection.class}, (proxy, method, args) -> {
            if (method.getName().equals("getMetaData")) return database;
            throw new AssertionError("未知连接方法 " + method.getName());
        });
        return (Statement) Proxy.newProxyInstance(Statement.class.getClassLoader(), new Class<?>[]{Statement.class}, (proxy, method, args) -> switch (method.getName()) {
            case "getResultSet" -> resultSet;
            case "getConnection" -> connection;
            case "getMoreResults" -> false;
            case "getUpdateCount" -> -1;
            case "close" -> null;
            default -> throw new AssertionError("未知Statement方法 " + method.getName());
        });
    }

    private static void routes() throws Exception {
        route(RoleController.class, "/role-assignments");
        route(RoleController.class, "/role-assignments/batch");
        route(ResourceBundleController.class, "/resource-bundle-grants");
        route(ResourceBundleController.class, "/resource-bundle-grants/batch");
    }
    private static void route(Class<?> controller, String path) {
        check(Arrays.stream(controller.getDeclaredMethods()).map(m -> m.getAnnotation(PostMapping.class)).filter(Objects::nonNull)
                .anyMatch(annotation -> Arrays.asList(annotation.value()).contains(path)), "POST路由存在 " + path);
    }
    private static Actor actor(boolean admin, List<String> capabilities) {
        return new Actor("star", "合成操作者", List.of("synthetic-root"), List.of(), capabilities, admin, Map.of(), "", "probe");
    }
    private static Map<String,Object> body(boolean role, Object subjects, String scope) {
        Map<String,Object> body = fields(Map.of(), role ? "roleId" : "bundleId", role ? "role" : "bundle", "subjectType", "ORG", "subjectIds", subjects, "orgScope", scope);
        if (!role) body.put("actions", List.of("USE", "VIEW"));
        return body;
    }
    private static Map<String,Object> fields(Map<String,Object> original, Object... values) {
        var result = new LinkedHashMap<>(original);
        for (int i = 0; i < values.length; i += 2) result.put((String) values[i], values[i + 1]);
        return result;
    }
    @SuppressWarnings("unchecked") private static List<Map<String,Object>> items(Map<String,Object> result) { return (List<Map<String,Object>>) result.get("items"); }
    private static void check(boolean okay, String label) { checks++; if (!okay) throw new AssertionError(label); }
    private static void equal(Object expected, Object actual, String label) { check(Objects.equals(expected, actual), label + " expected=" + expected + " actual=" + actual); }
    private static void rejects(int status, String code, Runnable work, String label) {
        try { work.run(); } catch (ApiException error) { equal(status, error.status(), label + " HTTP状态"); equal(code, error.code(), label + " 错误码"); return; }
        throw new AssertionError(label + " 未拒绝");
    }
    private interface Checked { void run() throws Exception; }
    private static void scenario(String label, Checked work) {
        try { work.run(); System.out.println("PASS " + label); }
        catch (Throwable error) { failures.add(label + ": " + error); System.out.println("FAIL " + label + ": " + error); }
    }

    private static final class Fixture {
        final Memory memory = new Memory();
        final MemoryTransactions transactions = new MemoryTransactions(memory, false);
        final PersistenceSupport support = new PersistenceSupport(JSON, memory.mapper(TransactionMapper.class), new TransactionTemplate(transactions));
        final IdentityData identity = new IdentityData(memory.mapper(IdentityMapper.class), support);
        final RoleData roles = new RoleData(memory.mapper(RoleMapper.class), support);
        final AccessData accessData = new AccessData(memory.mapper(AccessMapper.class), support);
        final List<String> members = new ArrayList<>(List.of("synthetic-resource-1"));
        int userLookups;
        boolean roleHasBundle = true;
        String deniedAction;
        final IdentityService identities = new IdentityService(null, null, null, null, "disabled", "") {
            @Override public Actor current(Actor actor) { return actor; }
        };
        final AssetData assets = new AssetData(null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null) {
            @Override public Optional<RecordDocument> findResource(String id) { return Optional.of(getResource(id)); }
            @Override public RecordDocument getResource(String id) { return new RecordDocument("resource", id, "synthetic-owner", id, Map.of("name", id, "publishedVersion", 0), 1, "", ""); }
        };
        final AccessService access = new AccessService(accessData, assets, null, identities) {
            // 仅资源动作查询为夹具，组织转授与逐资源动作检查仍执行真实requireTransfer。
            @Override public boolean can(Actor actor, String resource, String action) { return !Objects.equals(deniedAction, resource + ":" + action); }
        };
        final UserHubService users = new UserHubService(identity, null, null) {
            @Override public void requireAvailableUser(String id) { userLookups++; if (!"star".equals(id)) throw new AssertionError("不允许HTTP"); }
        };
        final PersistenceSupport auditSupport = support;
        final OperationsData operations = new OperationsData(memory.mapper(OperationsMapper.class), auditSupport);
        final UsageService usage = new UsageService(null, identities, new AuditChainService(operations, auditSupport, new MemoryTransactions(memory, true)), operations, assets);
        final BundleMenuData menus = new BundleMenuData(memory.mapper(BundleMenuMapper.class), support);
        final AuthorizationAuditSnapshots snapshots = new AuthorizationAuditSnapshots(accessData);
        final OperationAuditService audit = new OperationAuditService(new AuditChainService(operations, support, transactions), support);
        final RoleService roleService = new RoleService(roles, accessData, menus, identity, users, access, audit, snapshots);
        final ResourceBundleService bundleService = new ResourceBundleService(accessData, assets, identity, users, null, access, audit, menus, null, null, snapshots);
        Fixture() {
            memory.fixture = this;
            organization("synthetic-root", null); organization(A, "synthetic-root"); organization(B, "synthetic-root"); organization(CHILD, A);
            var role = new RoleRow(); support.initialize(role); role.id = "role"; role.name = "合成角色"; role.code = "PROBE"; role.enabled = true; memory.role = role;
            var bundle = new ResourceBundleRow(); support.initialize(bundle); bundle.id = "bundle"; bundle.createdBy = "star"; bundle.name = "合成资源包"; memory.bundle = bundle;
            var star = new UserRow(); support.initialize(star); star.id = "star"; star.enabled = true; star.profileSyncedAt = Timestamp.from(Instant.now()); memory.star = star;
        }
        void organization(String id, String parent) { var row = new OrganizationRow(); support.initialize(row); row.id = id; row.name = id; row.parentId = parent; row.enabled = true; row.directoryPresent = true; row.syncedAt = Timestamp.from(Instant.now()); memory.organizations.put(id, row); }
        int size(boolean role) { return role ? memory.assignments.size() : memory.grants.size(); }
        @SuppressWarnings("unchecked") Map<String,Object> batch(boolean role, Map<String,Object> body, Actor actor) {
            Object service = role ? roleService : bundleService;
            try { return (Map<String,Object>) service.getClass().getMethod(role ? "assignBatch" : "grantBatch", Actor.class, Map.class).invoke(service, actor, body); }
            catch (NoSuchMethodException error) { throw new AssertionError("缺少组织批量授权方法", error); }
            catch (InvocationTargetException error) { if (error.getCause() instanceof RuntimeException cause) throw cause; if (error.getCause() instanceof Error cause) throw cause; throw new AssertionError(error.getCause()); }
            catch (IllegalAccessException error) { throw new AssertionError(error); }
        }
        Map<String,Object> single(boolean role, Map<String,Object> body) { return role ? roleService.assign(ADMIN, body) : bundleService.grant(ADMIN, body); }
    }

    private static final class Memory {
        Fixture fixture;
        RoleRow role; ResourceBundleRow bundle; UserRow star;
        Map<String,OrganizationRow> organizations = new LinkedHashMap<>();
        Map<String,RoleAssignmentRow> assignments = new LinkedHashMap<>();
        Map<String,BundleGrantRow> grants = new LinkedHashMap<>();
        Map<String,List<BundleGrantActionRow>> actions = new LinkedHashMap<>();
        Map<String,AuditRow> audits = new LinkedHashMap<>();
        Map<String,List<AuditOrgRow>> auditOrgs = new LinkedHashMap<>();
        AuditHeadRow head;
        boolean inTransaction, failSecondWrite, failCommit, failSecondAudit, failHead;
        int commits, rollbacks, transactionId, auditBeforeCommit, directoryReads, assignmentsReads, assignmentReads, bundleSnapshotReads;
        List<Integer> writeTransactions = new ArrayList<>();
        @SuppressWarnings("unchecked") <T> T mapper(Class<T> type) {
            return (T) Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, (proxy, method, args) -> switch (type.getSimpleName() + "." + method.getName()) {
                case "TransactionMapper.lock" -> null;
                case "IdentityMapper.findOrganization" -> { directoryReads++; yield organizations.get(args[0]); }
                case "IdentityMapper.findUser" -> { directoryReads++; yield star; }
                case "IdentityMapper.userOrganizationIds", "IdentityMapper.userRoles" -> List.of();
                case "RoleMapper.find" -> "role".equals(args[0]) ? role : null;
                case "RoleMapper.capabilities" -> List.of();
                case "RoleMapper.bundles" -> fixture.roleHasBundle ? List.of(Map.of("bundleId", "bundle", "bundleName", "合成资源包")) : List.of();
                case "RoleMapper.actions" -> List.of("USE", "VIEW");
                case "RoleMapper.assigned" -> { var candidate = (RoleAssignmentRow) args[0]; yield assignments.values().stream().anyMatch(row -> Objects.equals(row.roleId, candidate.roleId) && Objects.equals(row.subjectType, candidate.subjectType) && Objects.equals(row.subjectOrgId, candidate.subjectOrgId) && Objects.equals(row.subjectUserId, candidate.subjectUserId) && Objects.equals(row.orgScope, candidate.orgScope)); }
                case "RoleMapper.assign" -> { beforeWrite(); var row = (RoleAssignmentRow) args[0]; assignments.put(row.id, row); yield 1; }
                case "RoleMapper.assignments" -> { assignmentsReads++; yield assignments.values().stream().filter(row -> args[0] == null || args[0].equals(row.roleId)).filter(row -> args[1] == null || args[1].equals(row.subjectType)).filter(row -> args[2] == null || args[2].equals("USER".equals(row.subjectType) ? row.subjectUserId : row.subjectOrgId)).toList(); }
                case "RoleMapper.assignment" -> { assignmentReads++; yield assignments.get(args[0]); }
                case "AccessMapper.findResourceBundle" -> "bundle".equals(args[0]) ? bundle : null;
                case "AccessMapper.listBundleItems" -> fixture.members.stream().map(id -> { var row = new BundleItemRow(); row.resourceId = id; return row; }).toList();
                case "AccessMapper.activeBundleResourceIds" -> List.copyOf(fixture.members);
                case "AccessMapper.auditBundleResources" -> { bundleSnapshotReads++; var rows = new ArrayList<BundleAuditResourceRow>(); var metadata = new BundleAuditResourceRow(); metadata.bundleId = bundle.id; metadata.bundleName = bundle.name; metadata.bundleVersion = bundle.version; metadata.memberKind = "BUNDLE"; rows.add(metadata); fixture.members.forEach(id -> { var row = new BundleAuditResourceRow(); row.bundleId = "bundle"; row.memberKind = "RESOURCE"; row.id = id; row.type = "TOOL"; row.name = id; row.active = true; rows.add(row); }); yield rows; }
                case "BundleMenuMapper.forBundles" -> List.of();
                case "AccessMapper.cleanedBundleResources" -> List.of();
                case "AccessMapper.hasBundleMenus" -> false;
                case "AccessMapper.findBundleGrant" -> grants.get(args[0]);
                case "AccessMapper.insertBundleGrant" -> { beforeWrite(); var row = (BundleGrantRow) args[0]; grants.put(row.id, row); yield 1; }
                case "AccessMapper.clearBundleGrantActions" -> { actions.put((String) args[0], new ArrayList<>()); yield 0; }
                case "AccessMapper.restoreBundleGrantAction" -> 0;
                case "AccessMapper.insertBundleGrantAction" -> { var row = (BundleGrantActionRow) args[0]; actions.get(row.grantId).add(row); yield 1; }
                case "AccessMapper.listBundleGrantActions" -> actions.getOrDefault(args[0], List.of());
                case "AccessMapper.isDescendant" -> descendant((String) args[0], (String) args[1]);
                case "OperationsMapper.findAudit" -> audits.get(args[0]);
                case "OperationsMapper.insertAudit" -> { if (inTransaction) auditBeforeCommit++; if (failSecondAudit && audits.size() == 1) throw new IllegalStateException("合成第二条审计失败"); var row = (AuditRow) args[0]; audits.put(row.id, row); yield 1; }
                case "OperationsMapper.auditOrganizations" -> auditOrgs.getOrDefault(args[0], List.of());
                case "OperationsMapper.insertAuditOrganization" -> { var row = (AuditOrgRow) args[0]; auditOrgs.computeIfAbsent(row.auditId, key -> new ArrayList<>()).add(row); yield 1; }
                case "OperationsMapper.findAuditHead" -> head;
                case "OperationsMapper.chainedAuditCount" -> (long) audits.size();
                case "OperationsMapper.insertAuditHead", "OperationsMapper.updateAuditHead" -> { if (failHead) throw new IllegalStateException("合成链头失败"); head = (AuditHeadRow) args[0]; yield 1; }
                default -> throw new AssertionError("未实现Mapper调用 " + type.getSimpleName() + "." + method.getName());
            });
        }
        void beforeWrite() { if (!inTransaction) throw new AssertionError("授权写入未处于事务中"); writeTransactions.add(transactionId); if (failSecondWrite && writeTransactions.size() == 2) throw new ApiException(409, "SYNTHETIC_WRITE_FAILURE", "合成写入失败"); }
        boolean descendant(String org, String ancestor) { for (int i = 0; org != null && i < 200; i++) { if (org.equals(ancestor)) return true; var row = organizations.get(org); org = row == null ? null : row.parentId; } return false; }
    }

    /** 主事务快照覆盖授权、动作、审计及链头，验证整批共同提交与回滚。 */
    private static final class MemoryTransactions extends AbstractPlatformTransactionManager {
        final Memory memory; final boolean audit; Tx current;
        MemoryTransactions(Memory memory, boolean audit) { this.memory = memory; this.audit = audit; setRollbackOnCommitFailure(true); }
        private static final class Tx implements SmartTransactionObject {
            boolean active, rollbackOnly;
            Map<String,RoleAssignmentRow> assignments; Map<String,BundleGrantRow> grants; Map<String,List<BundleGrantActionRow>> actions;
            Map<String,AuditRow> audits; Map<String,List<AuditOrgRow>> auditOrgs; AuditHeadRow head;
            public boolean isRollbackOnly() { return rollbackOnly; } public void flush() { }
        }
        protected Object doGetTransaction() { return current == null ? new Tx() : current; }
        protected boolean isExistingTransaction(Object tx) { return ((Tx) tx).active; }
        protected void doBegin(Object tx, TransactionDefinition definition) {
            current = (Tx) tx; current.active = true;
            if (!audit) { current.assignments = new LinkedHashMap<>(memory.assignments); current.grants = new LinkedHashMap<>(memory.grants); current.actions = new LinkedHashMap<>(memory.actions); current.audits = new LinkedHashMap<>(memory.audits); current.auditOrgs = new LinkedHashMap<>(memory.auditOrgs); current.head = memory.head; memory.inTransaction = true; memory.transactionId++; }
        }
        protected void doCommit(DefaultTransactionStatus status) { if (!audit) { if (memory.failCommit) throw new ApiException(409, "SYNTHETIC_WRITE_FAILURE", "合成提交失败"); memory.commits++; } }
        protected void doRollback(DefaultTransactionStatus status) { if (!audit) { var tx = (Tx) status.getTransaction(); memory.assignments = tx.assignments; memory.grants = tx.grants; memory.actions = tx.actions; memory.audits = tx.audits; memory.auditOrgs = tx.auditOrgs; memory.head = tx.head; memory.rollbacks++; } }
        protected void doSetRollbackOnly(DefaultTransactionStatus status) { ((Tx) status.getTransaction()).rollbackOnly = true; }
        protected void doCleanupAfterCompletion(Object tx) { ((Tx) tx).active = false; current = null; if (!audit) memory.inTransaction = false; }
    }
}
