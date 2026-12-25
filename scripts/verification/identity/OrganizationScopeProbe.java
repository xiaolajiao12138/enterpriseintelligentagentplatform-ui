package com.shenzhenenergy.newplatform.identity;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.shenzhenenergy.newplatform.assets.ResourceService;
import com.shenzhenenergy.newplatform.core.*;
import com.shenzhenenergy.newplatform.operations.OperationsQueryService;
import com.shenzhenenergy.newplatform.persistence.access.*;
import com.shenzhenenergy.newplatform.persistence.identity.*;
import com.shenzhenenergy.newplatform.persistence.operations.*;
import com.shenzhenenergy.newplatform.persistence.shared.PersistenceSupport;
import java.lang.reflect.*;
import java.nio.file.*;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;
import org.apache.ibatis.builder.xml.XMLMapperBuilder;
import org.apache.ibatis.mapping.BoundSql;
import org.apache.ibatis.session.Configuration;
import org.springframework.web.server.ServerWebExchange;

/** 实际Controller/Access/Operations/Resource源码；Mapper与上游仅作无服务替身，SQL另导出实跑。 */
public final class OrganizationScopeProbe {
    private static int checks;
    private static final List<String> failures = new ArrayList<>();
    private static final Timestamp AT = Timestamp.from(Instant.parse("2026-11-04T00:00:00Z"));
    public static void main(String[] args) throws Exception {
        if (args.length == 2 && args[0].equals("--emit-sql")) { emitSql(Path.of(args[1])); return; }
        run("目录服务端范围", OrganizationScopeProbe::directory);
        run("默认本地人员服务端范围", () -> defaultPeople("local"));
        run("默认远端人员服务端范围", () -> defaultPeople("userhub"));
        run("组织及人员入口拒绝越界", OrganizationScopeProbe::entryPoints);
        run("有效组织链及授权/私人隔离", OrganizationScopeProbe::access);
        run("运营所有出口", OrganizationScopeProbe::operations);
        run("资源显式原组织", OrganizationScopeProbe::resources);
        if (!failures.isEmpty()) throw new AssertionError(String.join("\n", failures));
        System.out.println("ORGANIZATION_SCOPE_PASSED checks=" + checks + " service=ACTUAL_SOURCE mapper=IN_MEMORY sql=EXPORTED_SEPARATELY database=NOT_EXECUTED upstream=NOT_CALLED");
    }
    private static void defaultPeople(String source) {
        Fixture f = new Fixture();
        for (Actor actor : List.of(actor(false,"a"), actor(false), actor(false,"a","aa","b"), actor(false,"disabled"), actor(true))) {
            f.controller.users(exchange(actor),2,2,"人员",null,null,null,null,source,null).block();
            equal(actor.admin() ? null : actor.orgIds(), source.equals("local") ? roots(f.peopleFilter) : f.upstreamRoots,
                    "未选组织的"+source+"人员范围只能来自可信Actor");
            if (source.equals("local")) {
                equal(f.peopleFilter, f.peopleCountFilter, "人员列表count使用相同许可范围");
                equal(new PageRequest(2,2), f.peoplePage, "许可范围人员在DB分页");
            }
        }
        f.controller.users(exchange(actor(false,"a")),null,null,null,null,null,null,null,"local",null).block();
        equal(List.of("a"), roots(f.peopleFilter), "省略分页也传服务端范围且保留数组契约");
        equal(null, f.peoplePage, "省略分页不强制分页");
    }
    private static void directory() {
        Fixture f = new Fixture();
        for (Actor actor : List.of(actor(false,"a"), actor(false), actor(false,"a","aa","b"), actor(false,"disabled"))) {
            f.controller.organizations(exchange(actor),2,2,"部门",null).block();
            equal(actor.orgIds(), roots(f.filter), "目录范围只能来自Actor，多归属/空/失效根原样交SQL");
            equal("部门", f.filter.q(), "q保留");
            equal(f.filter, f.countFilter, "列表count使用相同scope");
            equal(new PageRequest(2,2), f.page, "分页交数据库");
        }
        f.controller.organizations(exchange(actor(true)),null,null,null,null).block();
        equal(null, roots(f.filter), "只有可信管理员不限制");
        f.controller.organizations(exchange(actor(false,"a")),1,13,null,null).block();
        equal(List.of("a"), roots(f.filter), "非物理根归属传服务端根");
        f.controller.organizations(exchange(actor(false,"a")),1,13,"部门","aa").block();
        equal("aa", f.filter.parentId(), "q和直属父条件同时保留");
    }
    private static void entryPoints() {
        Fixture f = new Fixture(); Actor ordinary = actor(false,"a");
        for (String outside : List.of("company-a","b","x","company-b","disabled","under-disabled","missing")) {
            int before = f.calls;
            denied(() -> f.controller.lookupOrganizations("a,"+outside,exchange(ordinary)).block(), "lookup拒绝混入范围外"+outside);
            denied(() -> f.controller.organizations(exchange(ordinary),1,13,null,outside).block(), "parent拒绝"+outside);
            for (String source : List.of("local","userhub")) denied(() -> f.controller.users(exchange(ordinary),1,20,null,outside,null,null,null,source,null).block(), "人员显式org拒绝"+source+outside);
            equal(before, f.calls, "拒绝必须发生在目录/人员/上游查询前");
        }
        for (String inside : List.of("a","aa","aaa")) {
            f.controller.lookupOrganizations(inside,exchange(ordinary)).block();
            f.controller.users(exchange(ordinary),1,20,null,inside,null,null,null,"local",null).block();
        }
        f.controller.users(exchange(actor(false)),1,20,null,null,null,null,null,"local",null).block();
        equal(null, f.peopleFilter.orgId(), "未选组织不伪造组织筛选");
        equal(List.of(), roots(f.peopleFilter), "空归属人员目录必须空范围");
        denied(() -> f.controller.lookupOrganizations("a",exchange(actor(false))).block(), "无归属lookup拒绝");
        f.controller.lookupOrganizations("company-b,missing,disabled",exchange(actor(true))).block();
        equal(List.of("company-b","missing","disabled"), f.lookupIds, "管理员保留全目录lookup过滤语义");
    }
    private static void access() {
        Fixture f = new Fixture(); Actor ordinary = actor(false,"a");
        for (String org : List.of("a","aa","aaa")) {
            equal(true, f.access.canManageSubject(ordinary,"ORG",org), "本级子孙可授权");
            f.access.requireTransfer(ordinary,List.of(),List.of("USE"),"ORG",org);
        }
        for (String org : List.of("company-a","b","x","disabled","absent","unsynced","deleted","under-disabled","under-absent","under-unsynced","under-deleted","missing"))
            denied(() -> f.access.requireTransfer(ordinary,List.of(),List.of("USE"),"ORG",org), "授权不能伪造范围"+org);
        for (String root : List.of("disabled","absent","unsynced","deleted","missing")) equal(false,f.access.canManageSubject(actor(false,root),"ORG",root),"失效根不可选");
        equal(true,f.access.canManageSubject(actor(false,"a","b"),"ORG","bb"),"多归属并集");
        denied(() -> f.access.requireOwner(actor(true),"someone-else"), "管理员不越过私人内容");
    }
    private static void operations() throws Exception {
        Fixture f = new Fixture(); OperationsQueryService service = operationsService(f);
        for (String org : List.of("company-a","b","x","under-disabled","missing")) {
            OperationsQueryService.Filter filter = filter(org);
            for (Runnable endpoint : endpoints(service,actor(false,"a"),filter)) denied(endpoint,"运营入口拒绝伪造org="+org);
        }
        for (Actor actor : List.of(actor(false,"a"),actor(true))) {
            for (Runnable endpoint : endpoints(service,actor,filter("aa"))) endpoint.run();
            equal(actor.admin()?null:actor.userId(), f.operationsFilter.principalId,"运营仍限本人principal");
            equal("aa",f.operationsFilter.orgId,"许可org筛选保留");
        }
        denied(() -> service.ledger(actor(false),filter("a")),"无组织运营显式筛选拒绝");
        service.ledger(actor(false),filter(""));
        equal("employee",f.operationsFilter.principalId,"无组织不扩张本人范围");
    }
    private static List<Runnable> endpoints(OperationsQueryService s,Actor a,OperationsQueryService.Filter f) {
        return List.of(() -> s.traces(a,f),() -> s.traces(a,f,new PageRequest(1,2)),() -> s.audits(a,f,false),() -> s.audits(a,f,true,new PageRequest(1,2)),() -> s.csv(a,f),() -> s.ledger(a,f),() -> s.ledger(a,f,new PageRequest(1,2)),() -> s.overview(a,f));
    }
    private static OperationsQueryService operationsService(Fixture f) throws Exception {
        // 基线仍只有三参构造器，用同一探针证明旧实现越界；当前实现必须注入真实AccessService。
        try { return OperationsQueryService.class.getConstructor(OperationsData.class,OperationsMapper.class,PersistenceSupport.class,AccessService.class).newInstance(new OperationsData(f.operationsMapper,f.support),f.operationsMapper,f.support,f.access); }
        catch (NoSuchMethodException baseline) { return OperationsQueryService.class.getConstructor(OperationsData.class,OperationsMapper.class,PersistenceSupport.class).newInstance(new OperationsData(f.operationsMapper,f.support),f.operationsMapper,f.support); }
    }
    private static void resources() throws Exception {
        Fixture f = new Fixture(); ResourceService service = new ResourceService(null,null,f.data,f.access,null,null,null,null);
        Map<String,Object> previous = Map.of("type","MODEL","name","合成资源","ownerOrgId","b");
        Method validated = ResourceService.class.getDeclaredMethod("validated",Actor.class,String.class,Map.class,Map.class); validated.setAccessible(true);
        denied(() -> invoke(validated,service,actor(false,"a"),"r",Map.of("ownerOrgId","b"),previous),"显式提交旧的越界组织仍拒绝");
        equal("b",((Map<?,?>)invoke(validated,service,actor(false,"a"),"r",Map.of("name","更新名称"),previous)).get("ownerOrgId"),"省略组织继承历史值不额外拒绝");
        for (String org : List.of("a","aa","aaa")) equal(org,service.previewCreation(actor(false,"a"),Map.of("type","MODEL","name","合成资源","ownerOrgId",org)).get("ownerOrgId"),"资源许可组织");
        denied(() -> service.previewCreation(actor(false,"a"),Map.of("type","MODEL","name","资源","ownerOrgId","b")),"资源新建拒绝越界");
        equal("",service.previewCreation(actor(false),Map.of("type","MODEL","name","无组织资源")).get("ownerOrgId"),"空组织沿用契约");
    }
    private static OperationsQueryService.Filter filter(String org) { return OperationsQueryService.Filter.of(Map.of("orgId",org)); }
    private static Object roots(Object filter) { try { return filter.getClass().getMethod("scopeRoots").invoke(filter); } catch (NoSuchMethodException old) { return null; } catch(Exception e) { throw new AssertionError(e); } }
    private static Object invoke(Method method,Object target,Object... args) { try { return method.invoke(target,args); } catch(InvocationTargetException e) { if(e.getCause() instanceof RuntimeException r)throw r; throw new AssertionError(e.getCause()); } catch(Exception e){throw new AssertionError(e);} }
    private static Actor actor(boolean admin,String... roots) { return new Actor("employee","合成人员",List.of(roots),List.of("ADMIN"),List.of("RESOURCE_CREATE","AUTHORIZATION_ASSIGN"),admin,Map.of(),"",""); }
    private static ServerWebExchange exchange(Actor actor) { return (ServerWebExchange)Proxy.newProxyInstance(ServerWebExchange.class.getClassLoader(),new Class<?>[]{ServerWebExchange.class},(p,m,a)-> { if(m.getName().equals("getAttribute"))return actor; throw new AssertionError(m.getName()); }); }
    private static final class Fixture {
        final Map<String,OrganizationRow> orgs = organizations();
        final PersistenceSupport support = new PersistenceSupport(new ObjectMapper(),null,null);
        int calls; OrganizationListFilter filter,countFilter; PageRequest page,peoplePage; IdentityListFilter peopleFilter,peopleCountFilter; List<String> upstreamRoots,lookupIds; OperationsFilter operationsFilter;
        final IdentityMapper mapper = proxy(IdentityMapper.class,(method,args)->switch(method) {
            case "queryOrganizations" -> { calls++;filter=(OrganizationListFilter)args[0];page=(PageRequest)args[1];yield List.of(); }
            case "countOrganizations" -> { calls++;countFilter=(OrganizationListFilter)args[0];yield 0L; }
            case "organizationsByIds" -> { calls++;lookupIds=((List<?>)args[0]).stream().map(String.class::cast).toList();yield List.of(); }
            case "queryUsers" -> { calls++;peopleFilter=(IdentityListFilter)args[0];peoplePage=(PageRequest)args[1];yield List.of(); }
            case "countUsers" -> { calls++;peopleCountFilter=(IdentityListFilter)args[0];yield 0L; }
            case "findOrganization" -> orgs.get((String)args[0]);
            default -> throw new AssertionError(method);
        });
        final IdentityData data = new IdentityData(mapper,support);
        final IdentityService identities = new IdentityService(data,null,null,null,"simulated","") { @Override public Actor current(Actor supplied){return supplied;} };
        final AccessMapper accessMapper = proxy(AccessMapper.class,(method,args)-> {
            if (!method.equals("isDescendant"))throw new AssertionError(method);
            String org=(String)args[0],root=(String)args[1];Set<String> seen=new HashSet<>();
            while(org!=null&&seen.add(org)){OrganizationRow row=orgs.get(org);if(!valid(row))return false;if(org.equals(root))return true;org=row.parentId;}return false;
        });
        final AccessService access = new AccessService(new AccessData(accessMapper,support),null,null,identities);
        final UserHubService upstream = new UserHubService(null,null,null) {
            @Override public PageResult<Map<String,Object>> searchUsers(PageRequest page,String q,String searchBy,String orgId) { calls++;upstreamRoots=null;return PageResult.of(page,List.of(),0); }
            public PageResult<Map<String,Object>> searchUsers(PageRequest page,String q,String searchBy,String orgId,List<String> scopeRoots) { calls++;upstreamRoots=scopeRoots;return PageResult.of(page,List.of(),0); }
        };
        final IdentityController controller = new IdentityController(identities,data,null,access,upstream,new com.shenzhenenergy.newplatform.operations.ManagementAudit(null));
        final OperationsMapper operationsMapper = proxy(OperationsMapper.class,(method,args)-> {
            if(args!=null&&args.length>0&&args[0] instanceof OperationsFilter f)operationsFilter=f;
            return switch(method) { case "queryTraces","queryAudits","queryUsage","usageTrend","usageRanking" -> List.of();case "countTraces","countAudits","countUsage" -> 0L;case "usageSummary" -> new UsageAggregateRow();default -> throw new AssertionError(method); };
        });
    }
    private interface Call { Object apply(String method,Object[] args); }
    private static <T>T proxy(Class<T> type,Call call){return type.cast(Proxy.newProxyInstance(type.getClassLoader(),new Class<?>[]{type},(p,m,a)->call.apply(m.getName(),a)));}
    private static Map<String,OrganizationRow> organizations() {
        Map<String,OrganizationRow> rows=new LinkedHashMap<>();
        String[][] nodes={{"company-a",""},{"a","company-a"},{"aa","a"},{"aaa","aa"},{"b","company-a"},{"bb","b"},{"company-b",""},{"x","company-b"},{"disabled","a"},{"under-disabled","disabled"},{"absent","a"},{"under-absent","absent"},{"unsynced","a"},{"under-unsynced","unsynced"},{"deleted","a"},{"under-deleted","deleted"}};
        for(String[] n:nodes){OrganizationRow row=new OrganizationRow();row.id=n[0];row.parentId=n[1].isEmpty()?null:n[1];row.name="部门"+row.id;row.orgType="DEPARTMENT";row.enabled=!row.id.equals("disabled");row.directoryPresent=!row.id.equals("absent");row.syncedAt=row.id.equals("unsynced")?null:AT;row.statusCd=row.id.equals("deleted")?"DELETED":"VALID";row.version=1;row.createdAt=row.updatedAt=AT;rows.put(row.id,row);}return rows;
    }
    private static boolean valid(OrganizationRow row){return row!=null&&row.enabled&&row.directoryPresent&&row.syncedAt!=null&&"VALID".equals(row.statusCd);}
    private static void denied(Runnable work,String message){try{work.run();throw new AssertionError(message+" 未拒绝");}catch(ApiException e){equal(403,e.status(),message);equal("PERMISSION_DENIED",e.code(),message+"错误码");}}
    private static void equal(Object expected,Object actual,String message){checks++;if(!Objects.equals(expected,actual))throw new AssertionError(message+" expected="+expected+" actual="+actual);}
    private static void run(String name,Checked work){try{work.run();}catch(Throwable e){failures.add(name+": "+e);}}
    private interface Checked {void run() throws Exception;}
    /** 导出实际XML的BoundSql和PG9.2可执行断言，不在本探针连接数据库。 */
    private static void emitSql(Path output) throws Exception {
        Configuration config = new Configuration();
        String file="server/src/main/resources/mapper/identity/IdentityMapper.xml";
        try(var input=Files.newInputStream(Path.of(file))){new XMLMapperBuilder(input,config,file,config.getSqlFragments()).parse();}
        StringBuilder sql=new StringBuilder("SET standard_conforming_strings=on;\nSET statement_timeout='5s';\nCREATE SCHEMA organization_scope_probe;\nSET search_path TO organization_scope_probe;\n");
        sql.append("CREATE TABLE iam_org (id varchar(240) PRIMARY KEY,parent_id varchar(240),name varchar(240),org_type varchar(80),code text,company_id text,company_name text,parent_name text,description text,full_name text,state text,level bigint,is_leaf integer,deleted integer,enabled boolean,directory_present boolean,synced_at timestamp,sync_batch text,status_cd varchar(16),row_version bigint,created_at timestamp,updated_at timestamp);\n");
        for(OrganizationRow row:organizations().values())sql.append("INSERT INTO iam_org (id,parent_id,name,org_type,enabled,directory_present,synced_at,status_cd,row_version,created_at,updated_at) VALUES (").append(String.join(",",literal(row.id),literal(row.parentId),literal(row.name),literal(row.orgType),literal(row.enabled),literal(row.directoryPresent),literal(row.syncedAt),literal(row.statusCd),"1",literal(AT),literal(AT))).append(");\n");
        List<SqlScenario> scenarios=new ArrayList<>(List.of(
            new SqlScenario("admin-roots",null,null,null,1,13,List.of("company-a","company-b"),2),
            new SqlScenario("own-nonphysical-root",List.of("a"),null,null,1,13,List.of("a"),1),
            new SqlScenario("overlapping-forest",List.of("a","aa","b"),null,null,1,13,List.of("a","b"),2),
            new SqlScenario("overlapping-search",List.of("a","aa","b"),"部门",null,1,13,List.of("a","aa","aaa","b","bb"),5),
            new SqlScenario("search-first",List.of("a"),"部门",null,1,2,List.of("a","aa"),3),
            new SqlScenario("search-second",List.of("a"),"部门",null,2,2,List.of("aaa"),3),
            new SqlScenario("search-q",List.of("a"),"aaa",null,1,13,List.of("aaa"),1),
            new SqlScenario("parent-direct",List.of("a"),null,"a",1,13,List.of("aa"),1),
            new SqlScenario("q-and-parent",List.of("a"),"aaa","a",1,13,List.of(),0),
            new SqlScenario("parent-grandchild",List.of("a"),"部门","aa",1,13,List.of("aaa"),1),
            new SqlScenario("empty-default",List.of(),null,null,1,13,List.of(),0),
            new SqlScenario("empty-search",List.of(),"部门",null,1,13,List.of(),0),
            new SqlScenario("invalid-and-valid-roots",List.of("disabled","a"),"部门",null,1,13,List.of("a","aa","aaa"),3),
            new SqlScenario("literal-injection",List.of("a"),"x' OR TRUE --",null,1,13,List.of(),0),
            new SqlScenario("same-subtree-root",List.of("aa"),null,null,1,13,List.of("aa"),1)));
        for(String root:List.of("disabled","absent","unsynced","deleted","missing"))scenarios.add(new SqlScenario("invalid-root-"+root,List.of(root),"部门",null,1,13,List.of(),0));
        int index=0;
        for(SqlScenario scenario:scenarios){
            OrganizationListFilter filter=OrganizationListFilter.class.getConstructor(String.class,String.class,List.class).newInstance(scenario.q(),scenario.parent(),scenario.roots());
            Map<String,Object> params=new HashMap<>();params.put("filter",filter);params.put("page",new PageRequest(scenario.page(),scenario.size()));
            String query=render(config,"queryOrganizations",params),count=render(config,"countOrganizations",params),table="scope_result_"+index++;
            sql.append("CREATE TEMP TABLE ").append(table).append(" AS ").append(query).append(";\n");
            sql.append("DO $probe$ BEGIN IF COALESCE((SELECT string_agg(id,',' ORDER BY id) FROM ").append(table).append("),'') <> ").append(literal(String.join(",",scenario.ids()))).append(" THEN RAISE EXCEPTION ").append(literal("scope IDs failed: "+scenario.name())).append("; END IF; IF (").append(count).append(") <> ").append(scenario.total()).append(" THEN RAISE EXCEPTION ").append(literal("scope count failed: "+scenario.name())).append("; END IF; END $probe$;\n");
            if(scenario.name().equals("same-subtree-root"))sql.append("DO $probe$ BEGIN IF NOT EXISTS (SELECT 1 FROM ").append(table).append(" WHERE position('company-a' in pathjson)>0 AND position('a' in pathjson)>0) THEN RAISE EXCEPTION 'true ancestor path lost'; END IF; END $probe$;\n");
            sql.append("SELECT ").append(literal("SQL_SCOPE_PASS|"+scenario.name())).append(";\n");
        }
        int peopleScenarios=appendPeopleSql(sql,config);
        sql.append("SELECT 'ORGANIZATION_SCOPE_SQL_PASSED scenarios=").append(scenarios.size()+peopleScenarios).append(" version=' || current_setting('server_version');\n");
        Files.writeString(output,sql);System.out.println("ORGANIZATION_SCOPE_BOUND_SQL_EXPORTED scenarios="+scenarios.size()+" path="+output);
    }
    private static int appendPeopleSql(StringBuilder sql,Configuration config) throws Exception {
        sql.append("CREATE TABLE iam_user (id varchar(240) PRIMARY KEY,display_name text,enabled boolean,user_name text,work_no text,phone text,email text,tel_phone text,sex text,state text,deleted integer,company_ids text,company_names text,position_ids text,position_names text,profile_synced_at timestamp,membership_synced_at timestamp,status_cd text,row_version bigint,created_at timestamp,updated_at timestamp);\nCREATE TABLE iam_user_org (user_id varchar(240),org_id varchar(240),ordinal integer,status_cd text);\nCREATE TABLE auth_role (id text,code text,name text,enabled boolean,status_cd text,system_role text);\nCREATE TABLE auth_role_assignment (role_id text,subject_type text,subject_user_id text,subject_org_id text,org_scope text,status_cd text);\nCREATE TABLE auth_role_capability (role_id text,capability text,status_cd text);\n");
        Map<String,List<String>> people=new LinkedHashMap<>();
        for(String org:List.of("a","aa","aaa","b","bb","x","under-disabled","under-absent","under-unsynced","under-deleted","disabled"))people.put("p-"+org,List.of(org));
        people.put("p-multi",List.of("a","aa","aaa"));people.put("p-inactive-user",List.of("a"));
        people.put("p-deleted-user",List.of("a"));people.put("p-unsynced-user",List.of("a"));people.put("p-deleted-membership",List.of("a"));people.put("star",List.of());
        for(var person:people.entrySet()) {
            String id=person.getKey();
            sql.append("INSERT INTO iam_user (id,display_name,user_name,work_no,enabled,profile_synced_at,status_cd,row_version,created_at,updated_at) VALUES (").append(String.join(",",literal(id),literal(id),literal(id),literal(id),literal(!id.equals("p-inactive-user")),id.equals("p-unsynced-user")?"NULL":literal(AT),literal(id.equals("p-deleted-user")?"DELETED":"VALID"),"1",literal(AT),literal(AT))).append(");\n");
            int ordinal=0;for(String org:person.getValue())sql.append("INSERT INTO iam_user_org VALUES (").append(String.join(",",literal(id),literal(org),Integer.toString(ordinal++),literal(id.equals("p-deleted-membership")?"DELETED":"VALID"))).append(");\n");
        }
        sql.append("INSERT INTO auth_role VALUES ('self','ROOT_SELF','本级角色',TRUE,'VALID',NULL),('subtree','ROOT_SUBTREE','子树角色',TRUE,'VALID',NULL);\nINSERT INTO auth_role_assignment VALUES ('self','ORG',NULL,'a','SELF','VALID'),('subtree','ORG',NULL,'a','SUBTREE','VALID');\n");
        List<String> own=List.of("p-a","p-aa","p-aaa","p-inactive-user","p-multi");
        List<PeopleScenario> scenarios=new ArrayList<>(List.of(
            new PeopleScenario("admin-default",null,null,null,null,null,1,100,people.keySet().stream().filter(id->!Set.of("p-deleted-user","p-unsynced-user").contains(id)).sorted().toList(),15),
            new PeopleScenario("own-default",List.of("a"),null,null,null,null,1,20,own,5),
            new PeopleScenario("own-page-first",List.of("a"),null,null,null,null,1,2,List.of("p-a","p-aa"),5),
            new PeopleScenario("own-page-second",List.of("a"),null,null,null,null,2,2,List.of("p-aaa","p-inactive-user"),5),
            new PeopleScenario("own-page-third",List.of("a"),null,null,null,null,3,2,List.of("p-multi"),5),
            new PeopleScenario("overlapping-union",List.of("a","aa","b","a"),null,null,null,null,1,20,List.of("p-a","p-aa","p-aaa","p-b","p-bb","p-inactive-user","p-multi"),7),
            new PeopleScenario("invalid-valid-union",List.of("disabled","missing","a"),null,null,null,null,1,20,own,5),
            new PeopleScenario("selected-child",List.of("a"),"aa",null,null,null,1,20,List.of("p-aa","p-aaa","p-multi"),3),
            new PeopleScenario("empty-default",List.of(),null,null,null,null,1,20,List.of(),0),
            new PeopleScenario("default-search",List.of("a"),null,"p-aaa",null,null,1,20,List.of("p-aaa"),1),
            new PeopleScenario("default-enabled",List.of("a"),null,null,null,true,1,20,List.of("p-a","p-aa","p-aaa","p-multi"),4),
            new PeopleScenario("default-self-role",List.of("a"),null,null,"ROOT_SELF",null,1,20,List.of("p-a","p-inactive-user","p-multi"),3),
            new PeopleScenario("default-subtree-role",List.of("a"),null,null,"ROOT_SUBTREE",null,1,20,own,5)));
        for(String root:List.of("disabled","absent","unsynced","deleted","missing"))scenarios.add(new PeopleScenario("invalid-"+root,List.of(root),null,null,null,null,1,20,List.of(),0));
        int i=0;for(PeopleScenario s:scenarios) {
            IdentityListFilter filter;
            try {filter=IdentityListFilter.class.getConstructor(String.class,String.class,String.class,Boolean.class,List.class).newInstance(s.q,s.org,s.role,s.enabled,s.roots);}
            catch(NoSuchMethodException baseline){filter=new IdentityListFilter(s.q,s.org,s.role,s.enabled);}
            Map<String,Object> params=new HashMap<>();params.put("filter",filter);params.put("page",new PageRequest(s.page,s.size));
            String table="people_scope_result_"+i++;
            sql.append("CREATE TEMP TABLE ").append(table).append(" AS ").append(render(config,"queryUsers",params)).append(";\n");
            sql.append("DO $probe$ BEGIN IF COALESCE((SELECT string_agg(id,',' ORDER BY id) FROM ").append(table).append("),'') <> ").append(literal(String.join(",",s.ids))).append(" THEN RAISE EXCEPTION ").append(literal("people IDs failed: "+s.name)).append("; END IF; IF (").append(render(config,"countUsers",params)).append(") <> ").append(s.total).append(" THEN RAISE EXCEPTION ").append(literal("people count failed: "+s.name)).append("; END IF; END $probe$;\nSELECT ").append(literal("SQL_PEOPLE_SCOPE_PASS|"+s.name)).append(";\n");
        }
        return scenarios.size();
    }
    private record PeopleScenario(String name,List<String> roots,String org,String q,String role,Boolean enabled,int page,int size,List<String> ids,long total){}
    private record SqlScenario(String name,List<String> roots,String q,String parent,int page,int size,List<String> ids,long total){}
    private static String render(Configuration config,String statement,Map<String,Object> params){
        BoundSql bound=config.getMappedStatement("com.shenzhenenergy.newplatform.persistence.identity.IdentityMapper."+statement).getBoundSql(params);
        String sql=bound.getSql();
        for(var mapping:bound.getParameterMappings()){
            String property=mapping.getProperty();Object value=bound.hasAdditionalParameter(property)?bound.getAdditionalParameter(property):config.newMetaObject(params).getValue(property);
            int marker=sql.indexOf('?');if(marker<0)throw new AssertionError("BoundSql parameters mismatch");sql=sql.substring(0,marker)+literal(value)+sql.substring(marker+1);
        }
        return sql;
    }
    private static String literal(Object value){if(value==null)return "NULL";if(value instanceof Boolean||value instanceof Number)return value.toString();return "'"+value.toString().replace("'","''")+"'";}

}
