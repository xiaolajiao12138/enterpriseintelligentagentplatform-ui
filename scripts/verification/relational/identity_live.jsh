// 真实PG9.2.4身份/权限回归入口；仅显式execute连接库，不启动Boot、HTTP或worker。
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.lang.reflect.*;
import java.sql.*;
import java.time.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.postgresql.ds.PGSimpleDataSource;
import org.apache.ibatis.builder.xml.XMLMapperBuilder;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.session.*;
import org.apache.ibatis.plugin.*;
import org.apache.ibatis.executor.statement.StatementHandler;
import org.mybatis.spring.SqlSessionTemplate;
import org.mybatis.spring.transaction.SpringManagedTransactionFactory;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.reactive.function.client.WebClient;
import com.shenzhenenergy.newplatform.core.*;
import com.shenzhenenergy.newplatform.identity.*;
import com.shenzhenenergy.newplatform.persistence.shared.*;
import com.shenzhenenergy.newplatform.persistence.identity.*;
import com.shenzhenenergy.newplatform.persistence.assets.*;
import com.shenzhenenergy.newplatform.persistence.access.*;
import com.shenzhenenergy.newplatform.persistence.openapi.*;
import com.shenzhenenergy.newplatform.persistence.runtime.*;

// 只在被测读取期间统计真正prepare的SQL，不用源码字符串推断单次读取次数。
@Intercepts({@Signature(type=StatementHandler.class,method="prepare",args={Connection.class,Integer.class})})
class IdentitySqlTrace implements Interceptor {
    final ThreadLocal<List<String>> active=new ThreadLocal<>();
    final ThreadLocal<List<Long>> locks=new ThreadLocal<>();
    /** 在当前检查线程记录实际SQL与事务锁参数，其他线程和普通调用不受影响。 */
    public Object intercept(Invocation invocation) throws Throwable {
        var bound=((StatementHandler)invocation.getTarget()).getBoundSql();
        var trace=active.get();if(trace!=null)trace.add(bound.getSql());
        var keys=locks.get();if(keys!=null&&bound.getSql().contains("pg_advisory_xact_lock"))keys.add(((Number)((Map<?,?>)bound.getParameterObject()).get("lockKey")).longValue());
        return invocation.proceed();
    }
}

/** 在真实Mapper/Data上构造隔离合成数据，所有断言失败均使wrapper拒绝成功。 */
class IdentityLiveProbe {
    final IdentitySqlTrace trace=new IdentitySqlTrace();
    final org.apache.ibatis.session.Configuration config;
    final PGSimpleDataSource source;
    final SqlSessionTemplate session;
    final PersistenceSupport support;
    final IdentityMapper identityMapper;
    final IdentityData identity;
    final AccessMapper accessMapper;
    final AccessData access;
    final OpenApiMapper openMapper;
    final OpenApiData open;
    final AssetData assets;
    final RuntimeData runtime;
    final RuntimeMapper runtimeMapper;
    final IdentityService identities;
    final Method applyIam;
    final String prefix="identity-live-"+UUID.randomUUID();
    int passed=0;

    /** 注册统一编译产物中的原生Mapper；默认构造无DataSource的解析配置。 */
    static org.apache.ibatis.session.Configuration configuration(PGSimpleDataSource source,IdentitySqlTrace trace) throws Exception {
        var config=source==null?new org.apache.ibatis.session.Configuration():new org.apache.ibatis.session.Configuration(new Environment("identity-live",new SpringManagedTransactionFactory(),source));
        config.setMapUnderscoreToCamelCase(true);config.addInterceptor(trace);
        Path directory=Path.of("newplatform/server/target/classes/mapper");
        try(var paths=Files.walk(directory)){for(var path:paths.filter(p->p.toString().endsWith(".xml")).sorted().toList())try(var input=Files.newInputStream(path)){new XMLMapperBuilder(input,config,path.toString(),config.getSqlFragments()).parse();}}
        return config;
    }

