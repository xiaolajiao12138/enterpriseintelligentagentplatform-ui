package com.shenzhenenergy.newplatform.identity;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.shenzhenenergy.newplatform.core.*;
import com.shenzhenenergy.newplatform.persistence.identity.*;
import com.shenzhenenergy.newplatform.persistence.role.*;
import com.shenzhenenergy.newplatform.persistence.shared.*;
import java.lang.reflect.Proxy;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;
import org.reactivestreams.Publisher;
import org.springframework.core.io.buffer.*;
import org.springframework.http.*;
import org.springframework.http.client.reactive.ClientHttpRequest;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.*;
import org.springframework.util.*;
import org.springframework.web.reactive.function.client.*;
import reactor.core.publisher.*;

/** 当前源码的隔离同步回归；合成数据不对应任何真实人员，不连接数据库或用户中心。 */
public final class IdentitySyncProbe {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String USER_A = "a1111111-1111-4111-8111-111111111111";
    private static final String USER_B = "b2222222-2222-4222-8222-222222222222";
    private static final String USER_C = "c3333333-3333-4333-8333-333333333333";
    private static final String CHILD = "01111111-1111-4111-8111-111111111111";
    private static final String ROOT = "f2222222-2222-4222-8222-222222222222";
    private static final String OLD = "d3333333-3333-4333-8333-333333333333";
    private static int checks;
    private static final List<String> failures = new ArrayList<>();

    public static void main(String[] args) {
        scenario("UUID、有效状态、单部门补查与角色隔离", IdentitySyncProbe::newUserAndDependencies);
        scenario("缺失/null/空串与关系时间", IdentitySyncProbe::partialFieldsAndMembership);
        scenario("远端分页与精确查无", IdentitySyncProbe::pagingAndExactMissing);
        scenario("人员全量同步逐页落库并保留缺席人员", IdentitySyncProbe::fullPeopleSync);
        scenario("人员全量同步拒绝跨页重复并保留已提交页", IdentitySyncProbe::invalidFullPeopleSync);
        scenario("人员全量同步跨过缺 ID 记录及整页并准确计数", IdentitySyncProbe::fullPeopleSyncWithMissingIds);
        scenario("整批人员均缺 ID 时返回可定位的错误", IdentitySyncProbe::fullPeopleSyncWithoutIds);
        scenario("全量同步保留已删除人员并继续后续页", IdentitySyncProbe::fullPeopleSyncWithDeletedUser);
        scenario("全量同步跳过已删除部门及其下级人员", IdentitySyncProbe::fullPeopleSyncWithDeletedDepartment);
        scenario("全量同步在缺少部门或祖先时保留其余人员", IdentitySyncProbe::fullPeopleSyncWithUnavailableDepartment);
        scenario("全量同步沿已同步部门补查尚未同步的祖先", IdentitySyncProbe::fullPeopleSyncThroughStoredDepartment);
        scenario("人员全量同步补查 Long 部门及父级", IdentitySyncProbe::numericDepartmentLookup);
        scenario("人员全量同步错误标记字段且不暴露原值", IdentitySyncProbe::invalidUserIdentifierDetails);
        scenario("有效组织子树合并为一次远端分页请求", IdentitySyncProbe::subtreePeopleSearch);
        scenario("未选组织查人使用可信根并集", IdentitySyncProbe::defaultScopedPeopleSearch);
        scenario("空和失效归属不请求全员", IdentitySyncProbe::emptyScopedPeopleSearch);
        scenario("受限人员目录不返回无归属star", IdentitySyncProbe::scopedStarSearch);
        scenario("受限远端页越界或缺部门整体拒绝", IdentitySyncProbe::invalidScopedPage);
        scenario("登录必须先查询真实人员", IdentitySyncProbe::loginLookup);
        scenario("普通身份装配只读取本地", IdentitySyncProbe::localActor);
        scenario("畸形页和失败补查不落半套身份", IdentitySyncProbe::invalidResponses);
        scenario("人员关系写失败整体回滚", IdentitySyncProbe::writeRollback);
        scenario("完整目录标记缺席与状态", IdentitySyncProbe::fullDepartments);
        scenario("完整部门目录兼容原文 Long 标识", IdentitySyncProbe::numericDepartmentDirectory);
        scenario("失败/空/断父/环不清目录", IdentitySyncProbe::invalidDepartments);
        scenario("完整目录写失败回滚", IdentitySyncProbe::directoryRollback);
        scenario("查人不能恢复缺席或停用部门", IdentitySyncProbe::inactiveDepartmentLookup);
        scenario("管理员仅首次引导且撤销不重授", IdentitySyncProbe::bootstrapAdminHistory);
        scenario("模拟登录强制密码且失败不授权或签发会话", IdentitySyncProbe::simulatedLoginPassword);
        scenario("完整模拟登录与摘要会话", IdentitySyncProbe::successfulLogin);
        scenario("SQL静态契约区分运行权限与扩权受众", IdentitySyncProbe::mapperSqlContracts);
        scenario("star本地初始化与所有刷新入口不联网", IdentitySyncProbe::localStarInitialization);
        scenario("star本地登录引导管理员且撤销不恢复", IdentitySyncProbe::localStarLogin);
        scenario("star停用与墓碑保持原状态", IdentitySyncProbe::localStarStatePreservation);
        scenario("star精确搜索遵守分页和无部门边界", IdentitySyncProbe::localStarSearch);
        scenario("上游不能覆盖保留star身份且普通用户不回退", IdentitySyncProbe::localStarReservedUpstream);
        if (!failures.isEmpty()) {
            System.out.println("USERHUB_SYNC_FAILED checks=" + checks + " failed_cases=" + failures.size());
            throw new AssertionError(String.join("; ", failures));
        }
        System.out.println("USERHUB_SYNC_PASSED checks=" + checks
                + " database=IN_MEMORY upstream=IN_MEMORY business_server=NOT_STARTED");
    }

    private static Map<String, Object> syncAllUsers(Fixture f) {
        return f.service.syncAllUsers("synthetic-batch", "synthetic-trace");
    }

    private static void fullPeopleSync() {
        Fixture f = new Fixture();
        f.seedUser(OLD, null);
        f.userPages.put(1, java.util.stream.IntStream.range(0, 100).mapToObj(i -> user("person-" + i)).toList());
        f.userPages.put(2, List.of(user(USER_A)));
        f.total = 101;
        int previousViewReads = Collections.frequency(f.memory.events, "findUser");
        var result = syncAllUsers(f);
        equal(101, ((Number) result.get("count")).intValue(), "返回实际提交人数");
        equal(2, result.get("pages"), "返回已提交页数");
        equal("synthetic-batch", result.get("batchId"), "返回批次标识");
        equal(List.of(Map.of("page", 1, "size", 100), Map.of("page", 2, "size", 100)),
                f.requests.stream().map(Observed::body).toList(), "按上游全员分页契约拉取");
        equal(102, f.memory.users.size(), "全部页落库并保留缺席人员");
        equal(true, f.memory.users.get(OLD).enabled, "全量缺席不自动停用");
        equal(0, f.httpInsideTransaction, "拉取不占用数据写入事务");
        equal(previousViewReads, Collections.frequency(f.memory.events, "findUser"), "全量写入不读取人员权限投影");
    }

    private static void invalidFullPeopleSync() {
        Fixture f = new Fixture();
        f.userPages.put(1, java.util.stream.IntStream.range(0, 100).mapToObj(i -> user("person-" + i)).toList());
        f.userPages.put(2, List.of(user("person-0")));
        f.total = 101;
        rejects(502, () -> syncAllUsers(f), "跨页重复拒绝");
        equal(100, f.memory.users.size(), "失败页不覆盖已提交页");
        f.userPages.put(2, List.of(user(USER_A)));
        syncAllUsers(f);
        equal(101, f.memory.users.size(), "重跑补齐缺失人员，无重复记录");
    }

    private static void fullPeopleSyncWithMissingIds() {
        Fixture f = new Fixture();
        var missingId = fields("userName", "synthetic-missing-id");
        var blankId = fields("userId", " ", "id", null);
        var firstPage = new ArrayList<>(java.util.stream.IntStream.range(0, 98)
                .mapToObj(i -> user("person-" + i)).toList());
        firstPage.add(missingId);
        firstPage.add(blankId);
        f.userPages.put(1, firstPage);
        f.userPages.put(2, Collections.nCopies(100, missingId));
        f.userPages.put(3, List.of(user(USER_A), missingId));
        f.total = 202;
        var result = syncAllUsers(f);
        equal(99, result.get("count"), "只统计成功提交的人员");
        equal(103L, result.get("skippedCount"), "空 ID 与缺失 ID 分开于成功数累计");
        equal(202L, result.get("total"), "总数保留原始上游记录数");
        equal(3, result.get("pages"), "整页缺 ID 后继续扫描到末页");
        equal(List.of(1, 2, 3), f.requests.stream().map(r -> r.body().get("page")).toList(), "按原始分页推进");
        equal(2, f.memory.commits, "整页缺 ID 时无需写入事务");
        equal(99, f.memory.users.size(), "缺 ID 的记录不创建人员或冒用账号");
        check(f.memory.users.containsKey(USER_A), "末页的有效人员正常同步");
    }

    private static void fullPeopleSyncWithoutIds() {
        Fixture f = new Fixture();
        f.users = List.of(fields("userId", null, "id", null));
        try {
            syncAllUsers(f);
            throw new AssertionError("上游有记录但全部缺 ID 必须报错");
        } catch (ApiException error) {
            equal(502, error.status(), "整批缺 ID 返回 502");
            check(error.getMessage().contains("全部记录"), "整批缺 ID 明确返回原因");
        }
        equal(0, f.memory.commits, "全部缺 ID 的批次不产生写入");
        rejects(502, () -> f.service.refreshUser(USER_A), "单人刷新严格要求来源 ID");
    }

    private static void fullPeopleSyncWithDeletedUser() {
        Fixture f = new Fixture();
        f.seedUser(USER_A, null);
        f.memory.users.get(USER_A).statusCd = "DELETED";
        String deletedUserBefore = json(f.memory.users.get(USER_A));
        var firstPage = new ArrayList<>(java.util.stream.IntStream.range(0, 99)
                .mapToObj(i -> user("person-" + i)).toList());
        firstPage.add(user(USER_A));
        f.userPages.put(1, firstPage);
        f.userPages.put(2, List.of(user(USER_B)));
        f.total = 101;
        var result = syncAllUsers(f);
        equal(100, result.get("count"), "已删除用户只计入跳过数");
        equal(1L, result.get("skippedCount"), "跳过数包含一个已删除用户");
        equal(1, result.get("skippedDeletedUserCount"), "响应单列已删除用户数");
        equal(deletedUserBefore, json(f.memory.users.get(USER_A)), "已删除人员保留原资料及状态");
        check(f.memory.users.containsKey(USER_B), "后续页人员正常提交");
        f.userPages.put(2, List.of(user(USER_A)));
        rejects(502, () -> syncAllUsers(f), "已跳过的 ID 跨页重复也要拒绝");

        f.userPages.clear();
        f.users = List.of(user(USER_A, "departmentIds", CHILD));
        f.total = 1;
        equal(0, syncAllUsers(f).get("count"), "全批已删除时返回零提交");
        check(f.requests.stream().noneMatch(r -> r.path().endsWith("queryDepartment")), "已删除用户无需补查所属部门");
        f.users = List.of(user(USER_A));
        rejects(409, () -> f.service.searchUsers(new PageRequest(1, 20), null, null, null), "日常查人依然拒绝恢复删除状态");
    }

