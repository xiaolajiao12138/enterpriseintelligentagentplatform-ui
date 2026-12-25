package com.shenzhenenergy.newplatform.identity;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.shenzhenenergy.newplatform.core.*;
import com.shenzhenenergy.newplatform.persistence.identity.*;
import com.shenzhenenergy.newplatform.persistence.shared.*;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;
import java.util.stream.IntStream;
import org.apache.ibatis.builder.xml.XMLMapperBuilder;
import org.apache.ibatis.mapping.BoundSql;
import org.apache.ibatis.session.Configuration;
import org.springframework.web.server.ServerWebExchange;

/** 当前Controller/Data与内存Mapper验证；真实MyBatis只解析BoundSql，不执行数据库SQL。 */
public final class OrganizationDirectoryProbe {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String NAMESPACE = "com.shenzhenenergy.newplatform.persistence.identity.IdentityMapper.";
    private static int checks;

    public static void main(String[] args) throws Exception {
        if (args.length == 2 && "--emit-sql".equals(args[0])) { emitSql(Path.of(args[1])); return; }
        Fixture f = new Fixture();
        var first = f.controller.organizations(f.exchange, null, null, null, null).block();
        equal(1, first.page(), "默认第1页");
        equal(13, first.pageSize(), "默认每页13条");
        equal(25L, first.total(), "默认只统计有效根");
        equal(13, first.items().size(), "根超过一页时不全量返回");
        equal(2L, first.totalPages(), "根总页数");
        equal(true, first.items().getFirst().get("hasChildren"), "真实直属节点覆盖上游isLeaf=1");
        equal(List.of(node("root-00", "根0")), first.items().getFirst().get("path"), "根路径只包含自身");
        var second = f.controller.organizations(f.exchange, 2, null, null, null).block();
        equal(12, second.items().size(), "第二页剩余12个根");
        equal("root-13", second.items().getFirst().get("id"), "数据库页偏移传入Mapper");
        equal(25L, second.total(), "第二页总数不变");
        check(first.items().stream().noneMatch(row -> "orphan".equals(row.get("id"))), "失效父下的子节点不重挂为根");

        var children = f.controller.organizations(f.exchange, null, null, null, "root-00").block();
        equal(23L, children.total(), "直属层不计孙节点及失效节点");
        equal(13, children.items().size(), "直属层第一页默认13条");
        equal(20, f.controller.organizations(f.exchange, 1, 20, null, null).block().items().size(), "显式每页20条仍保留");
        check(children.items().stream().allMatch(row -> "root-00".equals(row.get("parentId"))), "直属层不混入非直属记录");
        equal(3, f.controller.organizations(f.exchange, 2, 20, null, "root-00").block().items().size(), "直属层第二页3条");
        var grandchildren = f.controller.organizations(f.exchange, 1, 20, null, "child-00").block();
        equal(1L, grandchildren.total(), "进入子级只取得下一层");
        var leaf = grandchildren.items().getFirst();
        equal(false, leaf.get("hasChildren"), "无有效子节点的叶节点不信任isLeaf=0");
        equal(List.of(node("root-00", "根0"), node("child-00", "同名"), node("grandchild", "同名")), leaf.get("path"), "真实父链从根到自身且不使用fullName");
        equal(List.of(), f.controller.organizations(f.exchange, 1, 20, null, "grandchild").block().items(), "展开叶节点返回空页");
        equal(0L, f.controller.organizations(f.exchange, 1, 20, null, "grandchild").block().total(), "叶节点子级总数为0");

        var search = f.controller.organizations(f.exchange, 2, 5, "同名", null).block();
        equal(25L, search.total(), "无父级文本搜索匹配全目录");
        equal(5, search.items().size(), "全目录搜索仍按页返回");
        equal(5L, search.totalPages(), "全目录搜索总页数");
        var within = f.controller.organizations(f.exchange, 1, 5, "同名", "root-00").block();
        equal(23L, within.total(), "文本加父级只搜索该直属层");
        equal(5, within.items().size(), "直属文本搜索分页");
        equal(25L, f.controller.organizations(f.exchange, null, null, "  ", " ").block().total(), "空白文本与父级归为默认根查询");
        rejects(400, () -> f.controller.organizations(f.exchange, 0, 20, null, null), "非法页码拒绝");
        rejects(400, () -> f.controller.organizations(f.exchange, 1, 101, null, null), "单页超过100拒绝");

        int lookupBefore = f.lookupCalls;
        var selected = f.controller.lookupOrganizations("grandchild,child-00,grandchild,disabled,missing,deleted,unsynced,absent", f.exchange).block();
        equal(List.of("child-00", "grandchild"), ids(selected), "lookup去重且不伪造缺席或失效组织");
        equal(lookupBefore + 1, f.lookupCalls, "lookup仅一次批量Mapper调用");
        equal(List.of(node("root-00", "根0"), node("child-00", "同名"), node("grandchild", "同名")), selected.get(1).get("path"), "lookup带真实路径");
        equal(false, selected.get(1).get("hasChildren"), "lookup带真实子级标记");
        var orphan = f.controller.lookupOrganizations("orphan", f.exchange).block().getFirst();
        equal("inactive-root", orphan.get("parentId"), "失效父外键保持真实关系");
        equal(List.of(node("inactive-root", "失效父"), node("orphan", "孤立的有效子")), orphan.get("path"), "回显路径保留真实停用父的名称");
        int emptyBefore = f.lookupCalls;
        equal(List.of(), f.controller.lookupOrganizations(" ,,,", f.exchange).block(), "空选择返回空数组");
        equal(emptyBefore, f.lookupCalls, "空选择不访问Mapper");
        f.controller.lookupOrganizations(String.join(",", Collections.nCopies(150, "child-00")), f.exchange).block();
        equal(List.of("child-00"), f.selectedIds, "最多100按去重ID计数");
        f.controller.lookupOrganizations(idsText(100), f.exchange).block();
        equal(100, f.selectedIds.size(), "100个字符串ID允许一次批量查找");
        int rejectedBefore = f.lookupCalls;
        rejects(400, () -> f.controller.lookupOrganizations(idsText(101), f.exchange), "101个去重ID拒绝");
        rejects(400, () -> f.controller.lookupOrganizations("x".repeat(241), f.exchange), "过长ID拒绝");
        rejects(400, () -> f.controller.lookupOrganizations(" child-00", f.exchange), "不改写含边界空格的ID");
        equal(rejectedBefore, f.lookupCalls, "非法lookup不访问Mapper");
        rejects(401, () -> f.controller.organizations(exchange(null), null, null, null, null), "组织目录要求认证");
        rejects(401, () -> f.controller.lookupOrganizations("child-00", exchange(null)), "组织回显要求认证");
        f.controller.users(f.exchange, 1, 20, "人员查询", "root-00", null, null, null, "local", null).block();
        equal(new PageRequest(1, 20), f.peoplePage, "人员分页20保持原契约");
        equal(new IdentityListFilter("人员查询", "root-00", null, null), f.peopleFilter, "人员范围只向后端传入选中组织ID");
        f.controller.users(f.exchange, null, null, null, null, null, null, null, "userhub", null).block();
        equal(new PageRequest(1, 20), f.upstreamPage, "人员上游查询省略分页时仍默认20");
        int controllerChecks = checks;
        sqlContracts();
        System.out.println("ORGANIZATION_DIRECTORY_PASSED checks=" + checks
                + " controller_checks=" + controllerChecks + " sql_static_checks=" + (checks - controllerChecks)
                + " controller=IN_MEMORY mapper=SQL_STATIC database=NOT_EXECUTED upstream=NOT_CALLED business_server=NOT_STARTED");
    }