    /** 仅加载目标Service及真实Data/Mapper，不扫描Spring组件或启动调度。 */
    IdentityLiveProbe() throws Exception {
        var env=System.getenv();source=new PGSimpleDataSource();source.setUrl(env.get("IDENTITY_LIVE_DB_URL"));source.setUser(env.get("IDENTITY_LIVE_DB_USER"));source.setPassword(env.get("IDENTITY_LIVE_DB_PASSWORD"));source.setCurrentSchema(env.get("IDENTITY_LIVE_SCHEMA"));
        source.setConnectTimeout(10);source.setSocketTimeout(30);source.setOptions("-c statement_timeout=20000 -c timezone=UTC");
        config=configuration(source,trace);session=new SqlSessionTemplate(new SqlSessionFactoryBuilder().build(config));
        support=new PersistenceSupport(new ObjectMapper(),session.getMapper(TransactionMapper.class),new TransactionTemplate(new DataSourceTransactionManager(source)));
        identityMapper=session.getMapper(IdentityMapper.class);identity=new IdentityData(identityMapper,support);
        accessMapper=session.getMapper(AccessMapper.class);access=new AccessData(accessMapper,support);
        openMapper=session.getMapper(OpenApiMapper.class);open=new OpenApiData(openMapper,support,identity);
        // AssetData构造参数均来自真实Mapper，避免复制资产装配逻辑或传入替身依赖。
        var constructor=AssetData.class.getConstructors()[0];Object[] arguments=Arrays.stream(constructor.getParameterTypes()).map(type->type.equals(PersistenceSupport.class)?support:session.getMapper(type)).toArray();assets=(AssetData)constructor.newInstance(arguments);
        runtimeMapper=session.getMapper(RuntimeMapper.class);runtime=new RuntimeData(runtimeMapper,support,assets);
        identities=new IdentityService(identity,new com.shenzhenenergy.newplatform.persistence.role.RoleData(session.getMapper(com.shenzhenenergy.newplatform.persistence.role.RoleMapper.class),support),"iam","","",WebClient.builder(),"","",null,null);
        applyIam=IdentityService.class.getDeclaredMethod("applyIam",Map.class,String.class);applyIam.setAccessible(true);
    }

    /** 每条检查只打印固定标签，禁止回显凭证、Key摘要或完整异常SQL参数。 */
    void check(boolean condition,String label){if(!condition){System.out.println("FAIL IDENTITY_LIVE_"+label);throw new IllegalStateException(label);}passed++;System.out.println("PASS IDENTITY_LIVE_"+label);}
    /** 反射仅调用IAM响应落库阶段，排除HTTP和外部认证状态。 */
    void apply(Map<String,Object> body) throws Exception {try{applyIam.invoke(identities,body,null);}catch(InvocationTargetException failure){Throwable cause=failure.getCause();if(cause instanceof Exception error)throw error;throw failure;}}
    /** 返回合法IAM合成批次，组织传入顺序由调用方明确控制。 */
    Map<String,Object> iam(String user,List<Map<String,Object>> organizations,List<String> orgIds){return new LinkedHashMap<>(Map.of("userId",user,"enabled",true,"roles",List.of("USER"),"orgIds",orgIds,"organizations",organizations));}
    /** 调用生产历史装配方法，不增加在线读取墓碑的入口。 */
    RecordDocument history(Object row) throws Exception {Method method=AccessData.class.getDeclaredMethod("document",row.getClass());method.setAccessible(true);return (RecordDocument)method.invoke(access,row);}
    /** 从异常链取SQLState，日志仅记录类型及状态，不输出连接信息。 */
    static String sqlState(Throwable failure){for(Throwable cause=failure;cause!=null;cause=cause.getCause())if(cause instanceof SQLException sql)return Objects.toString(sql.getSQLState(),"none");return "none";}
    /** 与生产事务键相同的公开摘要算法，仅用于核对观察到的组织锁先后次序。 */
    static long lockKey(String key) throws Exception {return java.nio.ByteBuffer.wrap(java.security.MessageDigest.getInstance("SHA-256").digest(key.getBytes(java.nio.charset.StandardCharsets.UTF_8))).getLong();}

