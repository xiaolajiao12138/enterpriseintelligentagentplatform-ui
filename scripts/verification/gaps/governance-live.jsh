import com.fasterxml.jackson.databind.ObjectMapper;
import com.shenzhenenergy.newplatform.core.*;
import com.shenzhenenergy.newplatform.core.persistence.*;
import com.shenzhenenergy.newplatform.identity.*;
import com.shenzhenenergy.newplatform.runtime.*;
import com.shenzhenenergy.newplatform.operations.*;
import org.postgresql.ds.PGSimpleDataSource;
import org.mybatis.spring.*;
import org.springframework.core.io.FileSystemResource;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import java.util.*;
import java.util.concurrent.*;
import java.time.*;

// 将生产审计链的两个kind与锁键映射到本次合成命名空间，不碰主链和主链头。
class NamespacedStore extends RecordStore {
    final String prefix;boolean failAudit;
    NamespacedStore(RecordMapper mapper,ObjectMapper json,TransactionTemplate transaction,String prefix){super(mapper,json,transaction);this.prefix=prefix;}
    String namespace(String kind){return kind.equals("runtime-audit")?prefix+"-audit":kind.equals("operations-audit-head")?prefix+"-head":kind;}
    @Override public Optional<RecordDocument> find(String kind,String id){return super.find(namespace(kind),id);}
    @Override public List<RecordDocument> list(String kind){return super.list(namespace(kind));}
    @Override public RecordDocument create(String kind,String id,String owner,String resource,Map<String,Object> data){if(failAudit&&kind.equals("runtime-audit"))throw new IllegalStateException("SYNTHETIC_AUDIT_FAILURE");return super.create(namespace(kind),id,owner,resource,data);}
    @Override public RecordDocument save(String kind,String id,String owner,String resource,Map<String,Object> data){return super.save(namespace(kind),id,owner,resource,data);}
    @Override public <T>T locked(String key,java.util.function.Supplier<T> work){return super.locked(prefix+":"+key,work);}
}
int checks=0;
void check(String name,boolean condition){if(!condition)throw new AssertionError(name);checks++;System.out.println("PASS "+name);}
void probe() throws Exception {
    var ds=new PGSimpleDataSource();ds.setURL(System.getenv("GOVERNANCE_DB_URL"));ds.setUser(System.getenv("GOVERNANCE_DB_USER"));ds.setPassword(System.getenv("GOVERNANCE_DB_PASSWORD"));ds.setCurrentSchema("newplatform");
    try(var connection=ds.getConnection()){check("postgresql-exact-9.2.4",connection.getMetaData().getDatabaseProductVersion().startsWith("9.2.4"));}
    var factory=new SqlSessionFactoryBean();factory.setDataSource(ds);var configuration=new org.apache.ibatis.session.Configuration();configuration.setMapUnderscoreToCamelCase(true);factory.setConfiguration(configuration);factory.setMapperLocations(new FileSystemResource("server/src/main/resources/mapper/core/RecordMapper.xml"));
    var mapper=new SqlSessionTemplate(factory.getObject()).getMapper(RecordMapper.class);var json=new ObjectMapper();var manager=new DataSourceTransactionManager(ds);var transaction=new TransactionTemplate(manager);var records=new RecordStore(mapper,json,transaction);
    check("schema-newplatform",records.currentSchema().equals("newplatform"));
    String prefix="gap-governance-"+UUID.randomUUID().toString().substring(0,8);String adminId=prefix+"-admin",memberId=prefix+"-member",outsideId=prefix+"-outside",orgId=prefix+"-root",childId=prefix+"-child",model=prefix+"-model",resource=prefix+"-resource";
    var admin=new Actor(adminId,"合成治理探针",List.of(orgId),List.of("ADMIN"));
    var isolated=new NamespacedStore(mapper,json,transaction,prefix);var chain=new AuditChainService(isolated,manager);
    var pool=Executors.newFixedThreadPool(8);var jobs=new ArrayList<Future<?>>();try{for(int i=0;i<32;i++){final int n=i;jobs.add(pool.submit(()->chain.append(prefix+"-entry-"+n,adminId,resource,Map.of("id",prefix+"-entry-"+n,"userId",adminId,"action","SYNTHETIC_VERIFICATION","timestamp",Instant.now().toString()))));}for(var job:jobs)job.get(45,TimeUnit.SECONDS);}finally{pool.shutdownNow();}
    var verified=chain.verify(admin);check("pg-concurrent-sequence-and-head",Values.number(verified,"chainedRecords",0)==32&&"CONSISTENT".equals(verified.get("status")));
    var snapshot=isolated.list("runtime-audit").stream().map(row->row.data()).toList();var head=isolated.get("operations-audit-head","global").data();
    var changed=new ArrayList<>(snapshot);var row=new LinkedHashMap<>(changed.getFirst());row.put("action","SYNTHETIC_MODIFIED_SNAPSHOT");changed.set(0,row);check("modified-snapshot-detected",AuditChainService.verifySnapshot(changed,head).get("status").equals("INCONSISTENT"));
    var missing=new ArrayList<>(snapshot);missing.removeIf(item->Values.number(Values.object(item,"chain"),"sequence",0)==12);check("missing-middle-snapshot-detected",AuditChainService.verifySnapshot(missing,head).get("status").equals("INCONSISTENT"));
    var tail=new ArrayList<>(snapshot);tail.removeIf(item->Values.number(Values.object(item,"chain"),"sequence",0)==32);check("missing-tail-detected-by-head",AuditChainService.verifySnapshot(tail,head).get("status").equals("INCONSISTENT"));
    check("missing-head-detected",AuditChainService.verifySnapshot(snapshot,Map.of()).get("status").equals("INCONSISTENT"));
    isolated.failAudit=true;var failureUsage=new UsageService(isolated,null,chain);String business=prefix+"-business";
    transaction.execute(status->{records.create("gap-governance-business",business,adminId,null,Map.of("synthetic",true));failureUsage.audit(new ExecutionScope(admin,prefix+"-run",resource,Map.of()),"SYNTHETIC_FAILURE",resource,Map.of());return null;});
    check("requires-new-audit-failure-preserves-business-commit",records.find("gap-governance-business",business).isPresent());isolated.failAudit=false;
    // 以下仅创建全新模拟主体和限定合成模型的组织配额，不修改任何既有人或全局配额。
    records.create("organization",orgId,null,null,Map.of("id",orgId,"name","合成治理根组织","parentId","","type","DEPARTMENT"));records.create("organization",childId,null,null,Map.of("id",childId,"name","合成治理子组织","parentId",orgId,"type","DEPARTMENT"));
    for(String user:List.of(adminId,memberId,outsideId)){List<String> orgs=user.equals(adminId)?List.of(orgId):user.equals(memberId)?List.of(childId):List.of();records.create("user",user,user,null,Map.of("id",user,"name",user,"roles",user.equals(adminId)?List.of("ADMIN"):List.of("USER"),"orgIds",orgs,"enabled",true,"source","SYNTHETIC_VERIFICATION"));}
    String quota=prefix+"-org-quota";records.create("runtime-quota",quota,adminId,null,Map.of("id",quota,"subjectType","ORG","subjectId",orgId,"orgScope","SUBTREE","period","TOTAL","modelId",model,"maxTokens",100,"enabled",true,"enforcement","BLOCK"));
    for(String user:List.of(adminId,memberId)){String call=prefix+"-call-"+(user.equals(adminId)?"admin":"member");String run=prefix+"-run-"+(user.equals(adminId)?"admin":"member");records.create("runtime-run",run,user,resource,Map.of("id",run,"runId",run,"resourceId",resource,"userId",user,"status","COMPLETED","acceptedAt","2026-01-01T10:00:00Z","input","SYNTHETIC_PRIVATE_BODY","result",Map.of("synthetic","SYNTHETIC_PRIVATE_BODY"),"events",List.of("SYNTHETIC_PRIVATE_BODY")));records.create("runtime-usage",call,user,model,Map.of("id",call,"runId",run,"userId",user,"orgIds",user.equals(adminId)?List.of(orgId):List.of(childId),"modelId",model,"status","SETTLED","outcome","SUCCEEDED","totalTokens",user.equals(adminId)?10:5,"startedAt","2026-01-01T10:00:00Z"));}
    // HTTP审计筛选使用明确未纳链的合成历史样例，不插入或修改主链序号。
    String legacy=prefix+"-legacy-audit";records.create("runtime-audit",legacy,memberId,resource,Map.of("id",legacy,"userId",memberId,"orgIds",List.of(childId),"resourceId",resource,"module","MCP","action","CAPABILITY_FAILED","timestamp","2026-01-01T10:00:00Z","details",Map.of("toolName","synthetic.metadata-probe","errorCode","SYNTHETIC_FAILURE","durationMs",17,"input","SYNTHETIC_PRIVATE_BODY")));
    var fixture=Map.of("prefix",prefix,"adminId",adminId,"memberId",memberId,"outsideId",outsideId,"orgId",orgId,"childId",childId,"modelId",model,"resourceId",resource,"quotaId",quota);
    java.nio.file.Files.writeString(java.nio.file.Path.of(System.getProperty("governance.fixture")),json.writeValueAsString(fixture));
    check("isolated-chain-not-mutated-by-fault-injection",chain.verify(admin).get("status").equals("CONSISTENT"));
    System.out.println("GOVERNANCE_LIVE_JSH_PASSED checks="+checks);
}
try{probe();}catch(Throwable error){System.out.println("FAIL "+error.getClass().getSimpleName()+": "+error.getMessage());}
/exit