    private static void fullPeopleSyncWithDeletedDepartment() {
        Fixture f = new Fixture();
        f.seedOrganization(ROOT, null);
        f.seedOrganization(OLD, ROOT);
        f.memory.organizations.get(ROOT).statusCd = "DELETED";
        String deletedOrgBefore = json(f.memory.organizations.get(ROOT));
        f.departments.put(ROOT, List.of(department(ROOT, null)));
        f.departments.put(CHILD, List.of(department(CHILD, OLD)));
        f.users = List.of(user(USER_A, "departmentIds", ROOT), user(USER_B, "departmentIds", CHILD),
                user("known-child-user", "departmentIds", OLD), user(USER_C));
        var result = syncAllUsers(f);
        equal(1, result.get("count"), "有效用户可在同页提交");
        equal(3L, result.get("skippedCount"), "总跳过数包含被本地已删除部门阻挡的用户");
        equal(3, result.get("skippedDeletedDepartmentUserCount"), "响应单列被删除部门阻挡的用户数");
        equal(Set.of(USER_C), f.memory.users.keySet(), "不为删除部门及下级写入用户");
        equal(deletedOrgBefore, json(f.memory.organizations.get(ROOT)), "保留已删除部门的资料和状态");
        check(!f.memory.organizations.containsKey(CHILD), "不在已删除部门下新增上游子部门");
        equal(List.of(CHILD), f.requests.stream().filter(r -> r.path().endsWith("queryDepartment"))
                .map(r -> r.body().get("id")).toList(), "无需向上游补查本地已删除部门");
    }

    private static void fullPeopleSyncWithUnavailableDepartment() {
        Fixture f = new Fixture();
        f.seedOrganization(OLD, null);
        f.seedUser(USER_A, OLD);
        String oldProfile = json(f.memory.users.get(USER_A));
        f.departments.put(ROOT, List.of(department("unrelated-result", null)));
        f.departments.put(CHILD, List.of(department(CHILD, ROOT)));
        f.users = List.of(user(USER_A, "departmentIds", ROOT), user(USER_B, "departmentIds", CHILD), user(USER_C));
        var result = syncAllUsers(f);
        equal(1, result.get("count"), "缺部门的同页人员正常提交");
        equal(2L, result.get("skippedCount"), "缺本级与缺祖先计入跳过数");
        equal(2, result.get("skippedUnavailableDepartmentUserCount"), "单列缺部门关联的人员数");
        equal(oldProfile, json(f.memory.users.get(USER_A)), "旧人员资料保持原样");
        equal(List.of(OLD), f.data.getUser(USER_A).data().get("orgIds"), "旧组织关系保持原样");
        check(!f.memory.users.containsKey(USER_B) && !f.memory.organizations.containsKey(CHILD), "查不到祖先时保留未接入状态");
        check(f.memory.users.containsKey(USER_C), "同页有效人员仍入库");

        f.users = List.of(user(USER_A, "departmentIds", ROOT));
        rejects(502, () -> f.service.searchUsers(new PageRequest(1, 20), null, null, null), "普通查人仍拒绝缺失部门");
        f.departmentStatus = 503;
        rejects(503, () -> syncAllUsers(f), "全量同步仍报告上游服务不可用");
    }

    private static void fullPeopleSyncThroughStoredDepartment() {
        Fixture f = new Fixture();
        f.seedOrganization(ROOT, null);
        f.seedOrganization(OLD, ROOT);
        f.memory.organizations.get(ROOT).syncedAt = null;
        f.departments.put(CHILD, List.of(department(CHILD, OLD)));
        f.departments.put(ROOT, List.of(department(ROOT, null)));
        f.users = List.of(user(USER_A, "departmentIds", CHILD));
        var result = syncAllUsers(f);
        equal(List.of(CHILD, ROOT), f.requests.stream().filter(r -> r.path().endsWith("queryDepartment"))
                .map(r -> r.body().get("id")).toList(), "从已同步的中间部门继续补查祖先");
        equal(1, result.get("count"), "补查到真实祖先后同步人员");
        equal(0, result.get("skippedUnavailableDepartmentUserCount"), "先补查再确定部门是否缺失");
        equal(List.of(CHILD), f.data.getUser(USER_A).data().get("orgIds"), "补查到祖先后的部门关系有效");

        Fixture knownOnly = new Fixture();
        knownOnly.seedOrganization(ROOT, null);
        knownOnly.seedOrganization(OLD, ROOT);
        knownOnly.memory.organizations.get(ROOT).syncedAt = null;
        knownOnly.users = List.of(user(USER_A, "departmentIds", OLD));
        equal(1, syncAllUsers(knownOnly).get("skippedUnavailableDepartmentUserCount"), "单独同步已知部门也检查缺失祖先");
        check(knownOnly.memory.users.isEmpty(), "保留缺祖先人员的原状态");
    }

    private static void numericDepartmentLookup() {
        Fixture f = new Fixture();
        String child = "9007199254740993";
        String parent = "9007199254740995";
        f.users = List.of(user(USER_A, "departmentIds", child));
        f.departments.put(child, List.of(department(child, null, "parentId", Long.parseLong(parent))));
        f.departments.put(parent, List.of(department(parent, null, "id", Long.parseLong(parent))));
        var result = syncAllUsers(f);
        equal(1, result.get("count"), "数值父级兼容完整人员同步");
        equal(parent, f.memory.organizations.get(child).parentId, "父 ID 转为十进制文本且保持精度");
        equal(List.of(child), f.data.getUser(USER_A).data().get("orgIds"), "精确匹配所属部门");
        equal(List.of(child, parent), f.requests.stream().filter(r -> r.path().endsWith("queryDepartment"))
                .map(r -> r.body().get("id")).toList(), "先按原部门 ID 补查，再补真实祖先");
    }

    private static void invalidUserIdentifierDetails() {
        Fixture f = new Fixture();
        String invalidId = "system:synthetic-private-id";
        f.users = List.of(user(USER_A, "userId", invalidId));
        try {
            syncAllUsers(f);
            throw new AssertionError("保留人员 ID 必须拒绝");
        } catch (ApiException error) {
            equal("USERHUB_INVALID_RESPONSE", error.code(), "保留人员 ID 维持原错误码");
            check(error.getMessage().contains("selectPageQuery.userId"), "失败响应注明实际字段");
            check(!error.getMessage().contains(invalidId), "失败响应不包含 ID 原值");
        }
        check(f.memory.users.isEmpty(), "非法人员页不落库");
    }

    private static void defaultScopedPeopleSearch() {
        Fixture f = new Fixture();
        f.seedOrganization(ROOT, null);
        f.seedOrganization(CHILD, ROOT);
        f.seedOrganization(OLD, null);
        f.seedOrganization("unrelated", null);
        for (String mode : List.of("disabled", "absent", "unsynced", "deleted")) {
            f.seedOrganization(mode, ROOT);
            f.seedOrganization(mode+"-child", mode);
            OrganizationRow row=f.memory.organizations.get(mode);
            if(mode.equals("disabled"))row.enabled=false;
            if(mode.equals("absent"))row.directoryPresent=false;
            if(mode.equals("unsynced"))row.syncedAt=null;
            if(mode.equals("deleted"))row.statusCd="DELETED";
        }
        f.users=List.of(user(USER_B,"departmentIds",OLD),user(USER_A,"departmentIds",CHILD));f.total=83;
        var page=scopedSearch(f,new PageRequest(3,2),"  工号  ","workNo",List.of(ROOT,CHILD,OLD,ROOT));
        equal(String.join(",",List.of(ROOT,CHILD,OLD).stream().sorted().toList()),f.requests.getFirst().body().get("departmentIds"),"未选组织使用有效根子树并集，有序去重且不跨失效链");
        equal(1,f.requests.size(),"多归属仍只请求一个远端分页");
        equal(3,f.requests.getFirst().body().get("page"),"未选组织保留上游页码");
        equal(2,f.requests.getFirst().body().get("size"),"未选组织保留页大小");
        equal("工号",f.requests.getFirst().body().get("workNo"),"未选组织保留筛选字段");
        equal(83L,page.total(),"未选组织保留上游总数而非本地人数");
        equal(List.of(USER_B,USER_A),ids(page),"未选组织保留远端本页顺序");
        equal(2,f.memory.users.size(),"仅同步远端当前页");
        f.users=List.of(user(USER_A,"departmentIds",CHILD));
        for(String field:List.of("userId","userName")) {
            scopedSearch(f,new PageRequest(1,20),USER_A,field,List.of(ROOT));
            equal(String.join(",",List.of(ROOT,CHILD).stream().sorted().toList()),f.requests.getLast().body().get("departmentIds"),"精确查询也携带部门范围 "+field);
        }
    }

    private static void invalidScopedPage() {
        for(String mode:List.of("outside","missing","null","empty")) {
            Fixture f=new Fixture();f.seedOrganization(ROOT,null);f.seedOrganization(CHILD,ROOT);f.seedOrganization(OLD,null);
            Map<String,Object> invalid=user(USER_B);
            if(mode.equals("outside"))invalid.put("departmentIds",OLD);
            if(mode.equals("null"))invalid.put("departmentIds",null);
            if(mode.equals("empty"))invalid.put("departmentIds","");
            f.users=List.of(user(USER_A,"departmentIds",CHILD),invalid);
            String before=f.memory.snapshot();
            rejects(502,()->scopedSearch(f,new PageRequest(1,20),null,null,List.of(ROOT)),"受限页不能接受越界或不可确认的部门 "+mode);
            equal(before,f.memory.snapshot(),"异常受限页在同步前整体拒绝 "+mode);
            equal(1,f.requests.size(),"异常页不额外请求或客户端补页 "+mode);
        }
    }

    private static void emptyScopedPeopleSearch() {
        for(List<String> roots:List.of(List.<String>of(),List.of("missing"),List.of("disabled"),List.of("absent"),List.of("unsynced"),List.of("deleted"))) {
            Fixture f=new Fixture();
            f.seedOrganization("disabled",null);f.memory.organizations.get("disabled").enabled=false;
            f.seedOrganization("absent",null);f.memory.organizations.get("absent").directoryPresent=false;
            f.seedOrganization("unsynced",null);f.memory.organizations.get("unsynced").syncedAt=null;
            f.seedOrganization("deleted",null);f.memory.organizations.get("deleted").statusCd="DELETED";
            var page=scopedSearch(f,new PageRequest(2,20),null,null,roots);
            equal(List.of(),page.items(),"无有效归属返回空页 "+roots);
            equal(0L,page.total(),"无有效归属总数为0 "+roots);
            equal(0,f.requests.size(),"无有效归属绝不发全员HTTP "+roots);
        }
    }

    private static void scopedStarSearch() {
        Fixture f=new Fixture();f.seedOrganization(ROOT,null);
        for(String field:List.of("userId","userName"))for(List<String> roots:List.of(List.<String>of(),List.of(ROOT))) {
            var page=scopedSearch(f,new PageRequest(1,20),"star",field,roots);
            equal(List.of(),page.items(),"受限范围精确star为空 "+field+roots);
            equal(0L,page.total(),"受限范围star总数0 "+field+roots);
        }
        equal(0,f.requests.size(),"受限star不请求用户中心");
        check(f.memory.users.isEmpty(),"受限star不触发本地初始化");
    }

