import com.fasterxml.jackson.databind.*;
import com.shenzhenenergy.newplatform.core.*;
import com.shenzhenenergy.newplatform.core.persistence.*;
import com.shenzhenenergy.newplatform.identity.Actor;
import com.shenzhenenergy.newplatform.operations.RetentionService;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermission;
import java.security.MessageDigest;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.postgresql.ds.PGSimpleDataSource;
import org.mybatis.spring.*;
import org.springframework.core.io.FileSystemResource;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
// 精简MyBatis与真实9.2.4；不启动Boot、Run恢复、知识处理或定时器。
var passed=new AtomicInteger();
var failed=new AtomicInteger();
void require(boolean value,String name){if(!value)throw new AssertionError(name);passed.incrementAndGet();System.out.println("PASS "+name);}
String hash(byte[] bytes)throws Exception{return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));}
var ds=new PGSimpleDataSource();
ds.setURL(System.getenv("RETENTION_PROBE_DB_URL"));
ds.setUser(System.getenv("RETENTION_PROBE_DB_USER"));
ds.setPassword(System.getenv("RETENTION_PROBE_DB_PASSWORD"));
ds.setCurrentSchema("newplatform");
var config=new org.apache.ibatis.session.Configuration();
config.setMapUnderscoreToCamelCase(true);
var factory=new SqlSessionFactoryBean();
factory.setDataSource(ds);factory.setConfiguration(config);
factory.setMapperLocations(new FileSystemResource("server/src/main/resources/mapper/core/RecordMapper.xml"));
var sessions=new SqlSessionTemplate(factory.getObject());
var mapper=sessions.getMapper(RecordMapper.class);
var json=new ObjectMapper();
var store=new RecordStore(mapper,json,new TransactionTemplate(new DataSourceTransactionManager(ds)));
var admin=new Actor("accept-retention-admin","保留验收",List.of(),List.of("ADMIN"));
var ordinary=new Actor("accept-retention-ordinary","普通用户",List.of(),List.of("USER"));
var prefix="accept-retention-"+UUID.randomUUID();
var owner=prefix+"-owner";
var out=Path.of(System.getenv("RETENTION_PROBE_OUTPUT"));
var service=new RetentionService(store,json,Path.of("runtime").toAbsolutePath().toString(),0,0,0,0,0);
var zero=new RetentionService.Policy(0,0,0,0,0);
var originals=new LinkedHashMap<String,RecordDocument>();
var old=Instant.now().minus(Duration.ofDays(3)).toString();
var recent=Instant.now().toString();
var activeRun=new java.util.concurrent.atomic.AtomicReference<String>();
var reservedUsage=new java.util.concurrent.atomic.AtomicReference<String>();

// 回写时间仅命中本探针专用UUID/owner，用于覆盖业务数据缺少时间字段的旧快照。
RecordDocument seed(String kind,String id,String resource,Map<String,Object> data,String at)throws Exception{
    store.create(kind,id,owner,resource,data);
    try(var connection=ds.getConnection();var statement=connection.prepareStatement("UPDATE platform_record SET created_at=?,updated_at=? WHERE kind=? AND id=? AND owner_id=?")){
        var timestamp=java.sql.Timestamp.from(Instant.parse(at));statement.setTimestamp(1,timestamp);statement.setTimestamp(2,timestamp);statement.setString(3,kind);statement.setString(4,id);statement.setString(5,owner);if(statement.executeUpdate()!=1)throw new AssertionError("synthetic seed ownership mismatch");
    }
    var result=store.get(kind,id);originals.put(kind+"\u0000"+id,result);return result;
}
boolean archived(List<RetentionService.ArchiveMetadata> rows,String kind,String id){return rows.stream().anyMatch(row->row.sourceKind().equals(kind)&&row.sourceId().equals(id)&&row.status().equals("ARCHIVED"));}