    private static void sqlContracts() throws Exception {
        Configuration config = new Configuration();
        String file = "server/src/main/resources/mapper/identity/IdentityMapper.xml";
        try (var input = Files.newInputStream(Path.of(file))) {
            new XMLMapperBuilder(input, config, file, config.getSqlFragments()).parse();
        }
        for (OrganizationListFilter filter : List.of(new OrganizationListFilter(null, null),
                new OrganizationListFilter(null, "root-00"), new OrganizationListFilter("同名", null),
                new OrganizationListFilter("同名", "root-00"))) {
            var parameters = parameters("filter", filter, "page", new PageRequest(2, 5));
            String query = sql(config, "queryOrganizations", parameters);
            String count = sql(config, "countOrganizations", parameters);
            String queryWhere = query.split("from \\(select \\* from iam_org where ", 2)[1].split(" order by created_at,id limit", 2)[0];
            String countWhere = count.split("from iam_org where ", 2)[1];
            equal(queryWhere, countWhere, "SQL_STATIC 列表与总数共享同条件 " + filter);
            check(queryWhere.contains("enabled and directory_present and synced_at is not null and status_cd='valid'"), "SQL_STATIC 列表排除停用/缺席/未同步/墓碑 " + filter);
            equal(filter.parentId() != null, queryWhere.contains("parent_id=?"), "SQL_STATIC 只在指定父级时限制直属层 " + filter);
            equal(filter.parentId() == null && filter.q() == null, queryWhere.contains("parent_id is null"), "SQL_STATIC 仅默认根查询加IS NULL " + filter);
            equal(filter.q() != null, queryWhere.contains("strpos("), "SQL_STATIC 文本过滤仅按需要出现 " + filter);
            check(query.contains("limit ? offset ?") && !count.contains("limit"), "SQL_STATIC 始终SQL分页且总数不限页 " + filter);
        }
        var page = bound(config, "queryOrganizations", parameters("filter", new OrganizationListFilter(null, null), "page", new PageRequest(2, 5)));
        equal(List.of("page.pageSize", "page.offset"), page.getParameterMappings().stream().map(mapping -> mapping.getProperty()).toList(), "SQL_STATIC 分页使用绑定参数");
        String query = normalize(page);
        check(query.contains("child.parent_id=o.id and child.enabled and child.directory_present and child.synced_at is not null and child.status_cd='valid'"), "SQL_STATIC 子级标记只看有效已同步直属子节点");
        check(!query.contains("child.is_leaf") && !query.contains("child.level"), "SQL_STATIC 子级标记不使用上游层级或叶标记");
        check(query.contains("with recursive ancestors") && query.contains("parent.id=a.parent_id"), "SQL_STATIC 路径只向上追溯当前返回节点");
        check(query.contains("not parent.id::text=any(a.visited)"), "SQL_STATIC 祖先递归防环");
        check(query.contains("parent.synced_at is not null and parent.status_cd='valid'") && !query.contains("parent.enabled"), "SQL_STATIC 路径保留停用父但不暴露未同步/墓碑祖先");
        check(query.contains("select a.id,a.name") && query.contains("order by a.depth desc"), "SQL_STATIC 路径投影仅id/name且根到自身");
        String injection = "x' OR TRUE --";
        var lookup = bound(config, "organizationsByIds", parameters("ids", List.of("child-00", injection)));
        String lookupSql = normalize(lookup);
        check(lookupSql.contains("o.id in ( ? , ? )") && !lookupSql.contains(injection.toLowerCase(Locale.ROOT)), "SQL_STATIC lookup用批量IN绑定而非插值");
        equal(2, lookup.getParameterMappings().size(), "SQL_STATIC lookup只绑定所需两个ID");
        check(lookupSql.contains("where enabled and directory_present and synced_at is not null and status_cd='valid'"), "SQL_STATIC lookup维持有效目录筛选");
        check(!lookupSql.contains("parent_id is null"), "SQL_STATIC lookup不把非根组织过滤掉");
        check(sql(config, "organizationsByIds", parameters("ids", List.of())).contains("and false"), "SQL_STATIC 空ID不回退全目录");
        check(bound(config, "organizationsByIds", parameters("ids", IntStream.range(0, 100).mapToObj(i -> "id-" + i).toList())).getParameterMappings().size() == 100, "SQL_STATIC 100个ID为单条批量SQL");
        for (IdentityListFilter filter : List.of(new IdentityListFilter(null, "root-00", null, null),
                new IdentityListFilter("人员", "root-00", null, true), new IdentityListFilter(null, "root-00", "ROOT_SELF", null),
                new IdentityListFilter("人员", null, null, null))) {
            var params = parameters("filter", filter, "page", new PageRequest(2, 2));
            String people = sql(config, "queryUsers", params);
            String total = sql(config, "countUsers", params);
            String queryWhere = people.split(" from iam_user u where ", 2)[1].split(" order by u.created_at,u.id", 2)[0];
            String countWhere = total.split(" from iam_user u where ", 2)[1];
            equal(queryWhere, countWhere, "SQL_STATIC 人员列表和总数条件一致 " + filter);
            equal(filter.orgId() != null, people.startsWith("with recursive organization_subtree"), "SQL_STATIC 只在组织筛选时展开有效子树 " + filter);
            check(people.contains("limit ? offset ?") && !total.contains("limit ?"), "SQL_STATIC 人员列表SQL分页而总数不限页 " + filter);
            check(queryWhere.contains("u.status_cd='valid' and (u.profile_synced_at is not null or u.profile_source='auth_connector')"), "SQL_STATIC 人员仍排除墓碑和未同步资料 " + filter);
            if (filter.orgId() != null) {
                String scope = people.substring(0, people.indexOf(" select u.id"));
                equal(scope, total.substring(0, total.indexOf(" select count(*)")), "SQL_STATIC 人员和count复用同一递归范围 " + filter);
                check(scope.contains("id=? and enabled and directory_present and synced_at is not null and status_cd='valid'")
                        && scope.contains("child.enabled and child.directory_present and child.synced_at is not null and child.status_cd='valid'"), "SQL_STATIC 起点与每层均校验有效目录 " + filter);
                check(scope.contains(" union ") && !scope.contains("union all"), "SQL_STATIC 子树ID使用UNION去重防环 " + filter);
                check(queryWhere.contains("exists (select 1 from iam_user_org m join organization_subtree selected_org on selected_org.id=m.org_id where m.user_id=u.id and m.status_cd='valid')"), "SQL_STATIC 人员关系EXISTS避免多关系重复 " + filter);
            }
        }
        String subtree = sql(config, "organizationSubtreeIds", parameters("orgId", "root-00"));
        check(subtree.startsWith("with recursive organization_subtree") && subtree.endsWith("select id from organization_subtree order by id"), "SQL_STATIC 远端范围一次SQL只读有效子树ID");
        check(sql(config, "queryUsers", parameters("filter", new IdentityListFilter(null, null, null, null), "page", new PageRequest(1, 20))).contains("g.org_scope='subtree' or array_length(a.path,1)=1"), "SQL_STATIC 原SELF/SUBTREE授权语义保持");
    }