    /** 首次写入前只读核对数据库、schema、精确PG版本与已部署修复列/约束。 */
    void guard() throws Exception {
        try(var connection=source.getConnection();var statement=connection.prepareStatement("SELECT current_database(),current_schema(),current_setting('server_version_num')");var row=statement.executeQuery()){
            check(row.next()&&System.getenv("IDENTITY_LIVE_EXPECT_DATABASE").equals(row.getString(1))&&System.getenv("IDENTITY_LIVE_SCHEMA").equals(row.getString(2))&&"90204".equals(row.getString(3)),"DATABASE_IDENTITY_PG924");
        }
        try(var connection=source.getConnection();var statement=connection.prepareStatement("SELECT count(*) FROM information_schema.columns WHERE table_schema=? AND ((table_name='iam_user' AND column_name='source_present') OR (table_name IN ('auth_bundle_item','auth_resource_grant_action','auth_bundle_grant_action') AND column_name='snapshot_member'))")){
            statement.setString(1,System.getenv("IDENTITY_LIVE_SCHEMA"));try(var row=statement.executeQuery()){check(row.next()&&row.getInt(1)==4,"REQUIRED_REPAIR_COLUMNS");}
        }
        try(var connection=source.getConnection();var statement=connection.prepareStatement("SELECT count(*) FROM pg_constraint c JOIN pg_class t ON t.oid=c.conrelid JOIN pg_namespace n ON n.oid=t.relnamespace WHERE n.nspname=? AND t.relname='iam_org' AND c.conname='iam_org_parent_id_fk' AND c.condeferrable AND c.condeferred")){
            statement.setString(1,System.getenv("IDENTITY_LIVE_SCHEMA"));try(var row=statement.executeQuery()){check(row.next()&&row.getInt(1)==1,"IAM_PARENT_FK_DEFERRED");}
        }
        System.out.println("IDENTITY_LIVE_DATABASE version=9.2.4 schema="+System.getenv("IDENTITY_LIVE_SCHEMA"));System.out.println("IDENTITY_LIVE_NAMESPACE "+prefix);
    }