    @SuppressWarnings("unchecked")
    private static PageResult<Map<String,Object>> scopedSearch(Fixture f,PageRequest page,String q,String searchBy,List<String> roots) {
        try {
            return (PageResult<Map<String,Object>>)UserHubService.class.getMethod("searchUsers",PageRequest.class,String.class,String.class,String.class,List.class)
                    .invoke(f.service,page,q,searchBy,null,roots);
        } catch(NoSuchMethodException baseline) { return f.service.searchUsers(page,q,searchBy,null); }
        catch(java.lang.reflect.InvocationTargetException error) { if(error.getCause() instanceof RuntimeException cause)throw cause;throw new AssertionError(error.getCause()); }
        catch(ReflectiveOperationException error) { throw new AssertionError(error); }
    }

    private static void newUserAndDependencies() {
        Fixture f = new Fixture();
        f.users = List.of(user(USER_A, "displayName", "合成人员甲", "userName", "probe-a", "state", null,
                "departmentIds", CHILD, "workNo", "SYNTHETIC-001", "roleCodes", "PLATFORM_ADMIN"));
        // 补查结果故意 child-first；只允许精确匹配的项入库，祖先须再次按 ID 查询。
        f.departments.put(CHILD, List.of(department(CHILD, ROOT), department(ROOT, null), department(OLD, null)));
        f.departments.put(ROOT, List.of(department(CHILD, ROOT), department(ROOT, null)));
        var page = f.service.searchUsers(new PageRequest(1, 20), "合成人员", "displayName", null);
        var row = f.data.getUser(USER_A).data();
        equal(List.of(USER_A), ids(page), "UUID人员ID原样返回");
        equal(USER_A, f.memory.users.get(USER_A).id, "UUID原样写入人员主键");
        equal("USER", f.memory.principals.get(USER_A).principalType, "真实人员登记USER主体");
        equal(true, row.get("enabled"), "用户查到即有效，空state不拒绝");
        equal(null, row.get("state"), "保留上游空state资料");
        equal("SYNTHETIC-001", row.get("workNo"), "工号资料原样持久化");
        equal(List.of(CHILD), row.get("orgIds"), "新用户仅一个真实部门关系");
        equal(ROOT, f.memory.organizations.get(CHILD).parentId, "保留真实父部门外键");
        equal(null, f.memory.organizations.get(ROOT).parentId, "null父部门归为根");
        equal(Set.of(CHILD, ROOT), f.memory.organizations.keySet(), "补查不写入无关部门");
        equal(List.of(CHILD, ROOT), f.requests.stream().filter(r -> r.path().endsWith("queryDepartment"))
                .map(r -> String.valueOf(r.body().get("id"))).toList(), "缺失部门及祖先逐个精确ID补查");
        equal(List.of(), row.get("roles"), "上游roleCodes不转为平台角色");
        equal(false, row.get("platformAdmin"), "上游管理员角色不能提升平台管理员");
        check(!String.valueOf(row.get("profileSyncedAt")).isBlank()
                && !String.valueOf(row.get("membershipSyncedAt")).isBlank(), "资料及完整关系成功时间均写入");
        equal(1, f.memory.commits, "部门主体人员关系同一外层事务提交");
        equal(0, f.httpInsideTransaction, "用户与部门HTTP全部在事务外");
        var query = f.requests.getFirst().body();
        equal("合成人员", query.get("displayName"), "姓名搜索使用真实字段");
        check(!query.containsKey("departmentIds"), "不指定组织时不发送部门筛选");
        check(!query.containsKey("state"), "不自行追加用户state过滤");
    }

    private static void subtreePeopleSearch() {
        Fixture f = new Fixture();
        String grand = "subtree-grand";
        f.seedOrganization(ROOT, null);
        f.seedOrganization(CHILD, ROOT);
        f.seedOrganization(grand, CHILD);
        f.seedOrganization(OLD, null);
        for (String mode : List.of("disabled", "absent", "unsynced", "deleted")) {
            String id = "branch-" + mode;
            f.seedOrganization(id, ROOT);
            f.seedOrganization(id + "-child", id);
            OrganizationRow row = f.memory.organizations.get(id);
            if (mode.equals("disabled")) row.enabled = false;
            if (mode.equals("absent")) row.directoryPresent = false;
            if (mode.equals("unsynced")) row.syncedAt = null;
            if (mode.equals("deleted")) row.statusCd = "DELETED";
        }
        f.users = List.of(user(USER_B, "departmentIds", grand), user(USER_A, "departmentIds", CHILD));
        f.total = 83;
        var page = f.service.searchUsers(new PageRequest(3, 2), "  工号过滤  ", "workNo", ROOT);
        equal(String.join(",", List.of(ROOT, CHILD, grand).stream().sorted().toList()), f.requests.getFirst().body().get("departmentIds"), "本级子孙有效ID合并为英文逗号字符串且排除无关和失效链");
        equal(1, f.memory.subtreeLookups, "远端筛选只用一次本地子树SQL");
        equal(1, f.requests.size(), "子树人员仅请求一个上游页且不逐组织请求");
        equal("工号过滤", f.requests.getFirst().body().get("workNo"), "子树查询保留搜索条件");
        equal(3, f.requests.getFirst().body().get("page"), "子树查询保留上游页码");
        equal(2, f.requests.getFirst().body().get("size"), "子树查询保留人员页大小");
        equal(83L, page.total(), "子树查询保留上游total");
        equal(List.of(USER_B, USER_A), ids(page), "子树查询保留上游顺序");
        equal(List.of(grand), f.data.getUser(USER_B).data().get("orgIds"), "多部门请求不改变人员响应单部门契约");
        equal(2, f.memory.users.size(), "只同步当前上游页");
        for (String id : List.of("missing", "branch-disabled", "branch-absent", "branch-unsynced", "branch-deleted")) {
            var empty = f.service.searchUsers(new PageRequest(2, 20), null, null, id);
            equal(List.of(), empty.items(), "空或无效子树返回空页 " + id);
            equal(0L, empty.total(), "空或无效子树total为0 " + id);
        }
        equal(1, f.requests.size(), "空子树不HTTP且不回退全员");
        int lookups = f.memory.subtreeLookups;
        for (String field : List.of("userId", "userName")) {
            var empty = f.service.searchUsers(new PageRequest(1, 20), "star", field, ROOT);
            equal(List.of(), empty.items(), "star带组织筛选仍为空 " + field);
            equal(0L, empty.total(), "star组织筛选不伪造部门 " + field);
        }
        equal(lookups, f.memory.subtreeLookups, "star组织筛选无需子树查询");
        equal(1, f.requests.size(), "star组织筛选保持零HTTP例外");
    }

    private static void partialFieldsAndMembership() {
        Fixture f = new Fixture();
        f.seedOrganization(CHILD, null);
        f.seedOrganization(OLD, null);
        f.seedUser(USER_A, CHILD);
        var before = f.data.getUser(USER_A).data();
        String previousMembership = (String) before.get("membershipSyncedAt");
        f.users = List.of(user(USER_A, "phone", null, "email", "", "departmentIds", null,
                "state", "0", "roleCodes", "PLATFORM_ADMIN"));
        f.service.searchUsers(new PageRequest(1, 20), null, null, null);
        var row = f.data.getUser(USER_A).data();
        equal(null, row.get("phone"), "显式null资料清空旧手机号");
        equal("", row.get("email"), "显式空串资料保留空串");
        equal("SYNTHETIC-OLD", row.get("workNo"), "缺失工号保留旧值");
        equal("旧的合成姓名", row.get("name"), "缺失姓名保留旧值");
        equal(List.of(CHILD), row.get("orgIds"), "departmentIds=null保留旧部门");
        equal(previousMembership, row.get("membershipSyncedAt"), "null关系不刷新完整关系时间");
        equal(true, row.get("enabled"), "查到即有效，不以用户state=0停用");
        equal("0", row.get("state"), "用户state元资料仍原样保留");
        equal(List.of("PLATFORM_MEMBER"), row.get("roles"), "回写资料保留既有平台角色");
        f.users = List.of(user(USER_A, "displayName", null));
        f.service.searchUsers(new PageRequest(1, 20), null, null, null);
        equal("旧的合成姓名", f.data.getUser(USER_A).data().get("name"), "姓名显式null按非空显示契约保留旧值");
        f.users = List.of(user(USER_A, "displayName", "新的合成姓名"));
        f.service.searchUsers(new PageRequest(1, 20), null, null, null);
        row = f.data.getUser(USER_A).data();
        equal(List.of(CHILD), row.get("orgIds"), "缺失departmentIds保留旧部门");
        equal(previousMembership, row.get("membershipSyncedAt"), "缺失关系不刷新完整关系时间");
        equal("新的合成姓名", row.get("name"), "明确提供姓名覆盖旧值");
        f.users = List.of(user(USER_A, "departmentIds", OLD));
        f.service.searchUsers(new PageRequest(1, 20), null, null, null);
        equal(List.of(OLD), f.data.getUser(USER_A).data().get("orgIds"), "非空单部门完整替换旧关系");
        equal("DELETED", f.memory.memberships.get(USER_A + "/" + CHILD).statusCd, "替换部门保留旧关系墓碑");
        f.users = List.of(user(USER_A, "departmentIds", ""));
        f.service.searchUsers(new PageRequest(1, 20), null, null, null);
        row = f.data.getUser(USER_A).data();
        equal(List.of(), row.get("orgIds"), "显式空字符串清空部门");
        check(!previousMembership.equals(row.get("membershipSyncedAt")), "明确空部门刷新完整关系时间");
        equal(0L, f.requests.stream().filter(r -> r.path().endsWith("queryDepartment")).count(), "已有部门与保留关系不额外查部门");
    }

    private static void pagingAndExactMissing() {
        Fixture f = new Fixture();
        f.seedUser(USER_C, null);
        long untouchedVersion = f.memory.users.get(USER_C).version;
        f.users = List.of(user(USER_B, "displayName", "合成乙"), user(USER_A, "displayName", "合成甲"));
        f.total = 83;
        var page = f.service.searchUsers(new PageRequest(3, 20), "query-value", "workNo", null);
        equal(List.of(USER_B, USER_A), ids(page), "回写顺序不改变上游页顺序");
        equal(83L, page.total(), "保留上游total而非本地人员数");
        equal(3, page.page(), "保留请求页码");
        equal(20, page.pageSize(), "保留请求页大小");
        equal(5L, page.totalPages(), "按上游total计算总页数");
        equal("query-value", f.requests.getFirst().body().get("workNo"), "工号条件使用真实workNo字段");
        equal(true, f.memory.users.get(USER_C).enabled, "分页缺席不失效页外人员");
        equal(untouchedVersion, f.memory.users.get(USER_C).version, "分页缺席不改写页外人员");
        check(f.memory.users.containsKey(USER_A) && f.memory.users.containsKey(USER_B), "每次真实查询页均落本地");
        f.users = List.of();
        f.total = 0;
        equal(List.of(), f.service.searchUsers(new PageRequest(1, 20), "none", null, null).items(), "空搜索页原样返回");
        equal(true, f.memory.users.get(USER_A).enabled, "空搜索页不全员停用");
        rejects(404, () -> f.service.refreshUser(USER_A), "精确ID查无返回不可用");
        equal(false, f.memory.users.get(USER_A).enabled, "精确ID查无仅停用指定用户");
        equal(true, f.memory.users.get(USER_B).enabled, "精确ID查无不影响其他用户");
        var exactQuery = f.requests.getLast().body();
        equal(USER_A, exactQuery.get("userId"), "精确刷新传入原始UUID");
        f.users = List.of(user(USER_B));
        f.total = 1;
        var snapshot = f.memory.snapshot();
        rejects(502, () -> f.service.refreshUser(USER_A), "精确ID查询不接受其他人员");
        equal(snapshot, f.memory.snapshot(), "错配ID响应不能更新或恢复目标");
        f.users = List.of(user(USER_A, "displayName", "重新有效的合成人员"));
        f.service.refreshUser(USER_A);
        equal(true, f.memory.users.get(USER_A).enabled, "后续精确查到可恢复真实用户有效状态");
    }