    /** 导出真实XML的BoundSql与固定合成绑定值；供无网络临时PG9.2容器执行。 */
    private static void emitSql(Path output) throws Exception {
        Configuration config = new Configuration();
        String file = "server/src/main/resources/mapper/identity/IdentityMapper.xml";
        try (var input = Files.newInputStream(Path.of(file))) {
            new XMLMapperBuilder(input, config, file, config.getSqlFragments()).parse();
        }
        StringBuilder sql = new StringBuilder("SET standard_conforming_strings=on;\nCREATE SCHEMA organization_directory_probe;\nSET search_path TO organization_directory_probe;\n");
        sql.append("CREATE TABLE iam_org (id varchar(240) PRIMARY KEY,directory_source text DEFAULT 'USERHUB',parent_id varchar(240),name varchar(240),org_type varchar(80),code text,company_id text,company_name text,parent_name text,description text,full_name text,state text,level bigint,is_leaf integer,deleted integer,enabled boolean,directory_present boolean,synced_at timestamp,sync_batch text,status_cd varchar(16),row_version bigint,created_at timestamp,updated_at timestamp);\n");
        sql.append("CREATE TABLE iam_user (id varchar(240) PRIMARY KEY,profile_source text DEFAULT 'USERHUB',last_login_connector_code text,last_login_entry_code text,last_login_at timestamp,display_name text,enabled boolean,user_name text,work_no text,phone text,email text,tel_phone text,sex text,state text,deleted integer,company_ids text,company_names text,position_ids text,position_names text,profile_synced_at timestamp,membership_synced_at timestamp,status_cd text,row_version bigint,created_at timestamp,updated_at timestamp);\n");
        sql.append("CREATE TABLE iam_user_org (user_id varchar(240),org_id varchar(240),ordinal integer,status_cd text);\n");
        sql.append("CREATE TABLE auth_role (id text,code text,name text,enabled boolean,status_cd text,system_role text);\nCREATE TABLE auth_role_assignment (role_id text,subject_type text,subject_user_id text,subject_org_id text,org_scope text,status_cd text);\nCREATE TABLE auth_role_capability (role_id text,capability text,status_cd text);\n");
        sql.append("CREATE TABLE auth_connector (id text,enabled boolean,status_cd text);\nCREATE TABLE auth_external_identity (platform_user_id text,connector_id text,enabled boolean,status_cd text);\n");
        Fixture fixture = new Fixture();
        for (OrganizationRow row : fixture.organizations.values()) {
            sql.append("INSERT INTO iam_org (id,parent_id,name,org_type,full_name,level,is_leaf,enabled,directory_present,synced_at,status_cd,row_version,created_at,updated_at) VALUES (")
                    .append(String.join(",", literal(row.id), literal(row.parentId), literal(row.name), literal(row.orgType), literal(row.fullName), literal(row.level), literal(row.isLeaf), literal(row.enabled), literal(row.directoryPresent), literal(row.syncedAt), literal(row.statusCd), "1", literal(row.createdAt), literal(row.updatedAt))).append(");\n");
        }
        for (SqlPerson person : List.of(
                new SqlPerson("person-root", "匹配人员", List.of("root-00"), true, "VALID", true),
                new SqlPerson("person-child", "普通人员", List.of("child-00"), true, "VALID", true),
                new SqlPerson("person-grand", "匹配人员", List.of("grandchild"), true, "VALID", true),
                new SqlPerson("person-multi", "匹配人员", List.of("root-00", "child-00", "grandchild"), true, "VALID", true),
                new SqlPerson("person-disabled", "停用人员", List.of("child-00"), false, "VALID", true),
                new SqlPerson("person-other", "其他公司", List.of("root-01"), true, "VALID", true),
                new SqlPerson("person-blocked-disabled", "失效链", List.of("blocked-disabled"), true, "VALID", true),
                new SqlPerson("person-blocked-absent", "失效链", List.of("blocked-absent"), true, "VALID", true),
                new SqlPerson("person-blocked-unsynced", "失效链", List.of("blocked-unsynced"), true, "VALID", true),
                new SqlPerson("person-blocked-deleted", "失效链", List.of("blocked-deleted"), true, "VALID", true),
                new SqlPerson("person-deleted", "墓碑人员", List.of("root-00"), true, "DELETED", true),
                new SqlPerson("person-unsynced", "未同步人员", List.of("root-00"), true, "VALID", false),
                new SqlPerson("person-membership-deleted", "已移除关系", List.of("root-00"), true, "VALID", true),
                new SqlPerson("person-cycle", "环目录人员", List.of("cycle-b"), true, "VALID", true))) {
            sql.append("INSERT INTO iam_user (id,display_name,user_name,work_no,enabled,profile_synced_at,status_cd,row_version,created_at,updated_at) VALUES (")
                    .append(String.join(",", literal(person.id()), literal(person.name()), literal(person.id()), literal(person.id()), literal(person.enabled()), person.synced() ? "'2026-11-04 00:00:00'" : "NULL", literal(person.status()), "1", "'2026-11-04 00:00:00'", "'2026-11-04 00:00:00'")).append(");\n");
            int ordinal = 0;
            for (String org : person.orgs()) sql.append("INSERT INTO iam_user_org VALUES (").append(String.join(",", literal(person.id()), literal(org), Integer.toString(ordinal++), literal(person.id().equals("person-membership-deleted") ? "DELETED" : "VALID"))).append(");\n");
        }
        sql.append("INSERT INTO auth_role VALUES ('self','ROOT_SELF','本级角色',TRUE,'VALID',NULL),('subtree','ROOT_SUBTREE','子树角色',TRUE,'VALID',NULL);\nINSERT INTO auth_role_assignment VALUES ('self','ORG',NULL,'root-00','SELF','VALID'),('subtree','ORG',NULL,'root-00','SUBTREE','VALID');\n");
        sql.append("SELECT 'server-version|' || current_setting('server_version');\n");
        for (var scenario : List.of(
                new SqlScenario("roots-first", null, null, 1, 20), new SqlScenario("roots-second", null, null, 2, 20),
                new SqlScenario("roots-default13-first", null, null, 1, 13), new SqlScenario("roots-default13-second", null, null, 2, 13),
                new SqlScenario("children-first", null, "root-00", 1, 20), new SqlScenario("children-second", null, "root-00", 2, 20),
                new SqlScenario("grandchildren", null, "child-00", 1, 20), new SqlScenario("leaf", null, "grandchild", 1, 20),
                new SqlScenario("search-first", "同名", null, 1, 5), new SqlScenario("search-second", "同名", null, 2, 5),
                new SqlScenario("search-direct", "同名", "root-00", 1, 5), new SqlScenario("search-literal", "%_", null, 1, 5))) {
            var params = parameters("filter", new OrganizationListFilter(scenario.q(), scenario.parentId()), "page", new PageRequest(scenario.page(), scenario.size()));
            appendSql(sql, config, scenario.name(), "queryOrganizations", params);
            appendSql(sql, config, scenario.name() + "-count", "countOrganizations", params);
        }
        appendSql(sql, config, "lookup", "organizationsByIds", parameters("ids", List.of("grandchild", "child-00", "disabled", "absent", "unsynced", "deleted", "missing", "orphan")));
        appendSql(sql, config, "lookup-empty", "organizationsByIds", parameters("ids", List.of()));
        appendSql(sql, config, "lookup-injection", "organizationsByIds", parameters("ids", List.of("x' OR TRUE --")));
        for (String org : List.of("root-00", "missing", "disabled", "absent", "unsynced", "deleted", "inactive-root", "cycle-a"))
            appendSql(sql, config, "subtree-" + org, "organizationSubtreeIds", parameters("orgId", org));
        for (PeopleSqlScenario scenario : List.of(
                new PeopleSqlScenario("people-root-first", "root-00", null, null, null, 1, 2),
                new PeopleSqlScenario("people-root-second", "root-00", null, null, null, 2, 2),
                new PeopleSqlScenario("people-root-third", "root-00", null, null, null, 3, 2),
                new PeopleSqlScenario("people-enabled", "root-00", null, null, true, 1, 20),
                new PeopleSqlScenario("people-disabled", "root-00", null, null, false, 1, 20),
                new PeopleSqlScenario("people-search-first", "root-00", "匹配", null, true, 1, 2),
                new PeopleSqlScenario("people-search-second", "root-00", "匹配", null, true, 2, 2),
                new PeopleSqlScenario("people-child", "child-00", null, null, null, 1, 20),
                new PeopleSqlScenario("people-grand", "grandchild", null, null, null, 1, 20),
                new PeopleSqlScenario("people-other", "root-01", null, null, null, 1, 20),
                new PeopleSqlScenario("people-self-role", "root-00", null, "ROOT_SELF", null, 1, 20),
                new PeopleSqlScenario("people-missing", "missing", null, null, null, 1, 20),
                new PeopleSqlScenario("people-invalid", "inactive-root", null, null, null, 1, 20),
                new PeopleSqlScenario("people-cycle", "cycle-a", null, null, null, 1, 20))) {
            var params = parameters("filter", new IdentityListFilter(scenario.q(), scenario.orgId(), scenario.role(), scenario.enabled()), "page", new PageRequest(scenario.page(), scenario.size()));
            appendSql(sql, config, scenario.name(), "queryUsers", params);
            appendSql(sql, config, scenario.name() + "-count", "countUsers", params);
        }
        Files.writeString(output, sql);
        System.out.println("ORGANIZATION_BOUND_SQL_EXPORTED " + output);
    }

