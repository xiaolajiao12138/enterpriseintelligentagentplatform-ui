import com.fasterxml.jackson.databind.ObjectMapper;
import com.shenzhenenergy.newplatform.core.*;
import com.shenzhenenergy.newplatform.core.persistence.*;
import com.shenzhenenergy.newplatform.identity.*;
import com.shenzhenenergy.newplatform.runtime.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.postgresql.ds.PGSimpleDataSource;
import org.mybatis.spring.*;
import org.springframework.core.io.FileSystemResource;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.reactive.function.client.WebClient;

// 直接调用当前jar中的计量服务；不初始化Boot、恢复Run或调用任何提供商。
var passed = new AtomicInteger();
var failed = new AtomicInteger();
void require(boolean condition,String name) {if(!condition)throw new AssertionError(name);passed.incrementAndGet();System.out.println("PASS "+name);}
ExecutionScope scopeFor(Actor actor,String model,String prefix) {return new ExecutionScope(actor,prefix+"-run-"+UUID.randomUUID(),model,Map.of(model,Map.of("publishedVersion",7,"config",Map.of("priceVersion","synthetic-price-v1"))));}
boolean denied(Runnable work) {try{work.run();return false;}catch(ApiException error){return error.status()==429&&"QUOTA_EXCEEDED".equals(error.code());}}