    private static void loginLookup() {
        Fixture f = new Fixture();
        rejects(404, () -> f.service.loginUser(USER_A, null), "模拟登录拒绝上游查无的任意ID");
        check(f.memory.users.isEmpty() && f.memory.principals.isEmpty(), "失败模拟登录不生成虚构身份");
        equal(1, f.requests.size(), "模拟登录首先调用真实查询边界");
        rejects(400, () -> f.service.loginUser(USER_A, "probe-a"), "登录不能同时使用ID和账号");
        rejects(400, () -> f.service.loginUser(null, null), "登录必须提供真实查询条件");
        f.users = List.of(user(USER_A, "userName", "probe-a"));
        equal(USER_A, f.service.loginUser(null, "probe-a").get("id"), "账号唯一精确匹配后同步真实用户");
        equal("probe-a", f.requests.getLast().body().get("userName"), "账号登录使用userName查询");
        f.users = List.of(user(USER_B, "userName", "probe-other"));
        var snapshot = f.memory.snapshot();
        rejects(409, () -> f.service.loginUser(null, "probe-a"), "账号登录不接受模糊或错配账号");
        equal(snapshot, f.memory.snapshot(), "账号错配不落库");
        f.users = List.of(user(USER_B, "userName", "probe-b"));
        f.service.requireAvailableUser(USER_B);
        equal(true, f.memory.users.get(USER_B).enabled, "显式可用性刷新真实回写用户");
    }

    private static void invalidResponses() {
        for (Map<String, Object> bad : List.of(user(USER_A, "departmentIds", CHILD + "," + OLD),
                user(USER_A, "departmentIds", List.of(CHILD)), user(USER_A, "phone", 123),
                user(USER_A, "id", USER_B), fields("userId", 12))) {
            Fixture f = new Fixture();
            f.users = List.of(user(USER_B), bad);
            var snapshot = f.memory.snapshot();
            rejects(502, () -> f.service.searchUsers(new PageRequest(1, 20), null, null, null), "非法用户页在写入前拒绝");
            equal(snapshot, f.memory.snapshot(), "非法页不能写入前面的合法用户");
        }
        Fixture duplicate = new Fixture();
        duplicate.users = List.of(user(USER_A), user(USER_A));
        rejects(502, () -> duplicate.service.searchUsers(new PageRequest(1, 20), null, null, null), "同页重复用户ID拒绝");
        for (String mode : List.of("missing", "wrong-id", "missing-parent", "cycle", "http-error")) {
            Fixture f = new Fixture();
            f.users = List.of(user(USER_A, "departmentIds", CHILD));
            if (mode.equals("wrong-id")) f.departments.put(CHILD, List.of(department(OLD, null)));
            if (mode.equals("missing-parent")) f.departments.put(CHILD, List.of(department(CHILD, ROOT)));
            if (mode.equals("cycle")) {
                f.departments.put(CHILD, List.of(department(CHILD, ROOT)));
                f.departments.put(ROOT, List.of(department(ROOT, CHILD)));
            }
            if (mode.equals("http-error")) f.departmentStatus = 503;
            var snapshot = f.memory.snapshot();
            rejects(mode.equals("http-error") ? 503 : 502,
                    () -> f.service.searchUsers(new PageRequest(1, 20), null, null, null), "部门补查失败拒绝用户同步 " + mode);
            equal(snapshot, f.memory.snapshot(), "部门补查失败不产生半套人员 " + mode);
        }
    }

    private static void localActor() {
        Fixture f = new Fixture();
        f.seedOrganization(CHILD, null);
        f.seedUser(USER_A, CHILD);
        IdentityService identity = new IdentityService(f.data, null, f.service, null, "simulated", "");
        equal(USER_A, identity.actor(USER_A).userId(), "普通actor读取真实本地用户");
        equal(List.of(CHILD), identity.subjectOrganizations(USER_A), "授权范围读取本地当前组织");
        equal(USER_A, identity.current(identity.actor(USER_A)).userId(), "current重读本地当前身份");
        equal(0, f.requests.size(), "旧资料时间不触发5秒或15秒联网刷新");
        equal(List.of(), identity.mode().get("users"), "登录模式不暴露旧固定模拟账号");
        rejects(401, () -> identity.actor(USER_B), "本地不存在用户不能构造actor");
        rejects(404, () -> identity.login(fields("userId", USER_B, "password", "probe-bagent")), "完整模拟登录也必须先过用户中心查询");
        check(!f.memory.users.containsKey(USER_B) && !f.memory.principals.containsKey(USER_B), "完整模拟登录查无不创建假人员");
        int calls = f.requests.size();
        IdentityService disabled = new IdentityService(f.data, null, f.service, null, "disabled", "");
        rejects(503, () -> disabled.login(fields("userId", USER_A)), "停用登录入口拒绝登录");
        equal(calls, f.requests.size(), "停用登录入口不调用用户中心");
        rejects(404, () -> identity.freshActor(USER_A), "新执行显式刷新上游当前人员状态");
        equal(calls + 1, f.requests.size(), "freshActor触发一次真实用户查询");
        rejects(403, () -> identity.actor(USER_A), "精确查无后本地actor立即拒绝停用用户");
    }

    private static void writeRollback() {
        Fixture f = new Fixture();
        f.users = List.of(user(USER_A, "departmentIds", CHILD));
        f.departments.put(CHILD, List.of(department(CHILD, ROOT)));
        f.departments.put(ROOT, List.of(department(ROOT, null)));
        f.memory.failMethod = "insertUserOrg";
        var snapshot = f.memory.snapshot();
        fails(() -> f.service.searchUsers(new PageRequest(1, 20), null, null, null), "关系写入失败向调用者传播");
        equal(snapshot, f.memory.snapshot(), "关系写失败回滚部门主体人员与成员关系");
        equal(1, f.memory.rollbacks, "真实TransactionTemplate驱动外层rollback");
        equal(0, f.memory.commits, "失败批次不记成功提交");
        Fixture existing = new Fixture();
        existing.seedOrganization(CHILD, null);
        existing.seedOrganization(OLD, null);
        existing.seedUser(USER_A, CHILD);
        snapshot = existing.memory.snapshot();
        existing.users = List.of(user(USER_A, "displayName", "不应落地的新姓名", "departmentIds", OLD));
        existing.memory.failMethod = "insertUserOrg";
        fails(() -> existing.service.searchUsers(new PageRequest(1, 20), null, null, null), "更新关系失败向调用者传播");
        equal(snapshot, existing.memory.snapshot(), "已有人资料和旧部门关系同时回滚");
        Fixture foreignKey = new Fixture();
        foreignKey.seedUser(USER_A, null);
        snapshot = foreignKey.memory.snapshot();
        fails(() -> foreignKey.data.saveUser(USER_A, USER_A, null,
                fields("name", "不应提交", "orgIds", List.of(CHILD))), "内存Mapper实际维护部门外键约束");
        equal(snapshot, foreignKey.memory.snapshot(), "外键失败回滚资料与关系清除");
    }

    private static void fullDepartments() {
        Fixture f = new Fixture();
        f.seedOrganization(OLD, null);
        f.seedUser(USER_C, OLD);
        long userVersion = f.memory.users.get(USER_C).version;
        String disabled = "e4444444-4444-4444-8444-444444444444";
        String deleted = "e5555555-5555-4555-8555-555555555555";
        f.allDepartments = List.of(department(CHILD, ROOT), department(ROOT, null, "state", null),
                department(disabled, ROOT, "state", "0"), department(deleted, ROOT, "deleted", 1));
        var summary = f.service.syncDepartments();
        equal(4, summary.get("count"), "完整部门批次返回真实同步数量");
        equal(Map.of(), f.requests.getFirst().body(), "完整部门接口不追加筛选或分页");
        equal(ROOT, f.memory.organizations.get(CHILD).parentId, "child-first完整目录保持父外键");
        equal(true, f.memory.organizations.get(ROOT).enabled, "部门null状态允许有效");
        equal(false, f.memory.organizations.get(disabled).enabled, "部门state=0停用");
        equal(false, f.memory.organizations.get(deleted).enabled, "部门deleted=1停用");
        equal(false, f.memory.organizations.get(OLD).directoryPresent, "完整成功批次将未返回部门标记缺席");
        check(f.memory.organizations.containsKey(OLD) && f.memory.memberships.containsKey(USER_C + "/" + OLD), "缺席部门与历史成员保留原ID");
        check(f.data.findOrganization(OLD).isEmpty() && f.data.findOrganization(disabled).isEmpty(), "缺席及停用部门不作为有效目录");
        equal(userVersion, f.memory.users.get(USER_C).version, "部门批次不改写人员资料");
        equal(1, f.memory.markMissingCalls, "完整成功批次仅标记一次缺席");
        equal(0, f.httpInsideTransaction, "全量部门HTTP在数据库事务外");
    }

    private static void numericDepartmentDirectory() {
        Fixture f = new Fixture();
        String child = "9007199254740993";
        f.allDepartments = List.of(
                department(child, null, "id", Long.parseLong(child), "parentId", 137L, "companyId", 138L),
                department("137", null));
        equal(2, f.service.syncDepartments().get("count"), "完整部门同步接受整数和字符串 ID");
        equal("137", f.memory.organizations.get(child).parentId, "混合类型的父子关系保留真实 ID");
        equal("138", f.memory.organizations.get(child).companyId, "Long 公司 ID 保存为文本");
    }

    private static void invalidDepartments() {
        for (String mode : List.of("empty", "http-error", "missing-parent", "cycle", "duplicate", "mixed-duplicate", "fractional-id")) {
            Fixture f = new Fixture();
            f.seedOrganization(OLD, null);
            if (mode.equals("http-error")) f.departmentStatus = 503;
            if (mode.equals("missing-parent")) f.allDepartments = List.of(department(CHILD, ROOT));
            if (mode.equals("cycle")) f.allDepartments = List.of(department(CHILD, ROOT), department(ROOT, CHILD));
            if (mode.equals("duplicate")) f.allDepartments = List.of(department(CHILD, null), department(CHILD, null));
            if (mode.equals("mixed-duplicate"))
                f.allDepartments = List.of(department("123", null), department("123", null, "id", 123L));
            if (mode.equals("fractional-id")) f.allDepartments = List.of(department("123", null, "id", 123.5));
            var snapshot = f.memory.snapshot();
            rejects(mode.equals("http-error") ? 503 : 502, f.service::syncDepartments, "无效完整目录拒绝 " + mode);
            equal(snapshot, f.memory.snapshot(), "无效完整目录不清库或改写旧部门 " + mode);
            equal(0, f.memory.markMissingCalls, "无效完整目录不执行缺席标记 " + mode);
        }
    }