    private record SqlScenario(String name, String q, String parentId, int page, int size) { }
    private record SqlPerson(String id, String name, List<String> orgs, boolean enabled, String status, boolean synced) { }
    private record PeopleSqlScenario(String name, String orgId, String q, String role, Boolean enabled, int page, int size) { }

    private static void appendSql(StringBuilder output, Configuration config, String scenario, String query, Map<String, Object> params) {
        BoundSql bound = bound(config, query, params);
        String sql = bound.getSql();
        for (var parameter : bound.getParameterMappings()) {
            String property = parameter.getProperty();
            Object value = bound.hasAdditionalParameter(property) ? bound.getAdditionalParameter(property) : config.newMetaObject(params).getValue(property);
            int marker = sql.indexOf('?');
            if (marker < 0) throw new AssertionError("BoundSql参数数量不符");
            sql = sql.substring(0, marker) + literal(value) + sql.substring(marker + 1);
        }
        output.append("SELECT ").append(literal(scenario + "|")).append(" || row_to_json(result)::text FROM (").append(sql).append(") result;\n");
    }

    private static String literal(Object value) {
        if (value == null) return "NULL";
        if (value instanceof Number || value instanceof Boolean) return value.toString();
        return "'" + value.toString().replace("'", "''") + "'";
    }