void probe() throws Exception {
    var ds=new PGSimpleDataSource();ds.setURL(System.getenv("USAGE_PROBE_DB_URL"));ds.setUser(System.getenv("USAGE_PROBE_DB_USER"));ds.setPassword(System.getenv("USAGE_PROBE_DB_PASSWORD"));ds.setCurrentSchema("newplatform");
    try(var connection=ds.getConnection()) {
        String version=connection.getMetaData().getDatabaseProductVersion();require(version.startsWith("9.2.4"),"postgresql-exact-9.2.4");System.out.println("DATABASE_VERSION="+version);
        try(var statement=connection.createStatement();var rows=statement.executeQuery("SELECT current_schema()")){rows.next();require("newplatform".equals(rows.getString(1)),"database-schema-newplatform");}
    }
    var config=new org.apache.ibatis.session.Configuration();config.setMapUnderscoreToCamelCase(true);
    var factory=new SqlSessionFactoryBean();factory.setDataSource(ds);factory.setConfiguration(config);factory.setMapperLocations(new FileSystemResource("server/src/main/resources/mapper/core/RecordMapper.xml"));
    var sessions=new SqlSessionTemplate(factory.getObject());var mapper=sessions.getMapper(RecordMapper.class);var json=new ObjectMapper();
    var records=new RecordStore(mapper,json,new TransactionTemplate(new DataSourceTransactionManager(ds)));require("newplatform".equals(records.currentSchema()),"real-mapper-xml-loaded");
    String prefix="accept-run-usage-policy-"+UUID.randomUUID();String user=prefix+"-user";System.out.println("NAMESPACE="+prefix);
    records.create("user",user,user,null,Map.of("id",user,"name","合成额度探针","orgIds",List.of(),"roles",List.of("USER"),"enabled",true));
    var identities=new IdentityService(records,"mock","","",WebClient.builder(),"","",new SecretService("runtime",json));
    var actor=identities.actor(user);var admin=new Actor(prefix+"-admin","合成探针维护者",List.of(),List.of("ADMIN"));var usage=new UsageService(records,identities,new com.shenzhenenergy.newplatform.operations.AuditChainService(records,new DataSourceTransactionManager(ds)));
    try {
        String callsModel=prefix+"-calls",callsQuota=prefix+"-calls-quota";
        usage.quota(admin,Map.of("id",callsQuota,"subjectType","USER","subjectId",user,"modelId",callsModel,"period","TOTAL","maxCalls",1));
        String call=usage.begin(scopeFor(actor,callsModel,prefix),callsModel,"CHAT",11,5);
        require("RESERVED".equals(records.get("runtime-usage",call).data().get("status")),"max-calls-equal-limit-accepted");
        long before=records.list("runtime-usage").stream().filter(row->user.equals(row.ownerId())).count();
        require(denied(()->usage.begin(scopeFor(actor,callsModel,prefix),callsModel,"CHAT",11,5))&&before==records.list("runtime-usage").stream().filter(row->user.equals(row.ownerId())).count(),"max-calls-limit-plus-one-denied-without-ledger");
        require(denied(()->usage.begin(scopeFor(actor,callsModel,prefix),callsModel,"CHAT",11,5))&&records.list("runtime-notification").stream().filter(row->user.equals(row.ownerId())&&callsQuota.equals(row.data().get("quotaId"))).count()==1,"repeated-limit-denial-one-notification");
        usage.success(call,Map.of("prompt_tokens",11,"completion_tokens",5,"total_tokens",16));
        require(denied(()->usage.begin(scopeFor(actor,callsModel,prefix),callsModel,"CHAT",0,0)),"settled-call-still-counts-against-total-call-limit");

        String tokenModel=prefix+"-tokens";
        usage.quota(admin,Map.of("id",prefix+"-tokens-quota","subjectType","USER","subjectId",user,"modelId",tokenModel,"period","TOTAL","maxTokens",16));
        String token=usage.begin(scopeFor(actor,tokenModel,prefix),tokenModel,"CHAT",11,5);var reserved=records.get("runtime-usage",token);
        require(((Number)reserved.data().get("reservedTokens")).longValue()==16&&Boolean.TRUE.equals(reserved.data().get("tokenBoundVerified")),"max-tokens-equal-limit-reserved");
        require(denied(()->usage.begin(scopeFor(actor,tokenModel,prefix),tokenModel,"CHAT",0,1)),"max-tokens-limit-plus-one-denied");
        require(!token.equals(call)&&reserved.data().get("callId").equals(token)&&reserved.data().get("modelVersion").equals(7)&&reserved.data().get("priceVersion").equals("synthetic-price-v1"),"independent-per-call-ledger-and-model-price-version");
        usage.success(token,Map.of("prompt_tokens",11,"completion_tokens",5,"total_tokens",16));var settled=records.get("runtime-usage",token);
        require("SETTLED".equals(settled.data().get("status"))&&((Number)settled.data().get("totalTokens")).longValue()==16&&((Number)settled.data().get("reservedTokens")).longValue()==0,"provided-usage-settles-and-releases-reservation");
        usage.success(token,Map.of("total_tokens",999));usage.failed(token,"SECOND_FAILURE");usage.settle(token,Map.of("total_tokens",555),"CANCELLED");var repeated=records.get("runtime-usage",token);
        require(repeated.version()==settled.version()&&repeated.data().equals(settled.data()),"repeated-success-failure-settle-preserves-first-settlement");
        require(denied(()->usage.begin(scopeFor(actor,tokenModel,prefix),tokenModel,"CHAT",0,1)),"settled-tokens-still-enforce-total-limit");
        String zero=usage.begin(scopeFor(actor,tokenModel,prefix),tokenModel,"CHAT",0,0);usage.success(zero,Map.of("total_tokens",0));
        require("SETTLED".equals(records.get("runtime-usage",zero).data().get("status")),"zero-additional-bound-accepted-at-exact-token-limit");

        String concurrentModel=prefix+"-concurrent";String concurrent=usage.begin(scopeFor(actor,concurrentModel,prefix),concurrentModel,"CHAT",11,5);long priorVersion=records.get("runtime-usage",concurrent).version();
        var pool=Executors.newFixedThreadPool(8);var ready=new CountDownLatch(8);var start=new CountDownLatch(1);var futures=new ArrayList<Future<?>>();
        try{for(int i=0;i<8;i++)futures.add(pool.submit(()->{ready.countDown();try{start.await();usage.success(concurrent,Map.of("total_tokens",16));}catch(InterruptedException error){Thread.currentThread().interrupt();throw new RuntimeException(error);}}));if(!ready.await(10,TimeUnit.SECONDS))throw new AssertionError("settlement workers not ready");start.countDown();for(var future:futures)future.get(20,TimeUnit.SECONDS);}finally{start.countDown();pool.shutdownNow();}
        var won=records.get("runtime-usage",concurrent);
        require(won.version()==priorVersion+1&&"SETTLED".equals(won.data().get("status"))&&((Number)won.data().get("totalTokens")).longValue()==16,"eight-concurrent-settlements-write-once");

        String unknownModel=prefix+"-unknown";
        usage.quota(admin,Map.of("id",prefix+"-unknown-quota","subjectType","USER","subjectId",user,"modelId",unknownModel,"period","TOTAL","maxConcurrent",1));
        String unknown=usage.begin(scopeFor(actor,unknownModel,prefix),unknownModel,"CHAT",11,5);
        require(denied(()->usage.begin(scopeFor(actor,unknownModel,prefix),unknownModel,"CHAT",0,0)),"max-concurrent-plus-one-denied");
        usage.failed(unknown,"SYNTHETIC_CANCELLED");var unknownRow=records.get("runtime-usage",unknown);
        require("UNKNOWN".equals(unknownRow.data().get("status"))&&((Number)unknownRow.data().get("reservedTokens")).longValue()==16,"unknown-usage-retains-token-reservation");
        String afterUnknown=usage.begin(scopeFor(actor,unknownModel,prefix),unknownModel,"CHAT",0,0);usage.success(afterUnknown,Map.of("total_tokens",0));
        require(!afterUnknown.equals(unknown)&&"SETTLED".equals(records.get("runtime-usage",afterUnknown).data().get("status")),"unknown-usage-releases-concurrent-slot");
        usage.success(unknown,Map.of("total_tokens",100));
        require(records.get("runtime-usage",unknown).version()==unknownRow.version()&&records.get("runtime-usage",unknown).data().equals(unknownRow.data()),"late-settlement-cannot-rewrite-unknown-terminal-ledger");

        String estimatedModel=prefix+"-estimated";String estimated=usage.begin(scopeFor(actor,estimatedModel,prefix),estimatedModel,"CHAT",-1,5);var estimate=records.get("runtime-usage",estimated).data();
        require(Boolean.FALSE.equals(estimate.get("tokenBoundVerified"))&&"ESTIMATED".equals(estimate.get("tokenEnforcement")),"unknown-input-bound-explicitly-estimated");
        usage.settle(estimated,Map.of("input_tokens",2,"output_tokens",3),"CANCELLED");var partial=records.get("runtime-usage",estimated).data();
        require("SETTLED".equals(partial.get("status"))&&"FAILED".equals(partial.get("outcome"))&&"CANCELLED".equals(partial.get("errorCode"))&&((Number)partial.get("totalTokens")).longValue()==5,"partial-actual-usage-preserved-on-cancellation");
        require(usage.usage(actor).stream().allMatch(row->user.equals(row.get("userId"))),"usage-query-only-synthetic-user-ledger");
    } finally {
        // 仅收尾本命名空间的未知调用；不删除账本、配额或告警，也不触碰其他任务记录。
        for(var row:records.list("runtime-usage"))if(user.equals(row.ownerId())&&"RESERVED".equals(row.data().get("status")))usage.failed(row.id(),"SYNTHETIC_PROBE_FINISHED");
        require(records.list("runtime-usage").stream().noneMatch(row->user.equals(row.ownerId())&&"RESERVED".equals(row.data().get("status"))),"synthetic-namespace-no-reserved-ledger-remains");
        System.out.println("USAGE_POLICY_NO_RESERVED_REMAINS");
    }
}
try{probe();}catch(Throwable error){failed.incrementAndGet();System.out.println("FAIL usage-policy-probe "+error.getClass().getSimpleName()+": "+error.getMessage());error.printStackTrace(System.out);}
System.out.println("USAGE_POLICY_RESULT passed="+passed.get()+" failed="+failed.get());
/exit