    private static void directoryRollback() {
        Fixture f = new Fixture();
        f.seedOrganization(OLD, null);
        f.allDepartments = List.of(department(ROOT, null), department(CHILD, ROOT));
        f.memory.failId = ROOT;
        f.memory.failMethod = "insertOrganization";
        var snapshot = f.memory.snapshot();
        fails(f.service::syncDepartments, "目录中途写入失败可观测");
        equal(snapshot, f.memory.snapshot(), "目录中途失败回滚已写部门且保留旧目录");
        equal(0, f.memory.markMissingCalls, "写失败批次不能进入缺席标记");
        Fixture markFailure = new Fixture();
        markFailure.seedOrganization(OLD, null);
        markFailure.allDepartments = List.of(department(ROOT, null));
        markFailure.memory.failMethod = "markMissingOrganizations";
        snapshot = markFailure.memory.snapshot();
        fails(markFailure.service::syncDepartments, "缺席标记失败可观测");
        equal(snapshot, markFailure.memory.snapshot(), "缺席标记失败回滚全部目录写入");
    }

    private static void inactiveDepartmentLookup() {
        for (String mode : List.of("absent", "disabled")) {
            Fixture f = new Fixture();
            f.seedOrganization(ROOT, null);
            f.seedOrganization(CHILD, ROOT);
            f.allDepartments = mode.equals("absent") ? List.of(department(ROOT, null))
                    : List.of(department(ROOT, null), department(CHILD, ROOT, "state", "0"));
            f.service.syncDepartments();
            String before = json(f.memory.organizations.get(CHILD));
            int queries = f.requests.size();
            f.users = List.of(user(USER_A, "departmentIds", CHILD));
            // 若错误地补查，上游这里返回启用资料，可以观测到本地目录被意外恢复。
            f.departments.put(CHILD, List.of(department(CHILD, ROOT)));
            f.departments.put(ROOT, List.of(department(ROOT, null)));
            var result = f.service.searchUsers(new PageRequest(1, 20), null, null, null);
            equal(queries + 1, f.requests.size(), "已同步的无效部门查人不发部门HTTP " + mode);
            equal(before, json(f.memory.organizations.get(CHILD)), "查人不恢复部门启用或目录缺席标记 " + mode);
            equal(List.of(), result.items().getFirst().get("orgIds"), "停用或缺席部门不成为有效orgIds " + mode);
            equal("VALID", f.memory.memberships.get(USER_A + "/" + CHILD).statusCd, "保留真实成员历史但不恢复有效部门 " + mode);
            check(f.data.findSynchronizedOrganization(CHILD).isPresent() && f.data.findOrganization(CHILD).isEmpty(),
                    "已同步依赖与有效目录读取语义区分 " + mode);
        }
        Fixture ancestor = new Fixture();
        ancestor.seedOrganization(ROOT, null);
        ancestor.data.saveOrganization(ROOT, null, null, fields("enabled", false));
        String previous = json(ancestor.memory.organizations.get(ROOT));
        ancestor.users = List.of(user(USER_A, "departmentIds", CHILD));
        ancestor.departments.put(CHILD, List.of(department(CHILD, ROOT)));
        ancestor.service.searchUsers(new PageRequest(1, 20), null, null, null);
        equal(List.of(CHILD), ancestor.requests.stream().filter(r -> r.path().endsWith("queryDepartment"))
                .map(r -> String.valueOf(r.body().get("id"))).toList(), "补新部门时已同步停用祖先不重复联网");
        equal(previous, json(ancestor.memory.organizations.get(ROOT)), "树完整性校验允许真实停用祖先且保持其状态");
        equal(ROOT, ancestor.memory.organizations.get(CHILD).parentId, "新增部门保留真实停用祖先外键");
    }

    private static void bootstrapAdminHistory() {
        Fixture f = new Fixture();
        f.seedUser(USER_A, null);
        f.seedRole("platform-admin", "PLATFORM_ADMIN", "PLATFORM_ADMIN", true);
        equal(true, f.roles.bootstrapAdmin(USER_A), "配置用户首次引导平台管理员");
        equal(1, f.memory.roleAssignments.size(), "首次管理员引导仅新增一个分配");
        RoleAssignmentRow assignment = f.memory.roleAssignments.values().iterator().next();
        equal(USER_A, assignment.subjectUserId, "引导管理员分配真实用户ID");
        equal("SELF", assignment.orgScope, "引导管理员沿用个人SELF分配");
        equal(false, f.roles.bootstrapAdmin(USER_A), "已有有效管理员分配不重复引导");
        equal(1, f.memory.roleAssignments.size(), "重复引导不新增分配");
        f.roles.revoke(assignment.id);
        equal(false, f.roles.bootstrapAdmin(USER_A), "管理员撤销墓碑阻止再次自动引导");
        equal("DELETED", f.memory.roleAssignments.get(assignment.id).statusCd, "管理员撤销墓碑保持撤销");
        equal(1, f.memory.roleAssignments.size(), "管理员撤销后不新增替代分配");
        for (String mode : List.of("disabled", "deleted", "wrong-system-role", "missing")) {
            Fixture rejected = new Fixture();
            rejected.seedUser(USER_A, null);
            if (!mode.equals("missing")) rejected.seedRole("platform-admin", "PLATFORM_ADMIN",
                    mode.equals("wrong-system-role") ? "" : "PLATFORM_ADMIN", !mode.equals("disabled"));
            if (mode.equals("deleted")) rejected.memory.roles.get("platform-admin").statusCd = "DELETED";
            equal(false, rejected.roles.bootstrapAdmin(USER_A), "无效管理员角色不能引导 " + mode);
            check(rejected.memory.roleAssignments.isEmpty(), "无效管理员角色不产生分配 " + mode);
        }
    }

    private static void simulatedLoginPassword() {
        Fixture f = new Fixture();
        f.seedRole("platform-member", "PLATFORM_MEMBER", "", true);
        f.seedRole("platform-admin", "PLATFORM_ADMIN", "PLATFORM_ADMIN", true);
        IdentityService identity = new IdentityService(f.data, f.roles, f.service, null, "simulated", "");
        rejects(400, () -> identity.login(fields("userName", "star")), "模拟登录拒绝缺失密码");
        for (Object password : Arrays.asList(null, "", " \t ", 123, true, List.of("synthetic"), fields("value", "synthetic")))
            rejects(400, () -> identity.login(fields("userName", "star", "password", password)), "拒绝空白或非字符串密码");
        check(f.memory.users.isEmpty(), "密码格式校验在查询或初始化人员之前");
        for (String field : List.of("userName", "userId"))
            for (String password : List.of("incorrect", "Staragent", "starAgent", " staragent", "staragent "))
                rejects(401, () -> identity.login(fields(field, "star", "password", password)), "本地管理员同样严格校验密码 " + field);
        equal(0, f.requests.size(), "本地管理员密码校验不调用用户中心");
        check(f.memory.sessions.isEmpty(), "错误密码不签发会话");
        check(f.memory.roleAssignments.isEmpty(), "错误密码不分配成员或引导管理员");

        f.users = List.of(user(USER_A, "userName", "synthetic-login"));
        for (String field : List.of("userName", "userId")) {
            String identifier = field.equals("userName") ? "synthetic-login" : USER_A;
            rejects(401, () -> identity.login(fields(field, identifier, "password", USER_A + "agent")), "用户ID不能代替真实用户名计算密码");
            rejects(401, () -> identity.login(fields(field, identifier, "password", "synthetic-loginagent ")), "密码不能被自动去除空格");
        }
        f.users = List.of(user(USER_A, "userName", ""));
        rejects(401, () -> identity.login(fields("userId", USER_A, "password", "agent")), "缺少真实用户名不能按空用户名登录");
        check(f.memory.sessions.isEmpty(), "真实人员密码失败不签发会话");
        check(f.memory.roleAssignments.isEmpty(), "真实人员密码失败不授予平台角色");
        check(f.requests.stream().noneMatch(request -> request.body().containsKey("password")), "临时密码不转发到用户中心");
    }

    private static void successfulLogin() {
        Fixture f = new Fixture();
        f.seedRole("platform-member", "PLATFORM_MEMBER", "", true);
        f.seedRole("platform-admin", "PLATFORM_ADMIN", "PLATFORM_ADMIN", true);
        f.users = List.of(user(USER_A, "userName", "synthetic-login", "displayName", "合成登录人员",
                "roleCodes", "PLATFORM_ADMIN"));
        IdentityService identity = new IdentityService(f.data, f.roles, f.service, null, "simulated", "");
        Map<String, Object> login = identity.login(fields("userId", USER_A, "password", "synthetic-loginagent"));
        Actor actor = (Actor) login.get("actor");
        String token = (String) login.get("token");
        equal(USER_A, actor.userId(), "完整模拟登录返回用户中心真实用户");
        equal(List.of("PLATFORM_MEMBER"), actor.roles(), "完整登录实际分配并投影基础成员");
        equal(false, actor.platformAdmin(), "未配置bootstrap真实ID不因上游roleCodes授管理员");
        equal(1, f.memory.roleAssignments.size(), "首次完整登录只创建基础成员分配");
        equal(1, f.memory.sessions.size(), "完整登录实际创建一个会话");
        LoginSessionRow session = f.memory.sessions.values().iterator().next();
        equal(digest(token), session.id, "会话主键只保存随机Token的SHA256摘要");
        equal(USER_A, session.userId, "登录会话绑定真实用户ID");
        equal("BROWSER", session.sessionKind, "模拟登录签发浏览器会话");
        check(session.expiresAt.toInstant().isAfter(Instant.now()), "登录会话有未来过期时间");
        check(!f.memory.snapshot().contains(token), "持久化替身中没有明文登录Token");
        int httpIndex = f.memory.events.indexOf("HTTP:selectPageQuery");
        int memberIndex = f.memory.events.indexOf("ROLE:assign:platform-member");
        int sessionIndex = f.memory.events.indexOf("SESSION:insert");
        check(httpIndex >= 0 && memberIndex > httpIndex && sessionIndex > memberIndex, "完整登录先真实查询再基础成员最后签发会话");
        int requests = f.requests.size();
        equal(USER_A, identity.authenticate(token).userId(), "会话摘要认证返回当前真实用户");
        equal(requests, f.requests.size(), "普通会话认证只读取本地不联网");
        identity.login(fields("userName", "synthetic-login", "password", "synthetic-loginagent"));
        equal(1, f.memory.roleAssignments.size(), "重复完整登录不重复分配成员");
        equal(2, f.memory.sessions.size(), "重复完整登录签发独立摘要会话");
        IdentityService configured = new IdentityService(f.data, f.roles, f.service, null, "simulated", USER_A);
        Actor admin = (Actor) configured.login(fields("userId", USER_A, "password", "synthetic-loginagent")).get("actor");
        equal(true, admin.platformAdmin(), "明确配置的真实用户可在首次登录引导管理员");
        RoleAssignmentRow adminAssignment = f.memory.roleAssignments.values().stream()
                .filter(row -> "platform-admin".equals(row.roleId)).findFirst().orElseThrow();
        f.roles.revoke(adminAssignment.id);
        Actor revoked = (Actor) configured.login(fields("userId", USER_A, "password", "synthetic-loginagent")).get("actor");
        equal(false, revoked.platformAdmin(), "再次完整登录不能恢复已撤销引导管理员");
        equal("DELETED", f.memory.roleAssignments.get(adminAssignment.id).statusCd, "完整登录保留管理员历史墓碑");
        equal(2, f.memory.roleAssignments.size(), "撤销后完整登录不产生新管理员分配");
    }