void probe()throws Exception{
    try(var connection=ds.getConnection()){
        String version=connection.getMetaData().getDatabaseProductVersion();require(version.equals("9.2.4"),"postgresql-exact-9.2.4");System.out.println("DATABASE_VERSION="+version);
    }
    require(store.currentSchema().equals("newplatform"),"real-mapper-schema-newplatform");
    System.out.println("NAMESPACE="+prefix);
    require(service.policy(admin).equals(zero),"five-domain-default-zero");
    var disabled=service.archive(admin).get(30,TimeUnit.SECONDS);
    require(disabled.scanned()==0&&disabled.archived()==0&&disabled.originalDataRetained(),"default-disabled-no-archive");
    boolean denied=false;try{service.policy(ordinary);}catch(ApiException expected){denied=expected.status()==403;}
    require(denied,"ordinary-policy-denied");
    denied=false;try{service.archives(ordinary);}catch(ApiException expected){denied=expected.status()==403;}
    require(denied,"ordinary-archive-metadata-denied");
    denied=false;try{service.archive(ordinary);}catch(ApiException expected){denied=expected.status()==403;}
    require(denied,"ordinary-manual-archive-denied");
    boolean invalid=false;try{service.savePolicy(admin,new RetentionService.Policy(-1,0,0,0,0));}catch(ApiException expected){invalid=expected.status()==400;}
    require(invalid,"negative-policy-rejected");
    invalid=false;try{service.savePolicy(admin,new RetentionService.Policy(36501,0,0,0,0));}catch(ApiException expected){invalid=expected.status()==400;}
    require(invalid,"unbounded-policy-rejected");
    invalid=false;try{service.savePolicy(admin,new RetentionService.Policy(null,0,0,0,0));}catch(ApiException expected){invalid=expected.status()==400;}
    require(invalid,"incomplete-policy-rejected");
    String session=prefix+"-session",run=prefix+"-complete",active=prefix+"-active-session",waiting=prefix+"-waiting";
    seed("runtime-session",session,"",Map.of("id",session,"title","PRIVATE-RETENTION-CANARY","createdAt",old),old);
    seed("runtime-run",run,"",Map.of("id",run,"runId",run,"sessionId",session,"status","COMPLETED","acceptedAt",old,"finishedAt",old,"attachmentIds",List.of()),old);
    seed("runtime-message",prefix+"-message",session,Map.of("id",prefix+"-message","sessionId",session,"runId",run,"createdAt",old,"content","PRIVATE-RETENTION-CANARY"),old);
    seed("runtime-event",prefix+"-event",run,Map.of("runId",run,"sessionId",session,"sequence",1,"timestamp",old,"type","run.completed"),old);
    seed("runtime-interaction",prefix+"-interaction",run,Map.of("runId",run,"status","RESPONDED","createdAt",old,"respondedAt",old),old);
    seed("runtime-session",prefix+"-recent-session","",Map.of("createdAt",recent),recent);
    seed("runtime-session",active,"",Map.of("createdAt",old),old);
    seed("runtime-run",waiting,"",Map.of("id",waiting,"runId",waiting,"sessionId",active,"status","WAITING_INPUT","acceptedAt",old,"attachmentIds",List.of()),old);activeRun.set(waiting);
    String file=prefix+"-file",activeFile=prefix+"-active-file",localFile=prefix+"-local-file";
    var storage=Map.<String,Object>of("backend","s3","endpoint","http://127.0.0.1:19000","bucket","retention-fixture","key",prefix,"region","fixture","pathStyle",true,"accessKeyCredentialRef","FILE:retention-access","secretKeyCredentialRef","FILE:retention-secret");
    byte[] binary=new byte[]{0,1,2,3,(byte)255,23,45};Path binaryPath=out.resolve(prefix+"-source.bin");Files.write(binaryPath,binary);
    seed("file",file,"",Map.of("id",file,"name","retention.bin","createdAt",old,"storage",storage,"size",binary.length,"sha256",hash(binary)),old);
    seed("file",localFile,"",Map.of("id",localFile,"name","legacy.bin","createdAt",old),old);
    seed("file",prefix+"-recent-file","",Map.of("id",prefix+"-recent-file","createdAt",recent),recent);
    seed("file",activeFile,"",Map.of("id",activeFile,"createdAt",old),old);
    String doc=prefix+"-doc",resource=prefix+"-knowledge",previousDoc=prefix+"-previous-doc";
    seed("knowledge-document",doc,resource,Map.of("id",doc,"sourceVersion",2,"fileId",activeFile,"activeGeneration","active-gen","jobId","active-gen","createdAt",old),old);
    seed("knowledge-document-version",doc+":1",resource,Map.of("id",doc,"sourceVersion",1,"fileId",file,"activeGeneration","old-gen","createdAt",old),old);
    seed("knowledge-document-version",doc+":2",resource,Map.of("id",doc,"sourceVersion",2,"fileId",activeFile,"activeGeneration","active-gen","createdAt",old),old);
    seed("knowledge-document-version",doc+":recent",resource,Map.of("id",doc,"sourceVersion",0,"createdAt",recent),recent);
    seed("knowledge-chunk",prefix+"-old-chunk",resource,Map.of("documentId",doc,"sourceVersion",1,"generation","old-gen","text","PRIVATE-KNOWLEDGE-CANARY"),old);
    seed("knowledge-chunk",prefix+"-active-chunk",resource,Map.of("documentId",doc,"sourceVersion",2,"generation","active-gen","text","ACTIVE-KNOWLEDGE-CANARY"),old);
    seed("knowledge-document",previousDoc,resource,Map.of("id",previousDoc,"sourceVersion",3,"jobId","new-pending","previousIndex",Map.of("sourceVersion",2,"activeGeneration","fallback-gen","fileId",activeFile)),old);
    seed("knowledge-document-version",previousDoc+":2",resource,Map.of("id",previousDoc,"sourceVersion",2,"activeGeneration","fallback-gen","createdAt",old),old);
    seed("knowledge-chunk",prefix+"-fallback-chunk",resource,Map.of("documentId",previousDoc,"sourceVersion",2,"generation","fallback-gen"),old);
    seed("runtime-usage",prefix+"-settled","",Map.of("status","SETTLED","finishedAt",old,"startedAt",old,"totalTokens",7),old);
    seed("runtime-usage",prefix+"-recent-usage","",Map.of("status","SETTLED","finishedAt",recent,"startedAt",recent,"totalTokens",9),recent);
    seed("runtime-usage",prefix+"-reserved","",Map.of("status","RESERVED","startedAt",old,"reservedTokens",12),old);reservedUsage.set(prefix+"-reserved");
    seed("runtime-usage",prefix+"-unknown","",Map.of("status","UNKNOWN","finishedAt",old,"startedAt",old,"reservedTokens",13),old);
    seed("runtime-audit",prefix+"-audit","",Map.of("timestamp",old,"action","RETENTION_PROBE"),old);
    seed("runtime-audit",prefix+"-recent-audit","",Map.of("timestamp",recent,"action","RETENTION_PROBE"),recent);
    seed("retention-probe-other",prefix+"-sentinel","",Map.of("createdAt",old),old);
    var enabled=new RetentionService.Policy(1,1,1,1,1);service.savePolicy(admin,enabled);
    require(new RetentionService(store,json,"runtime",0,0,0,0,0).policy(admin).equals(enabled),"policy-persists-through-real-mapper");
    var first=service.archive(admin).get(180,TimeUnit.SECONDS);
    require(first.failed()==0&&first.originalDataRetained(),"archive-task-completed-without-destruction");
    var all=service.archives(admin);var own=all.stream().filter(row->row.sourceId().startsWith(prefix)).toList();
    require(archived(own,"runtime-session",session)&&archived(own,"runtime-message",prefix+"-message")&&archived(own,"runtime-run",run)&&archived(own,"runtime-event",prefix+"-event")&&archived(own,"runtime-interaction",prefix+"-interaction"),"session-terminal-history-archived");
    require(!archived(own,"runtime-session",active)&&!archived(own,"runtime-run",waiting),"session-waiting-input-protected");
    require(!archived(own,"runtime-session",prefix+"-recent-session"),"session-not-due-protected");
    require(archived(own,"file",file)&&archived(own,"file",localFile)&&!archived(own,"file",activeFile)&&!archived(own,"file",prefix+"-recent-file"),"file-due-recent-and-active-source-selection");
    require(archived(own,"knowledge-document-version",doc+":1")&&archived(own,"knowledge-chunk",prefix+"-old-chunk")&&!archived(own,"knowledge-document-version",doc+":2")&&!archived(own,"knowledge-chunk",prefix+"-active-chunk"),"knowledge-old-versions-only-active-protected");
    require(!archived(own,"knowledge-document-version",previousDoc+":2")&&!archived(own,"knowledge-chunk",prefix+"-fallback-chunk")&&!archived(own,"knowledge-document-version",doc+":recent"),"knowledge-fallback-and-recent-protected");
    require(archived(own,"runtime-usage",prefix+"-settled")&&!archived(own,"runtime-usage",prefix+"-reserved")&&!archived(own,"runtime-usage",prefix+"-unknown")&&!archived(own,"runtime-usage",prefix+"-recent-usage"),"usage-only-due-settled-archived");
    require(archived(own,"runtime-audit",prefix+"-audit")&&!archived(own,"runtime-audit",prefix+"-recent-audit"),"audit-due-and-not-due-selection");
    require(own.stream().map(row->row.domain()).collect(java.util.stream.Collectors.toSet()).equals(Set.of("session","file","knowledge","usage","audit")),"all-five-domains-have-real-artifacts");
    require(!archived(own,"retention-probe-other",prefix+"-sentinel"),"fixed-kind-domain-whitelist");
    boolean integrity=true,readOnly=true;for(var row:own){Path path=Path.of("runtime").resolve(row.path());integrity&=hash(Files.readAllBytes(path)).equals(row.sha256());readOnly&=!Files.getPosixFilePermissions(path).contains(PosixFilePermission.OWNER_WRITE);}
    require(integrity&&own.stream().allMatch(row->!row.anchorAt().isBlank()&&row.sourceVersion()>0),"every-archive-sha-source-version-and-anchor-valid");
    require(readOnly,"archive-artifacts-owner-read-only");
    var fileArchive=own.stream().filter(row->row.sourceKind().equals("file")&&row.sourceId().equals(file)).findFirst().orElseThrow();
    var body=json.readTree(Files.readAllBytes(Path.of("runtime").resolve(fileArchive.path())));
    require(body.at("/source/data/storage").equals(json.valueToTree(storage))&&body.get("storageReference").equals(json.valueToTree(storage)),"file-original-storage-reference-retained");
    require(Arrays.equals(binary,Files.readAllBytes(binaryPath))&&!body.toString().contains(Base64.getEncoder().encodeToString(binary)),"binary-source-unchanged-and-not-json-copied");
    require(!json.writeValueAsString(own).contains("PRIVATE-RETENTION-CANARY")&&!json.writeValueAsString(own).contains("PRIVATE-KNOWLEDGE-CANARY"),"admin-list-metadata-excludes-private-content");
    var hashes=new LinkedHashMap<String,String>();for(var row:own)hashes.put(row.id(),row.sha256());
    var second=service.archive(admin).get(180,TimeUnit.SECONDS);var ownAgain=service.archives(admin).stream().filter(row->row.sourceId().startsWith(prefix)).toList();
    require(second.archived()==0&&second.failed()==0&&ownAgain.size()==own.size()&&ownAgain.stream().allMatch(row->hashes.get(row.id()).equals(row.sha256())),"repeat-sweep-stable-id-and-content-idempotency");
    boolean untouched=true;for(var original:originals.values()){var after=store.get(original.kind(),original.id());untouched&=after.version()==original.version()&&after.data().equals(original.data());}
    require(untouched,"all-online-records-remain-unchanged-including-ledger-and-audit");
    require(store.get("runtime-usage",prefix+"-settled").data().get("totalTokens").equals(7)&&store.get("runtime-audit",prefix+"-audit").data().get("action").equals("RETENTION_PROBE"),"quota-ledger-and-audit-not-truncated-or-deleted");
    Files.writeString(out.resolve("artifacts.json"),json.writerWithDefaultPrettyPrinter().writeValueAsString(own)+"\n");
}