    private static final class Fixture {
        final Map<String, OrganizationRow> organizations = new TreeMap<>();
        int lookupCalls;
        List<String> selectedIds = List.of();
        IdentityListFilter peopleFilter;
        PageRequest peoplePage;
        PageRequest upstreamPage;
        final IdentityMapper mapper = (IdentityMapper) Proxy.newProxyInstance(IdentityMapper.class.getClassLoader(), new Class<?>[]{IdentityMapper.class}, (proxy, method, args) -> {
            return switch (method.getName()) {
                case "queryOrganizations" -> filtered((OrganizationListFilter) args[0]).stream().skip(((PageRequest) args[1]).offset()).limit(((PageRequest) args[1]).pageSize()).map(this::project).toList();
                case "countOrganizations" -> (long) filtered((OrganizationListFilter) args[0]).size();
                case "organizationsByIds" -> {
                    lookupCalls++;
                    @SuppressWarnings("unchecked") List<String> ids = (List<String>) args[0];
                    selectedIds = List.copyOf(ids);
                    yield organizations.values().stream().filter(OrganizationDirectoryProbe::valid).filter(row -> ids.contains(row.id)).map(this::project).toList();
                }
                case "findUser" -> user();
                case "queryUsers" -> { peopleFilter = (IdentityListFilter) args[0]; peoplePage = (PageRequest) args[1]; yield List.of(); }
                case "countUsers" -> 0L;
                default -> throw new AssertionError("禁止未授权全目录/单条查询: " + method.getName());
            };
        });
        final IdentityData data = new IdentityData(mapper, new PersistenceSupport(JSON, null, null));
        final IdentityService identities = new IdentityService(data, null, null, null, "simulated", "");
        final ServerWebExchange exchange = exchange(identities.actor("directory-probe"));
        final IdentityController controller = new IdentityController(identities, data, null, new AccessService(null, null, null, identities), new UserHubService(null, null, null) {
            @Override public PageResult<Map<String, Object>> searchUsers(PageRequest page, String q, String searchBy, String orgId, List<String> scopeRoots) { upstreamPage = page; return PageResult.of(page, List.of(), 0); }
        }, new com.shenzhenenergy.newplatform.operations.ManagementAudit(null));