    /** 验证IAM父子倒序、提交失败回滚及相反批次并发时的稳定锁顺序。 */
    void iamChecks() throws Exception {
        String user=prefix+"-iam",child=prefix+"-a-child",parent=prefix+"-z-parent";
        var body=iam(user,List.of(Map.of("id",child,"parentId",parent),Map.of("id",parent)),List.of(child));apply(body);
        check(identity.findUser(user).isPresent()&&parent.equals(identity.getOrganization(child).data().get("parentId"))&&identity.findOrganization(parent).isPresent(),"IAM_CHILD_BEFORE_PARENT_ATOMIC_COMMIT");
        check(identity.getOrganization(child).version()==1&&identity.getOrganization(parent).version()==1,"IAM_ORGANIZATIONS_WRITTEN_ONCE");
        var before=identity.getUser(user);String orphan=prefix+"-orphan",missing=prefix+"-missing";body.put("displayName","must rollback");body.put("organizations",List.of(Map.of("id",orphan,"parentId",missing)));body.put("orgIds",List.of(orphan));
        Throwable rejected=null;try{apply(body);}catch(Exception failure){rejected=failure;}
        check(rejected!=null&&"23503".equals(sqlState(rejected))&&identity.findOrganization(orphan).isEmpty()&&identity.findOrganization(missing).isEmpty()&&before.equals(identity.getUser(user)),"IAM_MISSING_PARENT_FULL_ROLLBACK");
        String orgA=prefix+"-lock-a",orgB=prefix+"-lock-b",userA=prefix+"-lock-user-a",userB=prefix+"-lock-user-b";
        identity.createOrganization(orgA,null,null,Map.of("name","Synthetic lock A","type","DEPARTMENT"));identity.createOrganization(orgB,null,null,Map.of("name","Synthetic lock B","type","DEPARTMENT"));
        long keyA=lockKey("organization:"+orgA),keyB=lockKey("organization:"+orgB);var expectedLocks=List.of(keyA,keyB);boolean stable=true;
        for(var batch:List.of(iam(userA,List.of(Map.of("id",orgA),Map.of("id",orgB)),List.of(orgA)),iam(userB,List.of(Map.of("id",orgB),Map.of("id",orgA)),List.of(orgB)))){
            var keys=new ArrayList<Long>();trace.locks.set(keys);try{apply(batch);}finally{trace.locks.remove();}stable&=keys.stream().filter(value->value==keyA||value==keyB).toList().equals(expectedLocks);
        }
        check(stable,"IAM_REVERSE_ARRAY_STABLE_LOCK_ORDER_OBSERVED");
        long orgAVersion=identity.getOrganization(orgA).version(),orgBVersion=identity.getOrganization(orgB).version(),userAVersion=identity.getUser(userA).version(),userBVersion=identity.getUser(userB).version();
        int rounds=12;var barrier=new CyclicBarrier(2);var workers=Executors.newFixedThreadPool(2);
        try {
            var first=workers.submit(()->{for(int index=0;index<rounds;index++){barrier.await(30,TimeUnit.SECONDS);apply(iam(userA,List.of(Map.of("id",orgA),Map.of("id",orgB)),List.of(orgA)));}return true;});
            var second=workers.submit(()->{for(int index=0;index<rounds;index++){barrier.await(30,TimeUnit.SECONDS);apply(iam(userB,List.of(Map.of("id",orgB),Map.of("id",orgA)),List.of(orgB)));}return true;});
            check(first.get(90,TimeUnit.SECONDS)&&second.get(90,TimeUnit.SECONDS),"IAM_OPPOSITE_BATCH_CONCURRENT_NO_DEADLOCK");
        } finally {workers.shutdownNow();if(!workers.awaitTermination(35,TimeUnit.SECONDS))throw new IllegalStateException("IAM_WORKERS_NOT_TERMINATED");}
        check(identity.getOrganization(orgA).version()==orgAVersion+rounds*2&&identity.getOrganization(orgB).version()==orgBVersion+rounds*2&&identity.getUser(userA).version()==userAVersion+rounds&&identity.getUser(userB).version()==userBVersion+rounds,"IAM_CONCURRENT_EXACT_WRITE_COUNTS");
    }

