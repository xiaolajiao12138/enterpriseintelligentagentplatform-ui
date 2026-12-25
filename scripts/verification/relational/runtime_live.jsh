// 真实PG9.2.4关键回归；默认仅完成类型检查，不连接DB；合成记录保留供主代理抽查。
import java.util.*;
import java.time.*;
import java.sql.*;
import java.nio.file.*;
import javax.sql.DataSource;
import org.apache.ibatis.session.Configuration;
import org.apache.ibatis.builder.xml.XMLMapperBuilder;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.reactive.function.client.WebClient;
import com.shenzhenenergy.newplatform.migration.*;
import com.shenzhenenergy.newplatform.core.*;
import com.shenzhenenergy.newplatform.identity.*;
import com.shenzhenenergy.newplatform.persistence.shared.*;
import com.shenzhenenergy.newplatform.persistence.identity.*;
import com.shenzhenenergy.newplatform.persistence.assets.*;
import com.shenzhenenergy.newplatform.persistence.runtime.*;
import com.shenzhenenergy.newplatform.persistence.runtime.RuntimeRows.*;
import com.shenzhenenergy.newplatform.persistence.operations.*;
import com.shenzhenenergy.newplatform.operations.AuditChainService;
import com.shenzhenenergy.newplatform.runtime.*;
import io.agentscope.core.state.*;
String[] runtimeStage={"PREPARE"};
try {
    if(!Boolean.parseBoolean(System.getenv("RUNTIME_LIVE_EXECUTE"))){
        // 使用与真实上下文一致的classpath*解析，禁止prepare取得任何数据库连接。
        var noDatabase=(DataSource)java.lang.reflect.Proxy.newProxyInstance(DataSource.class.getClassLoader(),new Class<?>[]{DataSource.class},(proxy,method,args)->{
            if(method.getName().equals("getConnection"))throw new AssertionError("PREPARE_DATABASE_ACCESS_FORBIDDEN");
            if(method.getName().equals("toString"))return "RuntimeLivePrepareDataSource";
            if(method.getReturnType()==boolean.class)return false;
            if(method.getReturnType()==int.class)return 0;
            return null;
        });
        var configuration=new MigrationConfiguration().migrationSqlSessionFactory(noDatabase).getConfiguration();
        System.out.println("RUNTIME_LIVE_PREPARED database=false mapperStatements="+configuration.getMappedStatementNames().stream().filter(name->name.contains(".")).count());
    } else {
        int[] counts={0,0};
        java.util.function.BiConsumer<Boolean,String> check=(ok,label)->{if(ok){counts[0]++;System.out.println("PASS RUNTIME_LIVE_"+label);}else{counts[1]++;System.out.println("FAIL RUNTIME_LIVE_"+label);throw new IllegalStateException(label);}};
        String schema=MigrationOptions.identifier(System.getenv("RUNTIME_LIVE_SCHEMA"));
        var properties=new Properties();properties.setProperty("currentSchema",schema);properties.setProperty("options","-c timezone=UTC");properties.setProperty("connectTimeout","10");properties.setProperty("socketTimeout","60");
        var options=new MigrationOptions("verify",schema,schema,200,System.getenv("RUNTIME_LIVE_DB_URL"),System.getenv("RUNTIME_LIVE_DB_USER"),System.getenv("RUNTIME_LIVE_DB_PASSWORD"),properties,null);
        java.util.function.Supplier<AnnotationConfigApplicationContext> open=()->{var context=new AnnotationConfigApplicationContext();context.registerBean(MigrationOptions.class,()->options);context.register(MigrationConfiguration.class);context.refresh();return context;};
        runtimeStage[0]="CONTEXT";
        try(var context=open.get()){
            var source=context.getBean(DataSource.class);
            try(var connection=source.getConnection();var statement=connection.prepareStatement("SELECT current_database(),current_schema(),current_setting('server_version'),current_setting('server_version_num')");var result=statement.executeQuery()){
                if(!result.next())throw new IllegalStateException("DATABASE_IDENTITY_MISSING");
                check.accept(System.getenv("RUNTIME_LIVE_EXPECT_DATABASE").equals(result.getString(1))&&schema.equals(result.getString(2))&&"90204".equals(result.getString(4)),"DATABASE_IDENTITY_PG924");
                System.out.println("RUNTIME_LIVE_DATABASE version="+result.getString(3)+" schema="+schema);
            }
            var runtime=context.getBean(RuntimeData.class);var mapper=context.getBean(RuntimeMapper.class);var identity=context.getBean(IdentityData.class);var assets=context.getBean(AssetData.class);var operations=context.getBean(OperationsData.class);var support=context.getBean(PersistenceSupport.class);var manager=context.getBean(PlatformTransactionManager.class);
            // 仅显式实例化本场景所需服务；mock身份从真实关系表读取，不联网或启动调度。
            var identities=new IdentityService(identity,new com.shenzhenenergy.newplatform.persistence.role.RoleData(context.getBean(com.shenzhenenergy.newplatform.persistence.role.RoleMapper.class),support),"mock","","",WebClient.builder(),"","",null,null);
            var chain=new AuditChainService(operations,support,manager);var usage=new UsageService(runtime,identities,chain,operations,assets);
            runtimeStage[0]="FIXTURES";
            String prefix="runtime-live-"+UUID.randomUUID();String user=prefix+"-user",org=prefix+"-org",session=prefix+"-session",workflow=prefix+"-workflow",model=prefix+"-model",run=prefix+"-run";
            System.out.println("RUNTIME_LIVE_NAMESPACE "+prefix);
            identity.createOrganization(org,null,null,Map.of("name","Synthetic runtime verification","type","DEPARTMENT"));
            identity.createUser(user,user,null,Map.of("name","Synthetic runtime verifier","enabled",true,"orgIds",List.of(org),"roles",List.of("ADMIN")));
            Actor actor=identities.actor(user).withRequest(prefix+"-request");
            assets.createResource(model,user,model,Map.of("id",model,"type","MODEL","name","Synthetic model","config",Map.of("provider","OPENAI_COMPATIBLE","model","synthetic-no-call","capabilities",List.of("CHAT"))));
            assets.createResource(workflow,user,workflow,Map.of("id",workflow,"type","WORKFLOW","name","Synthetic waiting workflow","config",Map.of("nodes",List.of(Map.of("id","human","type","HUMAN_INPUT","config",Map.of("fields",List.of("answer")))),"edges",List.of())));
            var snapshots=new LinkedHashMap<String,Map<String,Object>>();snapshots.put(workflow,assets.getResource(workflow).data());snapshots.put(model,assets.getResource(model).data());
            runtimeStage[0]="RUN";
            runtime.createSession(session,user,workflow,Map.of("title","Synthetic runtime session","createdAt","2026-10-25T00:00:00Z"));
            var runData=new LinkedHashMap<String,Object>();runData.put("sessionId",session);runData.put("input","synthetic input");runData.put("status","WAITING_INPUT");runData.put("acceptedAt","2026-10-25T00:00:01Z");runData.put("startedAt","2026-10-25T00:00:02Z");runData.put("sequence",2L);runData.put("clientRequestId",prefix+"-client");runData.put("resources",snapshots);runData.put("nodes",Map.of("human",Map.of("status","WAITING_INPUT","input",Map.of("seed","synthetic"),"output",Map.of("checkpoint",1))));
            runtime.createRun(run,user,workflow,runData);
            check.accept(mapper.listRunResources(run).size()==2&&mapper.listNodeRuns(run).size()==1&&mapper.listRunResources(run).stream().allMatch(row->row.revisionId!=null),"VALID_PARENT_RESOURCE_REVISIONS");
            SessionRow stale=mapper.findSession(session);long oldVersion=stale.version;
            runtime.saveSession(session,user,workflow,Map.of("title","Synthetic session updated","createdAt","2026-10-25T00:00:00Z"));
            stale.title="stale overwrite";
            check.accept(mapper.updateSession(stale,oldVersion)==0&&runtime.getSession(session).version()==oldVersion+1&&"Synthetic session updated".equals(runtime.getSession(session).data().get("title")),"REAL_MAPPER_STALE_CAS_REJECTED");
            String message=prefix+"-message";runtime.createMessage(message,user,run,Map.of("sessionId",session,"runId",run,"role","USER","content","synthetic message","createdAt","2026-10-25T00:00:02Z"));
            for(long sequence=1;sequence<=2;sequence++)runtime.createEvent(prefix+"-event-"+sequence,user,run,Map.of("runId",run,"sessionId",session,"sequence",sequence,"type","CHECKPOINT","timestamp","2026-10-25T00:00:03Z","payload",Map.of("nodeId","human","resourceId",workflow)));
            check.accept(runtime.queryMessages(user,session,null,null,10).stream().anyMatch(row->row.id().equals(message))&&runtime.listEventsAfter(run,1,10).size()==1&&Long.valueOf(2).equals(runtime.listEventsAfter(run,1,10).getFirst().data().get("sequence")),"MESSAGE_AND_EVENT_CURSOR");
            boolean duplicate=false;try{runtime.createEvent(prefix+"-duplicate",user,run,Map.of("runId",run,"sessionId",session,"sequence",2L,"type","CHECKPOINT","timestamp","2026-10-25T00:00:03Z"));}catch(RuntimeException expected){for(Throwable cause=expected;cause!=null;cause=cause.getCause())if(cause instanceof SQLException sql&&"23505".equals(sql.getSQLState()))duplicate=true;}
            check.accept(duplicate&&runtime.listEventsAfter(run,0,10).size()==2,"EVENT_SEQUENCE_CONSTRAINT_ROLLBACK");
            String interaction=prefix+"-interaction";runtime.createInteraction(interaction,user,run,Map.of("runId",run,"nodeId","human","status","WAITING","prompt","synthetic prompt","inputSchema",Map.of("type","object"),"createdAt","2026-10-25T00:00:04Z"));
            check.accept(runtime.listWaitingRuns().stream().anyMatch(row->row.id().equals(run))&&runtime.listNonterminalRuns().stream().noneMatch(row->row.id().equals(run))&&((List<?>)runtime.getRun(run).data().get("waitingInteractions")).contains(interaction),"WAITING_INPUT_QUERY_BOUNDARY");
            check.accept(runtime.findRunByClientRequest(session,prefix+"-client").orElseThrow().id().equals(run),"RUN_CLIENT_REQUEST_IDENTITY");
            runtimeStage[0]="NATIVE";
            var stateStore=new PgAgentStateStore(runtime);var nativeStore=new PgNativeBaseStore(runtime);
            AgentState state=AgentState.builder().userId(user).sessionId(session).summary("synthetic state").build();
            check.accept(stateStore.saveIfVersion(user,session,"agent",state,0)==1&&stateStore.getVersioned(user,session,"agent",AgentState.class).version()==1,"NATIVE_STATE_CREATE_VERSION");
            check.accept(stateStore.saveIfVersion(user,session,"agent",state,0)==AgentStateStore.UNVERSIONED&&stateStore.getVersioned(user,session,"agent",AgentState.class).version()==1,"NATIVE_STATE_STALE_CAS");
            stateStore.delete(user,session,"agent");
            check.accept(stateStore.get(user,session,"agent",AgentState.class).isEmpty()&&!stateStore.exists(user,session),"NATIVE_STATE_DELETE_HIDES_NAMESPACE");
            check.accept(stateStore.saveIfVersion(user,session,"agent",state,0)==1&&"synthetic state".equals(stateStore.get(user,session,"agent",AgentState.class).orElseThrow().getSummary()),"NATIVE_STATE_RECREATE");
            stateStore.save(user,session,"messages",List.of(state,state));stateStore.save(user,session,"messages",List.of(state));
            check.accept(stateStore.getList(user,session,"messages",AgentState.class).size()==1&&stateStore.listSessionIds(user).contains(session),"NATIVE_STATE_LIST_REPLACEMENT");
            var namespace=List.of(user,session,"files");var nestedNamespace=List.of(user,session,"files","child");
            check.accept(nativeStore.putIfVersion(namespace,"note",Map.of("text","synthetic"),0)&&!nativeStore.putIfVersion(namespace,"note",Map.of("text","stale"),0)&&nativeStore.get(namespace,"note").version()==1,"NATIVE_FILE_STALE_CAS");
            nativeStore.put(nestedNamespace,"note",Map.of("text","nested"));
            check.accept(nativeStore.search(namespace,10,0).size()==1&&nativeStore.search(nestedNamespace,10,0).size()==1,"NATIVE_FILE_EXACT_NAMESPACE");
            nativeStore.delete(namespace,"note");
            check.accept(nativeStore.get(namespace,"note")==null&&nativeStore.search(namespace,10,0).isEmpty()&&nativeStore.get(nestedNamespace,"note")!=null,"NATIVE_FILE_DELETE_ISOLATION");
            check.accept(nativeStore.putIfVersion(namespace,"note",Map.of("text","recreated"),0)&&nativeStore.get(namespace,"note").version()==1,"NATIVE_FILE_RECREATE");
            var scope=new ExecutionScope(actor,run,workflow,snapshots);
            runtimeStage[0]="QUOTA";
            int beforeCalls=runtime.listUsagesByOwner(user).size();
            for(int variant=0;variant<2;variant++){
                String quotaId=prefix+"-quota-"+variant;var quota=new LinkedHashMap<String,Object>();quota.put("id",quotaId);quota.put("subjectType","GLOBAL");quota.put("period","TOTAL");quota.put("maxCalls",0L);quota.put("enforcement","BLOCK");quota.put("capability",variant==0?"":" \t\n");quota.put("modelId","");
                usage.quota(actor,quota);
                try{
                    boolean blocked=false;try{usage.begin(scope,model,"CHAT",1,1);}catch(ApiException expected){blocked=expected.status()==429&&"QUOTA_EXCEEDED".equals(expected.code());}
                    QuotaRow row=mapper.findQuota(quotaId);
                    check.accept(blocked&&row.capability==null&&row.modelResourceId==null&&row.maxCalls==0&&runtime.listUsagesByOwner(user).size()==beforeCalls&&runtime.listNotificationsByOwner(user).stream().anyMatch(item->quotaId.equals(item.data().get("quotaId"))),"GLOBAL_ZERO_BLOCKS_CHAT_BLANK_"+variant);
                }finally{quota.put("enabled",false);usage.quota(actor,quota);}
            }
            // 固定UTC左右边界，额外保留跨账期RESERVED以检验并发与账期统计各自语义。
            runtimeStage[0]="AGGREGATE";
            Instant from=Instant.parse("2026-10-25T00:00:00Z"),to=from.plus(Duration.ofDays(1));
            String modelRevision=assets.resolveSnapshot(model,snapshots.get(model));
            for(int variant=0;variant<5;variant++){
                String call=prefix+"-call-"+variant;var data=new LinkedHashMap<String,Object>();data.put("callId",call);data.put("runId",run);data.put("modelRevisionId",modelRevision);data.put("modelName","Synthetic model");data.put("model","synthetic-no-call");data.put("capability","CHAT");data.put("orgIds",List.of(org));data.put("reservedTokens",variant==2?11L:variant==3?13L:0L);data.put("status",variant==2?"UNKNOWN":variant==3?"RESERVED":"SETTLED");data.put("startedAt",(variant==0||variant==3?from.minusSeconds(1):variant==4?to:variant==1?from:from.plusSeconds(1)).toString());data.put("inputTokens",variant==2||variant==3?-1L:2L);data.put("outputTokens",variant==2||variant==3?-1L:3L);data.put("totalTokens",variant==2||variant==3?-1L:5L);
                runtime.createUsage(call,user,model,data);
            }
            var aggregate=runtime.aggregateQuota(user,null,false,model,"CHAT",from,to);
            check.accept(Values.number(aggregate,"calls",-1)==2&&Values.number(aggregate,"concurrent",-1)==1&&Values.number(aggregate,"tokens",-1)==16&&Values.number(aggregate,"unknownCalls",-1)==1,"UTC_BOUNDARY_UNKNOWN_RESERVED_AGGREGATE");
            var unknown=mapper.findUsage(prefix+"-call-2");
            check.accept(unknown.inputTokens==null&&unknown.outputTokens==null&&unknown.totalTokens==null&&Long.valueOf(-1).equals(runtime.getUsage(unknown.id).data().get("totalTokens")),"UNKNOWN_TOKEN_SQL_NULL_API_MINUS_ONE");
            check.accept(runtime.queryUsages(user,model,"CHAT",from,to,10,0).size()==2,"UTC_PAGED_RANGE_LEFT_CLOSED_RIGHT_OPEN");
            var shared=runtime.aggregateQuota(null,List.of(org),false,model,"CHAT",from,to);
            check.accept(Values.number(shared,"calls",-1)==2&&Values.number(shared,"tokens",-1)==16,"ORG_AGGREGATE_NO_MULTIPLICATION");
            usage.success(prefix+"-call-3",Map.of());var unknownAfter=mapper.findUsage(prefix+"-call-3");
            check.accept("UNKNOWN".equals(unknownAfter.accountingStatus)&&unknownAfter.totalTokens==null&&unknownAfter.reservedTokens==13&&Values.number(runtime.aggregateQuota(user,null,false,model,"CHAT",null,null),"concurrent",-1)==0,"FINISH_UNKNOWN_RELEASES_CONCURRENT_KEEPS_RESERVE");
            usage.success(prefix+"-call-3",Map.of("total_tokens",100));
            check.accept("UNKNOWN".equals(mapper.findUsage(prefix+"-call-3").accountingStatus)&&mapper.findUsage(prefix+"-call-3").totalTokens==null,"FINISH_IS_IDEMPOTENT");
            runtimeStage[0]="AUDIT";
            var chainBefore=chain.verify(actor);check.accept(!"INCONSISTENT".equals(chainBefore.get("status")),"AUDIT_INITIAL_CHAIN_VALID");
            long auditCount=Values.number(chainBefore,"chainedRecords",-1);
            for(int index=0;index<2;index++)chain.append(prefix+"-audit-"+index,user,workflow,Map.of("orgIds",List.of(org),"runId",run,"apiKeyId","","requestId",prefix+"-audit-request","module","RUNTIME","action","SYNTHETIC_APPEND","timestamp",Instant.now().toString(),"details",Map.of("durationMs",1L)));
            var chainAfter=chain.verify(actor);
            check.accept("CONSISTENT".equals(chainAfter.get("status"))&&Values.number(chainAfter,"chainedRecords",-1)==auditCount+2,"AUDIT_APPEND_AND_HEAD_CONSISTENCY");
            // 在有效主体/资源/Run下仅注入request_id超长，触发真实22001；不造无父记录或改DDL。
            boolean databaseFailure=false;
            try{chain.append(prefix+"-failed-audit",user,workflow,Map.of("orgIds",List.of(org),"runId",run,"apiKeyId","","requestId","x".repeat(241),"module","RUNTIME","action","SYNTHETIC_FAILURE","timestamp",Instant.now().toString(),"details",Map.of()));}catch(RuntimeException expected){for(Throwable cause=expected;cause!=null;cause=cause.getCause())if(cause instanceof SQLException sql&&"22001".equals(sql.getSQLState()))databaseFailure=true;}
            check.accept(databaseFailure&&operations.findAudit(prefix+"-failed-audit").isEmpty(),"AUDIT_REAL_SQL_FAILURE_ROLLS_BACK_APPEND");
            String business=prefix+"-business";var failureScope=new ExecutionScope(actor.withRequest("x".repeat(241)),run,workflow,snapshots);
            new TransactionTemplate(manager).execute(status->{runtime.createSession(business,user,workflow,Map.of("title","Synthetic committed business"));usage.audit(failureScope,"SYNTHETIC_FAILURE",workflow,Map.of("durationMs",1L));return null;});
            var finalChain=chain.verify(actor);
            check.accept(runtime.findSession(business).isPresent()&&"CONSISTENT".equals(finalChain.get("status"))&&Values.number(finalChain,"chainedRecords",-1)==auditCount+2,"AUDIT_SIDEPATH_FAILURE_PRESERVES_BUSINESS_COMMIT");
            // 新建最小上下文只重读DB字段，不实例化RunService、不执行模型/工具或内存队列恢复。
            runtimeStage[0]="REOPEN";
            try(var reloaded=open.get()){
                var restored=reloaded.getBean(RuntimeData.class);var persisted=restored.getRun(run).data();var node=Values.object(Values.object(persisted,"nodes"),"human");
                check.accept("WAITING_INPUT".equals(persisted.get("status"))&&"WAITING_INPUT".equals(node.get("status"))&&Values.number(Values.object(node,"output"),"checkpoint",-1)==1&&((List<?>)persisted.get("waitingInteractions")).contains(interaction),"WAITING_INPUT_REOPEN_RESTORES_CHECKPOINT_FIELDS");
                check.accept(Values.object(persisted,"resources").size()==2&&restored.queryMessages(user,session,null,null,10).size()==1&&restored.listEventsAfter(run,0,10).size()==2,"REOPEN_PRESERVES_SNAPSHOT_MESSAGE_EVENT_RELATIONS");
                check.accept(new PgAgentStateStore(restored).get(user,session,"agent",AgentState.class).isPresent()&&new PgNativeBaseStore(restored).get(namespace,"note").version()==1,"NATIVE_SDK_REOPEN_READ");
            }
            System.out.println("RUNTIME_LIVE_RESULT passed="+counts[0]+" failed="+counts[1]);
        }
    }
}catch(Throwable error){String sqlState="NONE";for(Throwable cause=error;cause!=null;cause=cause.getCause())if(cause instanceof SQLException sql)sqlState=Objects.toString(sql.getSQLState(),"NONE");System.out.println("RUNTIME_LIVE_FAILED stage="+runtimeStage[0]+" type="+error.getClass().getSimpleName()+" sqlState="+sqlState);System.exit(2);}
/exit