        Fixture() {
            for (int i = 0; i < 25; i++) add("root-%02d".formatted(i), null, "根" + i);
            for (int i = 0; i < 23; i++) add("child-%02d".formatted(i), "root-00", "同名");
            add("grandchild", "child-00", "同名");
            add("other-child", "root-01", "同名");
            add("disabled", "root-00", "停用").enabled = false;
            add("absent", "root-00", "缺席").directoryPresent = false;
            add("unsynced", "root-00", "未同步").syncedAt = null;
            add("deleted", "root-00", "墓碑").statusCd = "DELETED";
            add("disabled-leaf-child", "grandchild", "停用叶子级").enabled = false;
            add("absent-leaf-child", "grandchild", "缺席叶子级").directoryPresent = false;
            add("unsynced-leaf-child", "grandchild", "未同步叶子级").syncedAt = null;
            add("deleted-leaf-child", "grandchild", "墓碑叶子级").statusCd = "DELETED";
            add("inactive-root", null, "失效父").enabled = false;
            add("orphan", "inactive-root", "孤立的有效子");
            for (String invalid : List.of("disabled", "absent", "unsynced", "deleted")) add("blocked-" + invalid, invalid, "失效链下的有效部门");
            add("cycle-a", "cycle-b", "环A");
            add("cycle-b", "cycle-a", "环B");
        }