    /** 用户读取只prepare一条SQL，交替提交的组织/角色不得拼成混合身份。 */
    void identityChecks() throws Exception {
        String orgA=prefix+"-org-a",orgB=prefix+"-org-b",user=prefix+"-reader";
        for(String org:List.of(orgA,orgB))identity.createOrganization(org,null,null,Map.of("name",org,"type","DEPARTMENT"));
        identity.createUser(user,user,null,Map.of("enabled",true,"orgIds",List.of(orgB,orgA),"roles",List.of("ADMIN","USER")));
        List<String> queries=new ArrayList<>();trace.active.set(queries);RecordDocument snapshot;
        try{snapshot=identity.getUser(user);}finally{trace.active.remove();}
        check(queries.size()==1&&queries.getFirst().stripLeading().toUpperCase(Locale.ROOT).startsWith("SELECT")&&snapshot.data().get("orgIds").equals(List.of(orgB,orgA))&&snapshot.data().get("roles").equals(List.of("ADMIN","USER")),"USER_SINGLE_SQL_ORDERED_RELATIONS");
        String emptyUser=prefix+"-empty-reader";identity.createUser(emptyUser,emptyUser,null,Map.of("enabled",true));queries.clear();trace.active.set(queries);
        try{snapshot=identity.getUser(emptyUser);}finally{trace.active.remove();}
        check(queries.size()==1&&snapshot.data().get("orgIds").equals(List.of())&&snapshot.data().get("roles").equals(List.of()),"USER_SINGLE_SQL_EMPTY_RELATIONS");
        identity.saveUser(user,user,null,Map.of("enabled",true,"orgIds",List.of(orgA),"roles",List.of("USER")));
        var workers=Executors.newFixedThreadPool(2);var start=new CountDownLatch(1);
        try {
            var writer=workers.submit(()->{start.await();for(int index=0;index<80;index++){boolean first=index%2==0;identity.saveUser(user,user,null,Map.of("enabled",true,"orgIds",List.of(first?orgA:orgB),"roles",List.of(first?"USER":"ADMIN")));}return true;});
            var reader=workers.submit(()->{start.await();for(int index=0;index<160;index++){var data=identity.getUser(user).data();boolean first=data.get("orgIds").equals(List.of(orgA))&&data.get("roles").equals(List.of("USER"));boolean second=data.get("orgIds").equals(List.of(orgB))&&data.get("roles").equals(List.of("ADMIN"));if(!first&&!second)throw new IllegalStateException("MIXED_IDENTITY_SNAPSHOT");}return true;});
            start.countDown();check(writer.get(90,TimeUnit.SECONDS)&&reader.get(90,TimeUnit.SECONDS),"USER_CONCURRENT_ORG_ROLE_SNAPSHOT");
        } finally {workers.shutdownNow();if(!workers.awaitTermination(35,TimeUnit.SECONDS))throw new IllegalStateException("IDENTITY_WORKERS_NOT_TERMINATED");}
        String[] labels={"OMITTED","EXPLICIT_MOCK","EXPLICIT_LEGACY","EXPLICIT_NULL","EXPLICIT_EMPTY"};Object[] sources={null,"MOCK","SYNTHETIC_VERIFICATION",null,""};
        for(int index=0;index<labels.length;index++){
            String id=prefix+"-source-"+index;Map<String,Object> data=new LinkedHashMap<>(Map.of("name",id,"enabled",true,"orgIds",List.of(orgA),"roles",List.of("USER")));if(index>0)data.put("source",sources[index]);
            var created=Instant.parse("2026-01-01T00:00:00Z");var updated=Instant.parse("2026-01-02T00:00:00Z");identity.importRecord(new LegacyRecord("user",id,id,"",data,7,"VALID",created,updated));
            var row=identityMapper.findUser(id);var projected=identity.getUser(id);Object expected=index==0?"MOCK":sources[index];
            check(row.sourcePresent==(index>0)&&Objects.equals(expected,row.identitySource)&&projected.data().containsKey("source")== (index>0)&&Objects.equals(index==0?null:sources[index],projected.data().get("source"))&&projected.version()==7&&projected.resourceId()==null,"SOURCE_"+labels[index]+"_PRESENCE");
        }
        Map<String,Object> data=new LinkedHashMap<>(Map.of("orgIds",List.of(orgA),"roles",List.of("USER")));data.put("source",null);identity.saveUser(user,user,null,data);
        check(identity.getUser(user).data().containsKey("source")&&identityMapper.findUser(user).identitySource==null,"SOURCE_SAVE_NULL_REMAINS_PRESENT");
        data.remove("source");identity.saveUser(user,user,null,data);check(!identity.getUser(user).data().containsKey("source")&&!identityMapper.findUser(user).sourcePresent&&"MOCK".equals(identityMapper.findUser(user).identitySource),"SOURCE_SAVE_OMISSION_RESTORES_DEFAULT");
    }