    /** 真实MyBatis解析动态SQL，仅核对静态契约，不执行SQL或推断实际结果集。 */
    private static void mapperSqlContracts() {
        var configuration = new org.apache.ibatis.session.Configuration();
        for (String file : List.of("server/src/main/resources/mapper/access/AccessMapper.xml",
                "server/src/main/resources/mapper/role/RoleMapper.xml")) {
            try (var input = Files.newInputStream(Path.of(file))) {
                new org.apache.ibatis.builder.xml.XMLMapperBuilder(input, configuration, file, configuration.getSqlFragments()).parse();
            } catch (Exception error) { throw new IllegalStateException("MyBatis SQL静态解析失败: " + file, error); }
        }
        var parameters = fields("userId", USER_A, "orgIds", List.of(CHILD), "resourceIds", List.of("synthetic-resource"),
                "resourceId", "synthetic-resource", "bundleId", "synthetic-bundle", "action", "USE", "admin", false, "keyId", null);
        for (String query : List.of("grantedActionsForResources", "matchingBundleActions", "accessibleResourceIds")) {
            String sql = boundSql(configuration, "com.shenzhenenergy.newplatform.persistence.access.AccessMapper." + query, parameters);
            check(sql.contains("actor_user.enabled") && sql.contains("(actor_user.profile_synced_at is not null or actor_user.profile_source='auth_connector')"),
                    "SQL_STATIC 运行查询仍过滤停用或未同步用户 " + query);
            check(sql.contains("grant_org.enabled") && sql.contains("grant_org.directory_present")
                    && sql.contains("o.enabled") && sql.contains("p.directory_present"),
                    "SQL_STATIC 运行查询组织与祖先维持严格有效过滤 " + query);
        }
        String audience = boundSql(configuration, "com.shenzhenenergy.newplatform.persistence.access.AccessMapper.bundleAudiences", parameters);
        check(audience.contains("(subject_user.profile_synced_at is not null or subject_user.profile_source='auth_connector')") && audience.contains("subject_user.status_cd='valid'")
                && !audience.contains("subject_user.enabled"), "SQL_STATIC 扩权受众保留停用的存量真实用户");
        check(audience.contains("subject_org.synced_at is not null") && audience.contains("subject_org.status_cd='valid'")
                && !audience.contains("subject_org.enabled") && !audience.contains("subject_org.directory_present"),
                "SQL_STATIC 扩权受众保留停用或缺席的存量真实部门");
        check(audience.contains("g.status_cd='valid'") && audience.contains("r.enabled") && audience.contains("a.status_cd='valid'"),
                "SQL_STATIC 扩权受众仍排除已撤销来源和停用角色");
        String history = boundSql(configuration, "com.shenzhenenergy.newplatform.persistence.role.RoleMapper.hasAssignmentHistory",
                fields("roleId", "platform-admin", "userId", USER_A));
        check(history.contains("subject_type='user'") && history.contains("subject_user_id=?") && !history.contains("status_cd"),
                "SQL_STATIC 管理员引导历史查询包含撤销墓碑");
    }

    private static String boundSql(org.apache.ibatis.session.Configuration configuration, String id, Map<String, Object> parameters) {
        return configuration.getMappedStatement(id).getBoundSql(parameters).getSql().replaceAll("\\s+", " ").toLowerCase(Locale.ROOT);
    }