        OrganizationRow add(String id, String parent, String name) {
            OrganizationRow row = new OrganizationRow();
            row.id = id; row.parentId = parent; row.name = name; row.orgType = id.startsWith("root") || id.equals("child-00") ? "COMPANY" : "DEPARTMENT";
            row.enabled = true; row.directoryPresent = true; row.statusCd = "VALID"; row.version = 1;
            row.syncedAt = row.createdAt = row.updatedAt = Timestamp.from(Instant.parse("2026-11-04T00:00:00Z"));
            row.level = null; row.isLeaf = id.startsWith("root") ? 1 : 0; row.fullName = "不可信上游路径";
            organizations.put(id, row);
            return row;
        }

        List<OrganizationRow> filtered(OrganizationListFilter filter) {
            return organizations.values().stream().filter(OrganizationDirectoryProbe::valid)
                    .filter(row -> filter.parentId() != null ? filter.parentId().equals(row.parentId) : filter.q() != null || row.parentId == null)
                    .filter(row -> filter.q() == null || (row.name + " " + row.id + " " + row.orgType + " " + Objects.toString(row.code, "")).toLowerCase(Locale.ROOT).contains(filter.q().toLowerCase(Locale.ROOT))).toList();
        }

        OrganizationRow project(OrganizationRow row) {
            OrganizationRow result = JSON.convertValue(row, OrganizationRow.class);
            result.syncedAt = row.syncedAt;
            result.hasChildren = organizations.values().stream().anyMatch(child -> valid(child) && row.id.equals(child.parentId));
            List<Map<String, Object>> path = new ArrayList<>();
            Set<String> visited = new HashSet<>();
            OrganizationRow current = row;
            while (current != null && current.syncedAt != null && "VALID".equals(current.statusCd) && visited.add(current.id)) {
                path.addFirst(node(current.id, current.name));
                current = organizations.get(current.parentId == null ? "" : current.parentId);
            }
            try { result.pathJson = JSON.writeValueAsString(path); }
            catch (Exception error) { throw new IllegalStateException(error); }
            return result;
        }
    }