try{probe();}catch(Throwable error){failed.incrementAndGet();System.out.println("FAIL retention-probe "+error.getClass().getSimpleName()+": "+error.getMessage());error.printStackTrace(System.out);}finally{
    try{service.savePolicy(admin,zero);if(!service.policy(admin).equals(zero))throw new AssertionError("policy not restored");System.out.println("RETENTION_POLICY_RESTORED_ZERO");}catch(Throwable error){failed.incrementAndGet();System.out.println("FAIL policy-restore "+error.getClass().getSimpleName());}
    // 合成活动记录只由本探针收尾为终态，避免污染后续重启/配额验收；不删除任何审计或账本。
    if(activeRun.get()!=null){var row=store.get("runtime-run",activeRun.get());var data=new LinkedHashMap<>(row.data());data.put("status","INTERRUPTED");data.put("finishedAt",Instant.now().toString());store.save(row.kind(),row.id(),row.ownerId(),row.resourceId(),data);}
    if(reservedUsage.get()!=null){var row=store.get("runtime-usage",reservedUsage.get());var data=new LinkedHashMap<>(row.data());data.put("status","UNKNOWN");data.put("finishedAt",Instant.now().toString());store.save(row.kind(),row.id(),row.ownerId(),row.resourceId(),data);}
    service.close();
}
System.out.println("RETENTION_RESULT passed="+passed.get()+" failed="+failed.get());
/exit