    private static String digest(String token) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.UTF_8))); }
        catch (java.security.NoSuchAlgorithmException error) { throw new IllegalStateException(error); }
    }

    private static void localStarInitialization() {
        Fixture f = new Fixture();
        Map<String, Object> profile = f.service.refreshUser("star");
        equal("star", profile.get("id"), "star刷新建立固定本地主键");
        equal("star", profile.get("userName"), "star初始化使用固定本地账号");
        equal("平台管理员", profile.get("name"), "star初始化使用平台管理员显示名");
        equal(true, profile.get("enabled"), "首次本地star初始化启用");
        equal(List.of(), profile.get("orgIds"), "本地star无用户中心部门");
        equal("USER", f.memory.principals.get("star").principalType, "本地star登记既有USER主体");
        check(!String.valueOf(profile.get("profileSyncedAt")).isBlank()
                && !String.valueOf(profile.get("membershipSyncedAt")).isBlank(), "star初始化时间适配既有资料与关系投影");
        equal("star", f.service.loginUser(null, "star").get("id"), "按账号star登录查询走本地");
        equal("star", f.service.loginUser("star", null).get("id"), "按IDstar登录查询走本地");
        f.service.requireAvailableUser("star");
        IdentityService identity = new IdentityService(f.data, f.roles, f.service, null, "simulated", "");
        equal("star", identity.freshActor("star").userId(), "star新执行显式刷新仍使用本地身份");
        equal("star", identity.actor("star").userId(), "普通actor读取本地star");
        equal(0, f.requests.size(), "star登录查询刷新可用性及freshActor全部不发HTTP");
        rejects(400, () -> f.service.loginUser("star", "star"), "star仍拒绝ID和账号双字段冲突");
        rejects(400, () -> identity.login(fields("userId", "star", "userName", "star", "password", "staragent")), "完整star登录仍拒绝双字段冲突");
        IdentityService disabled = new IdentityService(f.data, f.roles, f.service, null, "disabled", "");
        rejects(503, () -> disabled.login(fields("userName", "star")), "star不绕过disabled登录入口");
        equal(0, f.requests.size(), "star拒绝路径也不发用户中心HTTP");
        Fixture legacy = new Fixture();
        legacy.data.saveUser("star", "star", null, fields("name", "旧模拟管理员", "userName", "star", "enabled", false,
                "orgIds", List.of()));
        check(legacy.data.findUser("star").isEmpty(), "无初始化时间的旧模拟star不属于已接入用户");
        Map<String, Object> initialized = legacy.service.refreshUser("star");
        equal(true, initialized.get("enabled"), "首次本地初始化允许启用无初始化时间的旧模拟star");
        equal("平台管理员", initialized.get("name"), "旧模拟star首次本地初始化替换显示资料");
        check(legacy.memory.users.get("star").profileSyncedAt != null, "旧模拟star首次本地初始化写入本地接入时间");
        equal(0, legacy.requests.size(), "旧模拟star首次初始化不调用用户中心");
    }

    private static void localStarLogin() {
        for (String field : List.of("userId", "userName")) {
            Fixture f = new Fixture();
            f.seedRole("platform-member", "PLATFORM_MEMBER", "", true);
            f.seedRole("platform-admin", "PLATFORM_ADMIN", "PLATFORM_ADMIN", true);
            IdentityService identity = new IdentityService(f.data, f.roles, f.service, null, "simulated", "");
            Map<String, Object> login = identity.login(fields(field, "star", "password", "staragent"));
            Actor actor = (Actor) login.get("actor");
            equal("star", actor.userId(), "完整star登录返回本地固定身份 " + field);
            equal(true, actor.platformAdmin(), "star首次引导管理员不依赖真实bootstrapID配置 " + field);
            equal("平台管理员", actor.displayName(), "完整star登录显示平台管理员 " + field);
            equal(List.of(), actor.orgIds(), "本地管理员不伪造企业部门 " + field);
            equal(1L, f.memory.roleAssignments.values().stream().filter(row -> "platform-admin".equals(row.roleId)).count(),
                    "star通过真实RoleData创建一次管理员分配 " + field);
            String token = (String) login.get("token");
            equal("star", f.memory.sessions.get(digest(token)).userId, "star登录签发绑定本地ID的摘要会话 " + field);
            equal("star", identity.authenticate(token).userId(), "star会话认证读取本地固定身份 " + field);
            RoleAssignmentRow assignment = f.memory.roleAssignments.values().stream()
                    .filter(row -> "platform-admin".equals(row.roleId)).findFirst().orElseThrow();
            f.roles.revoke(assignment.id);
            Actor revoked = (Actor) identity.login(fields(field, "star", "password", "staragent")).get("actor");
            equal(false, revoked.platformAdmin(), "star重复登录不能恢复已撤销管理员 " + field);
            equal("DELETED", f.memory.roleAssignments.get(assignment.id).statusCd, "star管理员分配墓碑保留 " + field);
            equal(1L, f.memory.roleAssignments.values().stream().filter(row -> "platform-admin".equals(row.roleId)).count(),
                    "star撤销后不新增管理员分配 " + field);
            equal(0, f.requests.size(), "star完整登录认证与撤销后再登录均不联网 " + field);
        }
    }

    private static void localStarStatePreservation() {
        Fixture f = new Fixture();
        f.service.refreshUser("star");
        f.data.saveUser("star", "star", null, fields("enabled", false));
        String previous = json(f.memory.users.get("star"));
        rejects(403, () -> f.service.refreshUser("star"), "star后续本地刷新拒绝停用身份");
        equal(previous, json(f.memory.users.get("star")), "star后续刷新不重写既有资料与初始化时间");
        IdentityService identity = new IdentityService(f.data, f.roles, f.service, null, "simulated", "");
        rejects(403, () -> identity.freshActor("star"), "停用star不能发起新执行");
        rejects(403, () -> identity.login(fields("userId", "star", "password", "staragent")), "停用star不能通过登录被重新启用");
        equal(false, f.memory.users.get("star").enabled, "star拒绝登录后仍保持停用");
        check(f.memory.sessions.isEmpty(), "停用star登录不签发会话");
        equal(0, f.requests.size(), "停用star刷新及登录拒绝均不联网");
        Fixture tombstone = new Fixture();
        tombstone.seedUser("star", null);
        tombstone.memory.users.get("star").statusCd = "DELETED";
        previous = json(tombstone.memory.users.get("star"));
        fails(() -> tombstone.service.refreshUser("star"), "star墓碑不能由本地刷新恢复");
        equal(previous, json(tombstone.memory.users.get("star")), "star墓碑与旧资料完整保留");
        equal(0, tombstone.requests.size(), "star墓碑拒绝不回退用户中心");
    }

    private static void localStarSearch() {
        Fixture f = new Fixture();
        for (String field : List.of("userId", "userName")) {
            var first = f.service.searchUsers(new PageRequest(1, 20), "star", field, null);
            equal(List.of("star"), ids(first), "精确star搜索返回本地人员 " + field);
            equal(1L, first.total(), "精确star搜索总数为一个本地用户 " + field);
            var second = f.service.searchUsers(new PageRequest(2, 20), "star", field, null);
            equal(List.of(), second.items(), "精确star搜索第二页为空 " + field);
            equal(1L, second.total(), "精确star后续空页保留本地total " + field);
            var department = f.service.searchUsers(new PageRequest(1, 20), "star", field, CHILD);
            equal(List.of(), department.items(), "无部门star不匹配部门筛选 " + field);
            equal(0L, department.total(), "带部门精确star搜索总数为零 " + field);
        }
        equal(0, f.requests.size(), "精确star搜索及分页部门过滤全不联网");
        check(f.memory.organizations.isEmpty() && f.memory.memberships.isEmpty(), "star搜索不伪造部门或关系");
    }

    private static void localStarReservedUpstream() {
        Fixture f = new Fixture();
        f.seedUser("star", null);
        String previous = f.memory.snapshot();
        f.users = List.of(user(USER_A), user("star", "displayName", "不得覆盖本地管理员", "departmentIds", ""));
        rejects(502, () -> f.service.searchUsers(new PageRequest(1, 20), "ordinary", "displayName", null),
                "普通远端搜索拒绝上游返回保留starID");
        equal(previous, f.memory.snapshot(), "含保留starID的上游页不能覆盖本地资料或半写合法用户");
        f.users = List.of(user("star", "userName", "ordinary-account", "displayName", "不得冒用本地管理员"));
        rejects(502, () -> f.service.loginUser(null, "ordinary-account"), "普通账号远端响应不能冒用保留starID");
        equal(previous, f.memory.snapshot(), "普通账号上游响应不覆盖本地star");
        Fixture ordinary = new Fixture();
        rejects(404, () -> ordinary.service.refreshUser("star-other"), "仅固定star例外，近似ID仍须真实上游存在");
        equal(1, ordinary.requests.size(), "非star身份仍调用用户中心");
        check(ordinary.memory.users.isEmpty() && ordinary.memory.principals.isEmpty(), "非star查无不生成本地回退用户");
    }

    private static void scenario(String name, Runnable work) {
        try { work.run(); }
        catch (Throwable error) {
            failures.add(name + ": " + error.getClass().getSimpleName() + ": " + error.getMessage());
            System.err.println("FAIL " + name + ": " + error.getMessage());
            error.printStackTrace(System.err);
        }
    }

    private static void check(boolean passed, String label) {
        if (!passed) throw new AssertionError(label);
        checks++;
        System.out.println("PASS " + label);
    }

    private static void equal(Object expected, Object actual, String label) {
        if (!Objects.equals(expected, actual)) throw new AssertionError(label + " expected=" + expected + " actual=" + actual);
        check(true, label);
    }

    private static void rejects(int expectedStatus, Runnable work, String label) {
        try { work.run(); throw new AssertionError(label + " 应拒绝"); }
        catch (ApiException error) { equal(expectedStatus, error.status(), label); }
    }

    private static void fails(Runnable work, String label) {
        try { work.run(); throw new AssertionError(label + " 应失败"); }
        catch (RuntimeException expected) { check(true, label); }
    }

    private static List<Object> ids(PageResult<Map<String, Object>> page) {
        return page.items().stream().map(row -> row.get("id")).toList();
    }

    private static Map<String, Object> fields(Object... fields) {
        var result = new LinkedHashMap<String, Object>();
        for (int index = 0; index < fields.length; index += 2) result.put((String) fields[index], fields[index + 1]);
        return result;
    }

    private static Map<String, Object> user(String id, Object... values) {
        var result = fields("userId", id);
        result.putAll(fields(values));
        return result;
    }

    private static Map<String, Object> department(String id, String parent, Object... values) {
        var result = fields("id", id, "parentId", parent, "name", "合成部门-" + id, "state", "1", "deleted", 0);
        result.putAll(fields(values));
        return result;
    }

    private static String json(Object value) {
        try { return JSON.writeValueAsString(value); }
        catch (Exception error) { throw new IllegalStateException(error); }
    }

    private static final class Request implements ClientHttpRequest {
        final ClientRequest source;
        final HttpHeaders headers = new HttpHeaders();
        final MultiValueMap<String, HttpCookie> cookies = new LinkedMultiValueMap<>();
        final Map<String, Object> attributes = new HashMap<>();
        String body = "";
        Request(ClientRequest source) { this.source = source; }
        public HttpMethod getMethod() { return source.method(); }
        public URI getURI() { return source.url(); }
        public HttpHeaders getHeaders() { return headers; }
        public MultiValueMap<String, HttpCookie> getCookies() { return cookies; }
        public Map<String, Object> getAttributes() { return attributes; }
        @SuppressWarnings("unchecked") public <T> T getNativeRequest() { return (T) this; }
        public DataBufferFactory bufferFactory() { return DefaultDataBufferFactory.sharedInstance; }
        public void beforeCommit(java.util.function.Supplier<? extends Mono<Void>> action) { }
        public boolean isCommitted() { return false; }
        public Mono<Void> writeWith(Publisher<? extends DataBuffer> buffers) {
            return DataBufferUtils.join(buffers).doOnNext(buffer -> {
                body = buffer.toString(StandardCharsets.UTF_8);
                DataBufferUtils.release(buffer);
            }).then();
        }
        public Mono<Void> writeAndFlushWith(Publisher<? extends Publisher<? extends DataBuffer>> buffers) {
            return Flux.from(buffers).concatMap(this::writeWith).then();
        }
        public Mono<Void> setComplete() { return Mono.empty(); }
    }

    private record Observed(String path, Map<String, Object> body) { }

    private static final class Fixture {
        final Memory memory = new Memory();
        final PersistenceSupport support = new PersistenceSupport(JSON, memory.mapper(TransactionMapper.class),
                new TransactionTemplate(new MemoryTransactions(memory)));
        final IdentityData data = new IdentityData(memory.mapper(IdentityMapper.class), support);
        final RoleData roles = new RoleData(memory.mapper(RoleMapper.class), support);
        List<Map<String, Object>> users = List.of();
        final Map<Integer, List<Map<String, Object>>> userPages = new LinkedHashMap<>();
        long total = -1;
        List<Map<String, Object>> allDepartments = List.of();
        final Map<String, List<Map<String, Object>>> departments = new LinkedHashMap<>();
        final List<Observed> requests = new ArrayList<>();
        int departmentStatus = 200;
        int httpInsideTransaction;
        final WebClient web = WebClient.builder().exchangeFunction(source -> {
            if (memory.inTransaction) httpInsideTransaction++;
            Request request = new Request(source);
            return source.writeTo(request, ExchangeStrategies.withDefaults()).then(Mono.defer(() -> {
                Map<String, Object> body;
                try { body = JSON.readValue(request.body, new com.fasterxml.jackson.core.type.TypeReference<LinkedHashMap<String, Object>>() {}); }
                catch (Exception error) { return Mono.error(error); }
                String path = source.url().getPath();
                requests.add(new Observed(path, body));
                Object response;
                int status = 200;
                if (path.endsWith("selectPageQuery")) {
                    memory.events.add("HTTP:selectPageQuery");
                    var items = userPages.getOrDefault(body.get("page"), users);
                    response = fields("success", true, "code", 200, "data", items, "total", total < 0 ? items.size() : total);
                } else if (path.endsWith("queryDepartment")) {
                    status = departmentStatus;
                    response = body.containsKey("id") ? departments.getOrDefault(body.get("id"), List.of()) : allDepartments;
                } else return Mono.error(new AssertionError("未知HTTP路径 " + path));
                return Mono.just(ClientResponse.create(HttpStatusCode.valueOf(status))
                        .header(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE).body(json(response)).build());
            }));
        }).build();
        final UserHubService service = new UserHubService(data,
                new UserHubClient(web, null, "https://userhub.invalid", "", "none"), null);

        void seedOrganization(String id, String parent) {
            data.saveOrganization(id, null, null, fields("name", "旧合成部门", "parentId", parent,
                    "type", "DEPARTMENT", "enabled", true, "directoryPresent", true,
                    "syncedAt", "2026-01-01T00:00:00Z", "syncBatch", "synthetic-before"));
            memory.resetCounters();
        }

        void seedUser(String id, String department) {
            data.saveUser(id, id, null, fields("name", "旧的合成姓名", "userName", "probe-old", "enabled", true,
                    "workNo", "SYNTHETIC-OLD", "phone", "synthetic-phone", "email", "synthetic@example.invalid",
                    "profileSyncedAt", "2026-01-01T00:00:00Z", "membershipSyncedAt", "2026-01-01T00:00:00Z",
                    "orgIds", department == null ? List.of() : List.of(department)));
            memory.users.get(id).rolesJson = "[\"PLATFORM_MEMBER\"]";
            memory.resetCounters();
        }

        void seedRole(String id, String code, String systemRole, boolean enabled) {
            RoleRow role = new RoleRow();
            support.initialize(role);
            role.id = id;
            role.code = code;
            role.name = "合成角色-" + id;
            role.systemRole = systemRole;
            role.enabled = enabled;
            memory.roles.put(id, role);
        }
    }

    /** Mapper只模拟本探针用到的SQL；未知方法明确失败，避免默认返回值掩盖缺失覆盖。 */
    private static final class Memory {
        Map<String, PrincipalRow> principals = new LinkedHashMap<>();
        Map<String, UserRow> users = new LinkedHashMap<>();
        Map<String, OrganizationRow> organizations = new LinkedHashMap<>();
        Map<String, UserOrgRow> memberships = new LinkedHashMap<>();
        Map<String, LoginSessionRow> sessions = new LinkedHashMap<>();
        Map<String, RoleRow> roles = new LinkedHashMap<>();
        Map<String, RoleAssignmentRow> roleAssignments = new LinkedHashMap<>();
        final List<String> events = new ArrayList<>();
        boolean inTransaction;
        String failMethod;
        String failId;
        int commits;
        int rollbacks;
        int markMissingCalls;
        int subtreeLookups;

        @SuppressWarnings("unchecked") <T> T mapper(Class<T> type) {
            return (T) Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] {type}, (proxy, method, args) -> {
                String operation = method.getName();
                if (type == RoleMapper.class) return roleCall(operation, args);
                Object value = args == null || args.length == 0 ? null : args[0];
                String id = value instanceof DomainRow row ? row.id : value instanceof String text ? text : null;
                if (operation.equals(failMethod) && (failId == null || Objects.equals(id, failId)))
                    throw new IllegalStateException("synthetic mapper write failure: " + operation);
                return switch (operation) {
                    case "toString" -> "SyntheticIdentityMapper";
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == value;
                    case "lock" -> { if (!inTransaction) throw new AssertionError("事务锁必须在事务内"); yield null; }
                    case "currentSchema" -> "synthetic_identity";
                    case "findPrincipal" -> copy(principals.get(id), PrincipalRow.class);
                    case "insertPrincipal" -> insert(principals, (PrincipalRow) value, PrincipalRow.class);
                    case "updatePrincipal" -> update(principals, (PrincipalRow) value, (Long) args[1], PrincipalRow.class);
                    case "findOrganization" -> copy(organizations.get(id), OrganizationRow.class);
                    case "listOrganizations" -> organizations.values().stream().filter(Memory::validOrganization).map(row -> copy(row, OrganizationRow.class)).toList();
                    case "organizationSubtreeIds" -> subtreeIds(id);
                    case "insertOrganization" -> insert(organizations, (OrganizationRow) value, OrganizationRow.class);
                    case "updateOrganization" -> update(organizations, (OrganizationRow) value, (Long) args[1], OrganizationRow.class);
                    case "markMissingOrganizations" -> markMissing(id);
                    case "findUser" -> {
                        events.add("findUser");
                        yield projectedUser(id);
                    }
                    case "findUserProfile" -> users.get(id);
                    case "deletedDirectoryUsers" -> ((List<String>) value).stream()
                            .filter(key -> users.containsKey(key) && "DELETED".equals(users.get(key).statusCd)).toList();
                    case "deletedDirectoryBranches" -> ((List<String>) value).stream()
                            .filter(this::hasDeletedDepartmentAncestor).toList();
                    case "listUsers" -> users.keySet().stream().filter(key -> "VALID".equals(users.get(key).statusCd) && users.get(key).profileSyncedAt != null).map(this::projectedUser).toList();
                    case "insertUser" -> { requirePrincipal(((UserRow) value).id); yield insert(users, (UserRow) value, UserRow.class); }
                    case "updateUser" -> update(users, (UserRow) value, (Long) args[1], UserRow.class);
                    case "listUserOrgs" -> memberships.values().stream().filter(row -> id.equals(row.userId) && "VALID".equals(row.statusCd)).map(row -> copy(row, UserOrgRow.class)).toList();
                    case "clearUserOrgs" -> clearMemberships(id, (Timestamp) args[1]);
                    case "restoreUserOrg" -> restoreMembership((UserOrgRow) value);
                    case "insertUserOrg" -> insertMembership((UserOrgRow) value);
                    case "findLoginSession" -> copy(sessions.get(id), LoginSessionRow.class);
                    case "insertLoginSession" -> {
                        LoginSessionRow session = (LoginSessionRow) value;
                        if (!users.containsKey(session.userId)) throw new IllegalStateException("synthetic session user foreign key violation");
                        events.add("SESSION:insert");
                        yield insert(sessions, session, LoginSessionRow.class);
                    }
                    default -> throw new UnsupportedOperationException("探针未实现Mapper方法 " + operation);
                };
            });
        }

        private List<String> subtreeIds(String root) {
            subtreeLookups++;
            Set<String> selected = new HashSet<>();
            ArrayDeque<String> pending = new ArrayDeque<>();
            if (validOrganization(organizations.get(root))) pending.add(root);
            while (!pending.isEmpty()) {
                String id = pending.removeFirst();
                if (!selected.add(id)) continue;
                organizations.values().stream().filter(Memory::validOrganization).filter(row -> id.equals(row.parentId)).forEach(row -> pending.add(row.id));
            }
            return selected.stream().sorted().toList();
        }

        private Object roleCall(String operation, Object[] args) {
            return switch (operation) {
                case "find" -> copy(roles.get((String) args[0]), RoleRow.class);
                case "assignments" -> roleAssignments.values().stream().filter(row -> "VALID".equals(row.statusCd)
                        && Objects.equals(args[0], row.roleId) && Objects.equals(args[1], row.subjectType)
                        && Objects.equals(args[2], row.subjectUserId)).map(row -> copy(row, RoleAssignmentRow.class)).toList();
                case "assignment" -> copy(roleAssignments.get((String) args[0]), RoleAssignmentRow.class);
                case "hasAssignmentHistory" -> roleAssignments.values().stream().anyMatch(row -> Objects.equals(args[0], row.roleId)
                        && "USER".equals(row.subjectType) && Objects.equals(args[1], row.subjectUserId));
                case "assigned" -> {
                    RoleAssignmentRow candidate = (RoleAssignmentRow) args[0];
                    yield roleAssignments.values().stream().anyMatch(row -> "VALID".equals(row.statusCd)
                            && Objects.equals(candidate.roleId, row.roleId) && Objects.equals(candidate.subjectType, row.subjectType)
                            && Objects.equals(candidate.subjectUserId, row.subjectUserId) && Objects.equals(candidate.orgScope, row.orgScope));
                }
                case "assign" -> {
                    RoleAssignmentRow row = (RoleAssignmentRow) args[0];
                    if (!inTransaction || !roles.containsKey(row.roleId) || !users.containsKey(row.subjectUserId))
                        throw new IllegalStateException("synthetic role assignment transaction/foreign key violation");
                    events.add("ROLE:assign:" + row.roleId);
                    yield insert(roleAssignments, row, RoleAssignmentRow.class);
                }
                case "revoke" -> {
                    RoleAssignmentRow row = roleAssignments.get((String) args[0]);
                    if (row == null || !"VALID".equals(row.statusCd)) yield 0;
                    row.statusCd = "DELETED";
                    row.version++;
                    yield 1;
                }
                default -> throw new UnsupportedOperationException("探针未实现RoleMapper方法 " + operation);
            };
        }

        private int markMissing(String batch) {
            markMissingCalls++;
            int changed = 0;
            for (OrganizationRow row : organizations.values()) if (row.syncedAt != null && !Objects.equals(batch, row.syncBatch) && "VALID".equals(row.statusCd)) {
                row.directoryPresent = false;
                row.version++;
                changed++;
            }
            return changed;
        }

        private UserRow projectedUser(String id) {
            UserRow row = copy(users.get(id), UserRow.class);
            if (row == null) return null;
            row.orgIdsJson = json(memberships.values().stream()
                    .filter(relation -> id.equals(relation.userId) && "VALID".equals(relation.statusCd)
                            && validOrganization(organizations.get(relation.orgId)))
                    .sorted(Comparator.comparingInt(relation -> relation.ordinal)).map(relation -> relation.orgId).toList());
            if (row.rolesJson == null) row.rolesJson = "[]";
            if (row.capabilitiesJson == null) row.capabilitiesJson = "[]";
            if (row.roleNamesJson == null) row.roleNamesJson = "[]";
            if (!roles.isEmpty()) {
                List<RoleRow> active = roleAssignments.values().stream().filter(assignment -> "VALID".equals(assignment.statusCd)
                        && "USER".equals(assignment.subjectType) && id.equals(assignment.subjectUserId))
                        .map(assignment -> roles.get(assignment.roleId)).filter(role -> role != null && role.enabled && "VALID".equals(role.statusCd)).toList();
                row.rolesJson = json(active.stream().map(role -> role.code).distinct().toList());
                row.platformAdmin = active.stream().anyMatch(role -> "PLATFORM_ADMIN".equals(role.systemRole));
                row.roleNamesJson = json(active.stream().map(role -> fields("code", role.code, "name", role.name)).toList());
            }
            return row;
        }

        private boolean hasDeletedDepartmentAncestor(String id) {
            Set<String> seen = new HashSet<>();
            for (OrganizationRow row = organizations.get(id); row != null && seen.add(row.id); row = organizations.get(row.parentId)) {
                if ("DELETED".equals(row.statusCd)) return true;
            }
            return false;
        }

        private static boolean validOrganization(OrganizationRow row) {
            return row != null && "VALID".equals(row.statusCd) && row.enabled && row.directoryPresent && row.syncedAt != null;
        }

        private int clearMemberships(String id, Timestamp at) {
            int changed = 0;
            for (UserOrgRow row : memberships.values()) if (id.equals(row.userId) && "VALID".equals(row.statusCd)) {
                row.statusCd = "DELETED";
                row.updatedAt = at;
                row.version++;
                changed++;
            }
            return changed;
        }

        private int restoreMembership(UserOrgRow row) {
            String key = row.userId + "/" + row.orgId;
            UserOrgRow previous = memberships.get(key);
            if (previous == null) return 0;
            requireMembership(row);
            UserOrgRow restored = copy(row, UserOrgRow.class);
            restored.version = previous.version + 1;
            restored.createdAt = previous.createdAt;
            memberships.put(key, restored);
            return 1;
        }

        private int insertMembership(UserOrgRow row) {
            requireMembership(row);
            String key = row.userId + "/" + row.orgId;
            if (memberships.putIfAbsent(key, copy(row, UserOrgRow.class)) != null) throw new IllegalStateException("synthetic duplicate membership");
            return 1;
        }

        private void requirePrincipal(String user) {
            if (!principals.containsKey(user)) throw new IllegalStateException("synthetic principal foreign key violation");
        }

        private void requireMembership(UserOrgRow row) {
            if (!users.containsKey(row.userId) || !organizations.containsKey(row.orgId)) throw new IllegalStateException("synthetic user/department foreign key violation");
        }

        private void validateDeferredParents() {
            for (OrganizationRow row : organizations.values()) if (row.parentId != null && !organizations.containsKey(row.parentId))
                throw new IllegalStateException("synthetic deferred parent foreign key violation");
        }

        private static <T extends DomainRow> int insert(Map<String, T> table, T row, Class<T> type) {
            if (table.putIfAbsent(row.id, copy(row, type)) != null) throw new IllegalStateException("synthetic duplicate primary key");
            return 1;
        }

        private static <T extends DomainRow> int update(Map<String, T> table, T row, long version, Class<T> type) {
            T previous = table.get(row.id);
            if (previous == null || previous.version != version) return 0;
            table.put(row.id, copy(row, type));
            return 1;
        }

        private static <T> T copy(T value, Class<T> type) {
            return value == null ? null : JSON.convertValue(value, type);
        }

        private String snapshot() {
            return json(fields("principals", principals, "users", users, "organizations", organizations, "memberships", memberships,
                    "sessions", sessions, "roles", roles, "roleAssignments", roleAssignments));
        }

        private void restore(String snapshot) {
            try {
                var root = JSON.readTree(snapshot);
                principals = restoreTable(root.get("principals"), PrincipalRow.class);
                users = restoreTable(root.get("users"), UserRow.class);
                organizations = restoreTable(root.get("organizations"), OrganizationRow.class);
                memberships = restoreTable(root.get("memberships"), UserOrgRow.class);
                sessions = restoreTable(root.get("sessions"), LoginSessionRow.class);
                roles = restoreTable(root.get("roles"), RoleRow.class);
                roleAssignments = restoreTable(root.get("roleAssignments"), RoleAssignmentRow.class);
            } catch (Exception error) { throw new IllegalStateException(error); }
        }

        private static <T> Map<String, T> restoreTable(com.fasterxml.jackson.databind.JsonNode node, Class<T> type) {
            var result = new LinkedHashMap<String, T>();
            node.properties().forEach(entry -> result.put(entry.getKey(), JSON.convertValue(entry.getValue(), type)));
            return result;
        }

        private void resetCounters() { commits = 0; rollbacks = 0; markMissingCalls = 0; }
    }

    /** 使用Spring真实REQUIRED传播和rollback-only规则，事务提交时检查延迟父外键。 */
    private static final class MemoryTransactions extends AbstractPlatformTransactionManager {
        private final Memory memory;
        private Tx current;
        MemoryTransactions(Memory memory) { this.memory = memory; setRollbackOnCommitFailure(true); }
        private static final class Tx implements SmartTransactionObject {
            boolean active;
            boolean rollbackOnly;
            String snapshot;
            public boolean isRollbackOnly() { return rollbackOnly; }
            public void flush() { }
        }
        protected Object doGetTransaction() { return current == null ? new Tx() : current; }
        protected boolean isExistingTransaction(Object transaction) { return ((Tx) transaction).active; }
        protected void doBegin(Object transaction, TransactionDefinition definition) {
            current = (Tx) transaction;
            current.active = true;
            current.snapshot = memory.snapshot();
            memory.inTransaction = true;
        }
        protected void doCommit(DefaultTransactionStatus status) {
            memory.validateDeferredParents();
            memory.commits++;
        }
        protected void doRollback(DefaultTransactionStatus status) {
            memory.restore(((Tx) status.getTransaction()).snapshot);
            memory.rollbacks++;
        }
        protected void doSetRollbackOnly(DefaultTransactionStatus status) { ((Tx) status.getTransaction()).rollbackOnly = true; }
        protected void doCleanupAfterCompletion(Object transaction) {
            ((Tx) transaction).active = false;
            current = null;
            memory.inTransaction = false;
        }
    }
}