    private static UserRow user() {
        UserRow row = new UserRow(); row.id = "directory-probe"; row.displayName = "合成用户"; row.enabled = true;
        row.statusCd = "VALID"; row.version = 1; row.profileSyncedAt = row.createdAt = row.updatedAt = Timestamp.from(Instant.parse("2026-11-04T00:00:00Z"));
        row.rolesJson = "[\"PLATFORM_MEMBER\"]"; row.orgIdsJson = row.capabilitiesJson = row.roleNamesJson = "[]";
        row.platformAdmin = true;
        return row;
    }

    private static ServerWebExchange exchange(Actor actor) {
        return (ServerWebExchange) Proxy.newProxyInstance(ServerWebExchange.class.getClassLoader(), new Class<?>[]{ServerWebExchange.class}, (proxy, method, args) -> switch (method.getName()) {
            case "getAttribute", "getRequiredAttribute", "getAttributeOrDefault" -> actor;
            case "getAttributes" -> new HashMap<>() { @Override public Object get(Object key) { return actor; } };
            default -> throw new AssertionError("未覆盖的合成Exchange方法: " + method.getName());
        });
    }

    private static boolean valid(OrganizationRow row) { return row != null && row.enabled && row.directoryPresent && row.syncedAt != null && "VALID".equals(row.statusCd); }
    private static Map<String, Object> node(String id, String name) { return Map.of("id", id, "name", name); }
    private static List<Object> ids(List<Map<String, Object>> rows) { return rows.stream().map(row -> row.get("id")).toList(); }
    private static String idsText(int count) { return String.join(",", IntStream.range(0, count).mapToObj(i -> "id-" + i).toList()); }
    private static BoundSql bound(Configuration config, String name, Map<String, Object> params) { return config.getMappedStatement(NAMESPACE + name).getBoundSql(params); }
    private static String normalize(BoundSql sql) { return sql.getSql().replaceAll("\\s+", " ").strip().toLowerCase(Locale.ROOT); }
    private static String sql(Configuration config, String name, Map<String, Object> params) { return normalize(bound(config, name, params)); }
    private static Map<String, Object> parameters(Object... pairs) { Map<String, Object> values = new HashMap<>(); for (int i = 0; i < pairs.length; i += 2) values.put((String) pairs[i], pairs[i + 1]); return values; }
    private static void equal(Object expected, Object actual, String message) { check(Objects.equals(expected, actual), message + " expected=" + expected + " actual=" + actual); }
    private static void check(boolean condition, String message) { checks++; if (!condition) throw new AssertionError(message); }
    private static void rejects(int status, Runnable work, String message) {
        try { work.run(); throw new AssertionError(message + " 未拒绝"); }
        catch (ApiException error) { equal(status, error.status(), message); }
    }
}