    /** Key非Run调用自建资源/版本/请求，使用真实RuntimeData与OpenApiData回归。 */
    void keyAndAccessChecks() throws Exception {
        String owner=prefix+"-owner",subject=prefix+"-subject",org=prefix+"-key-org",bundle=prefix+"-bundle",key=prefix+"-key",request=prefix+"-request",call=prefix+"-call",execution=prefix+"-nonrun";
        identity.createOrganization(org,null,null,Map.of("name","Synthetic key org","type","DEPARTMENT"));
        for(String user:List.of(owner,subject))identity.createUser(user,user,null,Map.of("name",user,"enabled",true,"orgIds",List.of(org),"roles",List.of("USER")));
        String a=prefix+"-asset-a",b=prefix+"-asset-b",c=prefix+"-asset-c";
        for(String id:List.of(a,b,c))assets.createResource(id,owner,id,Map.of("id",id,"type","MODEL","name","Synthetic model","config",Map.of("provider","OPENAI_COMPATIBLE","model","synthetic-no-call","capabilities",List.of("CHAT"))));
        var revision=session.getMapper(RevisionMapper.class).draft(a);check(revision!=null&&assets.getResource(a).data().get("type").equals("MODEL"),"SELF_CONTAINED_REAL_MODEL_REVISION");
        access.createResourceBundle(bundle,owner,bundle,Map.of("name","Synthetic bundle","resourceIds",List.of(a,b)));
        open.createApiKey(key,owner,null,Map.of("name","Synthetic no-call key","ownerOrgId",org,"secretDigest","0".repeat(64),"secretPrefix","synthetic-unused","enabled",true,"apiScopes",List.of("MODELS"),"bundleIds",List.of(bundle)));
        open.createApiRequest(prefix+"-audit","api-key:"+key,null,Map.of("keyId",key,"requestId",request,"traceId",prefix+"-trace","method","POST","path","/synthetic-no-network","status",200,"outcome","SUCCESS","durationMs",1L,"timestamp","2026-01-03T00:00:00Z"));
        var usage=new LinkedHashMap<String,Object>(Map.of("callId",call,"apiKeyId",key,"requestId",request,"runId",execution,"modelRevisionId",revision.id,"modelName","Synthetic model","model","synthetic-no-call","capability","CHAT","status","UNKNOWN","startedAt","2026-01-03T00:00:00Z"));
        usage.put("inputTokens",-1L);usage.put("outputTokens",-1L);usage.put("totalTokens",-1L);runtime.createUsage(call,"api-key:"+key,a,usage);
        var stored=runtimeMapper.findUsage(call);check(stored.runId==null&&execution.equals(stored.executionRef)&&stored.modelRevisionId.equals(revision.id)&&stored.inputTokens==null&&stored.outputTokens==null&&stored.totalTokens==null&&"UNKNOWN".equals(stored.accountingStatus),"KEY_UNKNOWN_NONRUN_STORED_NULL_TOKENS");
        var projected=open.requestUsage(key,request);check(projected.size()==1&&execution.equals(projected.getFirst().get("runId"))&&"UNKNOWN".equals(projected.getFirst().get("status")),"KEY_USAGE_EXECUTION_REF_PRESERVED");
        check(List.of("inputTokens","outputTokens","totalTokens").stream().allMatch(name->projected.getFirst().containsKey(name)&&projected.getFirst().get(name)==null),"KEY_USAGE_UNKNOWN_TOKENS_REMAIN_NULL");
        check(open.requestRuns(key,request).isEmpty()&&runtime.findRun(execution).isEmpty(),"KEY_NONRUN_DOES_NOT_CREATE_RUN");
        check(open.requestUsage(key,request+"-absent").isEmpty()&&open.requestUsage(key+"-absent",request).isEmpty(),"KEY_USAGE_REQUEST_SCOPE_ISOLATION");
        check(access.keyBundleIdsForResource(key,a).equals(List.of(bundle))&&access.keyBundleIdsForResource(key,b).equals(List.of(bundle)),"KEY_INITIAL_BUNDLE_ACCESS");
        String direct=prefix+"-direct",grant=prefix+"-bundle-grant";
        access.createResourceGrant(direct,owner,a,Map.of("resourceId",a,"subjectType","USER","subjectId",subject,"actions",List.of("USE","VIEW")));
        access.createBundleGrant(grant,owner,bundle,Map.of("bundleId",bundle,"subjectType","USER","subjectId",subject,"actions",List.of("USE","VIEW")));
        check(access.matchingResourceGrants(subject,List.of(org),a,"USE").stream().anyMatch(row->row.id().equals(direct))&&access.matchingBundleGrants(subject,List.of(org),a,"USE").stream().anyMatch(row->row.id().equals(grant)),"ACCESS_INITIAL_POSITIVE_PERMISSIONS");
        access.saveResourceBundle(bundle,owner,bundle,Map.of("name","Synthetic bundle updated","resourceIds",List.of(b,c)));
        access.saveResourceGrant(direct,owner,a,Map.of("resourceId",a,"subjectType","USER","subjectId",subject,"actions",List.of("VIEW","EDIT")));
        access.saveBundleGrant(grant,owner,bundle,Map.of("bundleId",bundle,"subjectType","USER","subjectId",subject,"actions",List.of("VIEW","EDIT")));
        check(access.getResourceBundle(bundle).data().get("resourceIds").equals(List.of(b,c)),"BUNDLE_UPDATE_LAST_MEMBERS");
        check(access.keyBundleIdsForResource(key,a).isEmpty()&&access.keyBundleIdsForResource(key,b).equals(List.of(bundle))&&access.keyBundleIdsForResource(key,c).equals(List.of(bundle)),"KEY_REMOVED_MEMBER_HIDDEN");
        check(access.matchingResourceGrants(subject,List.of(org),a,"USE").isEmpty()&&access.matchingResourceGrants(subject,List.of(org),a,"EDIT").stream().anyMatch(row->row.id().equals(direct))&&access.matchingBundleGrants(subject,List.of(org),c,"USE").isEmpty()&&access.matchingBundleGrants(subject,List.of(org),c,"EDIT").stream().anyMatch(row->row.id().equals(grant)),"ACCESS_RETIRED_ACTIONS_HIDDEN");
        access.deleteResourceGrant(direct);access.deleteBundleGrant(grant);
        check(history(accessMapper.findResourceGrant(direct)).data().get("actions").equals(List.of("VIEW","EDIT")),"DIRECT_DELETE_LAST_ACTION_SNAPSHOT");
        check(history(accessMapper.findBundleGrant(grant)).data().get("actions").equals(List.of("VIEW","EDIT")),"BUNDLE_GRANT_DELETE_LAST_ACTION_SNAPSHOT");
        check(access.findResourceGrant(direct).isEmpty()&&access.findBundleGrant(grant).isEmpty()&&access.listResourceGrants(a).stream().noneMatch(row->row.id().equals(direct))&&access.bundleGrantsFor(bundle).stream().noneMatch(row->row.id().equals(grant)),"GRANT_TOMBSTONES_HIDDEN_FROM_NORMAL_READS");
        var actor=new Actor(subject,"Synthetic subject",List.of(org),List.of("USER"));
        check(access.matchingResourceGrants(subject,List.of(org),a,"EDIT").isEmpty()&&access.matchingBundleGrants(subject,List.of(org),c,"EDIT").isEmpty()&&access.accessibleResourceIds(actor,"EDIT").stream().noneMatch(List.of(a,b,c)::contains),"GRANT_TOMBSTONES_GRANT_NO_PERMISSION");
        access.deleteResourceBundle(bundle);check(history(accessMapper.findResourceBundle(bundle)).data().get("resourceIds").equals(List.of(b,c)),"BUNDLE_DELETE_LAST_MEMBER_SNAPSHOT");
        check(access.findResourceBundle(bundle).isEmpty()&&access.listResourceBundles().stream().noneMatch(row->row.id().equals(bundle))&&access.keyBundleIdsForResource(key,b).isEmpty()&&access.keyBundleIdsForResource(key,c).isEmpty()&&access.accessibleResourceIds(new Actor("api-key:"+key,"Synthetic key",List.of(org),List.of(),key,request),"USE").stream().noneMatch(List.of(a,b,c)::contains),"BUNDLE_TOMBSTONE_HIDDEN_FROM_KEY_AND_LISTS");
        try(var connection=source.getConnection();var statement=connection.prepareStatement("SELECT (SELECT count(*) FROM auth_bundle_item WHERE bundle_id=? AND resource_id=? AND status_cd='DELETED' AND NOT snapshot_member)+(SELECT count(*) FROM auth_resource_grant_action WHERE grant_id=? AND action_code='USE' AND status_cd='DELETED' AND NOT snapshot_member)+(SELECT count(*) FROM auth_bundle_grant_action WHERE grant_id=? AND action_code='USE' AND status_cd='DELETED' AND NOT snapshot_member)")){
            statement.setString(1,bundle);statement.setString(2,a);statement.setString(3,direct);statement.setString(4,grant);try(var row=statement.executeQuery()){check(row.next()&&row.getInt(1)==3,"RETIRED_MEMBERS_RETAINED_OUTSIDE_LAST_SNAPSHOT");}
        }
        // 历史导入保留DELETED子行与最后集合，并核对来源元数据，不能以VALID替代墓碑。
        Instant created=Instant.parse("2026-01-01T00:00:00Z"),updated=Instant.parse("2026-01-02T00:00:00Z");String importedBundle=prefix+"-imported-bundle",importedDirect=prefix+"-imported-direct",importedGrant=prefix+"-imported-grant";
        access.importRecord(new LegacyRecord("resource-bundle",importedBundle,owner,importedBundle,Map.of("name","Imported synthetic tombstone","resourceIds",List.of(c,b)),9,"DELETED",created,updated));
        var bundleRows=accessMapper.listBundleSnapshotItems(importedBundle);check(history(accessMapper.findResourceBundle(importedBundle)).data().get("resourceIds").equals(List.of(c,b))&&bundleRows.size()==2&&bundleRows.stream().allMatch(row->row.snapshotMember&&"DELETED".equals(row.statusCd)&&row.version==9&&row.createdAt.toInstant().equals(created)&&row.updatedAt.toInstant().equals(updated))&&access.findResourceBundle(importedBundle).isEmpty(),"IMPORTED_BUNDLE_TOMBSTONE_METADATA");
        access.importRecord(new LegacyRecord("resource-grant",importedDirect,owner,a,Map.of("resourceId",a,"subjectType","USER","subjectId",subject,"actions",List.of("EDIT","VIEW")),9,"DELETED",created,updated));
        var directRows=accessMapper.listResourceGrantSnapshotActions(importedDirect);check(history(accessMapper.findResourceGrant(importedDirect)).data().get("actions").equals(List.of("EDIT","VIEW"))&&directRows.size()==2&&directRows.stream().allMatch(row->row.snapshotMember&&"DELETED".equals(row.statusCd)&&row.version==9&&row.createdAt.toInstant().equals(created)&&row.updatedAt.toInstant().equals(updated))&&access.matchingResourceGrants(subject,List.of(org),a,"EDIT").isEmpty(),"IMPORTED_DIRECT_TOMBSTONE_METADATA");
        access.importRecord(new LegacyRecord("resource-bundle-grant",importedGrant,owner,importedBundle,Map.of("bundleId",importedBundle,"subjectType","USER","subjectId",subject,"actions",List.of("EDIT","VIEW")),9,"DELETED",created,updated));
        var grantRows=accessMapper.listBundleGrantSnapshotActions(importedGrant);check(history(accessMapper.findBundleGrant(importedGrant)).data().get("actions").equals(List.of("EDIT","VIEW"))&&grantRows.size()==2&&grantRows.stream().allMatch(row->row.snapshotMember&&"DELETED".equals(row.statusCd)&&row.version==9&&row.createdAt.toInstant().equals(created)&&row.updatedAt.toInstant().equals(updated))&&access.findBundleGrant(importedGrant).isEmpty()&&access.matchingBundleGrants(subject,List.of(org),c,"EDIT").isEmpty(),"IMPORTED_BUNDLE_GRANT_TOMBSTONE_METADATA");
    }

    /** 串行运行领域检查，共享库内仅提交本前缀数据，不执行DDL或清理既有记录。 */
    void run() throws Exception {guard();iamChecks();identityChecks();keyAndAccessChecks();System.out.println("IDENTITY_LIVE_RESULT passed="+passed+" failed=0");}
}

try {
    if(Boolean.parseBoolean(System.getenv("IDENTITY_LIVE_EXECUTE")))new IdentityLiveProbe().run();
    else {var config=IdentityLiveProbe.configuration(null,new IdentitySqlTrace());System.out.println("IDENTITY_LIVE_PREPARED database=false mapperStatements="+config.getMappedStatementNames().stream().filter(name->name.contains(".")).count());}
} catch(Throwable failure) {
    // 异常只报告类型与SQLState，完整凭证及SQL绑定值均不输出。
    System.out.println("IDENTITY_LIVE_FAILED type="+failure.getClass().getName()+" sqlState="+IdentityLiveProbe.sqlState(failure));
}
/exit
