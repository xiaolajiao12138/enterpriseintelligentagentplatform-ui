import java.nio.file.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.time.*;
import java.sql.*;
import java.lang.reflect.*;
import java.security.MessageDigest;
import javax.sql.DataSource;
import org.apache.ibatis.builder.xml.XMLMapperBuilder;
import org.apache.ibatis.session.*;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.web.reactive.function.client.WebClient;
import com.shenzhenenergy.newplatform.core.*;
import com.shenzhenenergy.newplatform.migration.*;
import com.shenzhenenergy.newplatform.persistence.files.*;
import com.shenzhenenergy.newplatform.persistence.memory.*;
import com.shenzhenenergy.newplatform.persistence.identity.*;
import com.shenzhenenergy.newplatform.persistence.access.*;
import com.shenzhenenergy.newplatform.persistence.assets.*;
import com.shenzhenenergy.newplatform.persistence.runtime.*;
import com.shenzhenenergy.newplatform.persistence.knowledge.*;
import com.shenzhenenergy.newplatform.persistence.shared.*;
import com.shenzhenenergy.newplatform.identity.*;
import com.shenzhenenergy.newplatform.knowledge.*;
import com.shenzhenenergy.newplatform.knowledge.storage.*;

/** 仅计算合成fixture的SHA-256，不替代生产文件持久化或内容校验。 */
class SyntheticDigest {
    static String hash(byte[] bytes){try{return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));}catch(java.security.NoSuchAlgorithmException failure){throw new IllegalStateException("SHA256_UNAVAILABLE");}}
}

/** 仅替代外部S3读取边界；文件大小/hash真实校验，数据库和目录逻辑仍为生产实现。 */
class FrozenS3Fixture extends FileStorageService {
    final Path fixture; final StorageReference expected; int opens;
    FrozenS3Fixture(Path root,Path fixture,StorageReference expected){super(root.toString());this.fixture=fixture;this.expected=expected;}
    /** S3读取只接受本fixture冻结引用，local读取继续运行真实实现。 */
    @Override public MaterializedFile open(StorageReference reference,long size,String hash){
        if(!"s3".equals(reference.backend()))return super.open(reference,size,hash);
        try{if(!expected.equals(reference)||Files.size(fixture)!=size||!SyntheticDigest.hash(Files.readAllBytes(fixture)).equals(hash))throw new IllegalStateException("S3_FIXTURE_REFERENCE_MISMATCH");}
        catch(java.io.IOException failure){throw new IllegalStateException("S3_FIXTURE_READ_FAILED");}
        opens++;return new MaterializedFile(fixture,false);
    }
}

/** 仅替代外部Qdrant删除边界，制造一次失败；不伪装真实向量写入或Embedding。 */
class DeleteVectorFixture extends QdrantGateway {
    boolean failNext; int deletes; final Set<String> allowed; final Map<String,Object> expectedConfig;
    DeleteVectorFixture(Set<String> allowed,Map<String,Object> config){super(WebClient.builder(),null);this.allowed=allowed;this.expectedConfig=config;}
    /** 只模拟指定集合删除及一次可重试失败。 */
    @Override public void delete(Map<String,Object> config,String collection){
        if(!allowed.contains(collection)||!expectedConfig.equals(config))throw new IllegalStateException("VECTOR_FIXTURE_TARGET_MISMATCH");
        deletes++;if(failNext){failNext=false;throw new ApiException(503,"FIXTURE_DELETE_RETRY","synthetic deletion retry");}
    }
    /** 本回归不允许假造成功的向量集合创建。 */
    @Override public void create(Map<String,Object> config,String collection,int dimensions){throw new IllegalStateException("UNEXPECTED_VECTOR_CREATE");}
    /** 本回归不允许假造成功的向量写入。 */
    @Override public void upsert(Map<String,Object> config,String collection,List<Map<String,Object>> points){throw new IllegalStateException("UNEXPECTED_VECTOR_UPSERT");}
}

/** 仅管理本回归显式创建的MemoryService后台执行器，不注册调度或运行线程。 */
class MemoryServiceScope implements AutoCloseable {
    final MemoryService service;
    MemoryServiceScope(MemoryData data,PersistenceSupport support,AssetData assets,AccessService access,IdentityService identities,QdrantGateway vectors){service=new MemoryService(data,support,assets,access,identities,null,vectors,"","","");}
    MemoryServiceScope(MemoryData data,PersistenceSupport support,AssetData assets,AccessService access,IdentityService identities,QdrantGateway vectors,String model,String url,String credential){service=new MemoryService(data,support,assets,access,identities,null,vectors,model,url,credential);}
    /** 只关闭本fixture显式创建的执行器。 */
    @Override public void close(){service.close();}
}


/** 显式装配真实Data/Service并验证专用数据库；所有fixture仅保存合成内容。 */
class FilesMemoryLive {
    static String stage="PREPARE"; static int passed;
    static void check(boolean ok,String label){if(!ok){System.out.println("FAIL FILES_MEMORY_LIVE_"+label);throw new IllegalStateException(label);}passed++;System.out.println("PASS FILES_MEMORY_LIVE_"+label);}
    static Object invoke(Object target,String method,Class<?> type,Object arg)throws Exception{Method call=target.getClass().getDeclaredMethod(method,type);call.setAccessible(true);return call.invoke(target,arg);}
    static void process(MemoryService service)throws Exception{Method call=MemoryService.class.getDeclaredMethod("processCurrentJobs");call.setAccessible(true);call.invoke(service);}
    static Map<String,Object> file(String id,String owner,String hash,int size,String created,Map<String,Object> storage){var value=new LinkedHashMap<String,Object>();value.put("id",id);value.put("ownerId",owner);value.put("name","report.txt");value.put("size",(long)size);value.put("mimeType","text/plain");value.put("sha256",hash);value.put("runId","synthetic-diagnostic");value.put("category","UPLOAD");value.put("createdAt",created);if(storage!=null)value.put("storage",storage);return value;}
    static void prepare()throws Exception{
        var configuration=new Configuration();configuration.setMapUnderscoreToCamelCase(true);
        try(var paths=Files.walk(Path.of("newplatform/server/src/main/resources/mapper"))){for(var xml:paths.filter(path->path.toString().endsWith(".xml")).sorted().toList())try(var input=Files.newInputStream(xml)){new XMLMapperBuilder(input,configuration,xml.toString(),configuration.getSqlFragments()).parse();}}
        if(!configuration.getResultMap("com.shenzhenenergy.newplatform.persistence.files.FileMapper.PersonalEntryRowMap").getResultMappings().stream().anyMatch(x->"placementLifecycle".equals(x.getProperty())))throw new IllegalStateException("LIFECYCLE_MAPPING_MISSING");
        System.out.println("FILES_MEMORY_LIVE_PREPARED database=false mapperStatements="+configuration.getMappedStatementNames().stream().filter(x->x.contains(".")).count());
    }
    static void execute()throws Exception{
        String schema=MigrationOptions.identifier(System.getenv("FILES_MEMORY_LIVE_SCHEMA"));
        var properties=new Properties();properties.setProperty("currentSchema",schema);properties.setProperty("options","-c timezone=UTC -c statement_timeout=30000");properties.setProperty("connectTimeout","10");properties.setProperty("socketTimeout","60");
        var options=new MigrationOptions("verify",schema,schema,100,System.getenv("FILES_MEMORY_LIVE_DB_URL"),System.getenv("FILES_MEMORY_LIVE_DB_USER"),System.getenv("FILES_MEMORY_LIVE_DB_PASSWORD"),properties,null);
        stage="CONTEXT";
        try(var context=new AnnotationConfigApplicationContext()){
            context.registerBean(MigrationOptions.class,()->options);context.register(MigrationConfiguration.class);context.refresh();
            var source=context.getBean(DataSource.class);
            try(var connection=source.getConnection();var statement=connection.prepareStatement("SELECT current_database(),current_schema(),current_setting('server_version_num')");var rows=statement.executeQuery()){
                check(rows.next()&&System.getenv("FILES_MEMORY_LIVE_EXPECT_DATABASE").equals(rows.getString(1))&&schema.equals(rows.getString(2))&&"90204".equals(rows.getString(3)),"DATABASE_SCHEMA_EXACT_PG924");
            }
            // 恢复和worker会枚举待处理任务；专用schema必须没有其他用户的在途任务，绝不读取或执行其正文。
            try(var connection=source.getConnection();var statement=connection.prepareStatement("SELECT (SELECT COUNT(*) FROM file_write_job WHERE status_cd='VALID' AND job_status IN ('STAGED','RUNNING','FAILED','QUEUED'))+(SELECT COUNT(*) FROM memory_vector_job WHERE status_cd='VALID' AND job_status IN ('RUNNING','QUEUED','FAILED'))");var rows=statement.executeQuery()){
                check(rows.next()&&rows.getLong(1)==0,"DEDICATED_SCHEMA_HAS_NO_PREEXISTING_PENDING_TASKS");
            }
            var files=context.getBean(FileData.class);var memories=context.getBean(MemoryData.class);var support=context.getBean(PersistenceSupport.class);
            var fm=context.getBean(FileMapper.class);var mm=context.getBean(MemoryMapper.class);var identity=context.getBean(IdentityData.class);var assets=context.getBean(AssetData.class);
            var runtime=context.getBean(RuntimeData.class);var knowledge=context.getBean(KnowledgeData.class);
            var identities=new IdentityService(identity,new com.shenzhenenergy.newplatform.persistence.role.RoleData(context.getBean(com.shenzhenenergy.newplatform.persistence.role.RoleMapper.class),support),"mock","","",WebClient.builder(),"","",null,null);
            var access=new AccessService(context.getBean(AccessData.class),assets,runtime,identities);
            var catalog=new PersonalFileCatalog(files,support,access,knowledge,runtime);
            stage="PARENTS";
            String prefix="fm-live-"+UUID.randomUUID(),owner=prefix+"-user",model=prefix+"-model";
            System.out.println("FILES_MEMORY_LIVE_NAMESPACE="+prefix);
            identity.createUser(owner,owner,null,Map.of("name","Synthetic files memory verifier","enabled",true,"orgIds",List.of(),"roles",List.of()));
            Actor actor=identities.actor(owner);
            assets.createResource(model,owner,model,Map.of("id",model,"type","MODEL","name","Synthetic embedding metadata","config",Map.of("provider","OPENAI_COMPATIBLE","model","synthetic-not-called","capabilities",List.of("EMBEDDING"))));
            check(identity.findUser(owner).isPresent()&&assets.findResource(model).isPresent(),"PARENTS_CREATED_BY_REAL_DATA");
            Path root=Path.of(System.getenv("FILES_MEMORY_LIVE_OUTPUT")).resolve("runtime");Files.createDirectories(root.resolve("fixtures"));
            byte[] bytes="synthetic file recovery fixture".getBytes(StandardCharsets.UTF_8);String hash=SyntheticDigest.hash(bytes);Path object=root.resolve("fixtures/s3-object");Files.write(object,bytes);
            var reference=new StorageReference("s3","https://s3.invalid","fixture-region","fixture-bucket","frozen/original-key",true,"fixture/access-ref","fixture/secret-ref");
            var storage=new FrozenS3Fixture(root,object,reference);var fileService=new FileService(files,support,access,root.toString(),1048576L,storage,catalog,knowledge);
            String fileId=prefix+"-s3",jobId=fileId,business="2026-10-25T21:04:05.123456789+08:00";
            Map<String,Object> snapshot=file(fileId,owner,hash,bytes.length,business,support.map(reference));
            stage="FILE_SNAPSHOT";
            files.createFileWriteJob(jobId,owner,"",Map.of("status","STAGED","file",snapshot,"relativePath","original/sub/report.txt","updatedAt",business));
            var storedJob=fm.findFileWriteJob(jobId);
            check(storedJob.fileId==null&&fileId.equals(storedJob.targetFileId)&&reference.accessKeyCredentialRef().equals(storedJob.accessKeyCredentialRef)&&reference.secretKeyCredentialRef().equals(storedJob.secretKeyCredentialRef),"PENDING_S3_JOB_DUAL_CREDENTIALS_WITHOUT_FILE_ROW");
            check(Values.object(files.getFileWriteJob(jobId).data(),"file").equals(snapshot)&&"original/sub/report.txt".equals(storedJob.relativeUploadPath),"FROZEN_S3_SNAPSHOT_DIRECTORY_AND_ISO_REAL_ROUNDTRIP");
            // 单独连接读取已提交行，证据不是会话缓存或未提交内存对象。
            try(var connection=source.getConnection();var statement=connection.prepareStatement("SELECT file_created_at_iso,state_updated_at_iso,access_key_credential_ref,secret_key_credential_ref FROM file_write_job WHERE id=?")){
                statement.setString(1,jobId);try(var rows=statement.executeQuery()){check(rows.next()&&business.equals(rows.getString(1))&&business.equals(rows.getString(2))&&reference.accessKeyCredentialRef().equals(rows.getString(3))&&reference.secretKeyCredentialRef().equals(rows.getString(4)),"COMMITTED_S3_SNAPSHOT_VISIBLE_ON_SECOND_CONNECTION");}
            }
            stage="FILE_RECOVERY";fileService.recoverWrites();
            // FileService.writeState以file.id作为任务ID；生产任务ID必须与目标文件ID一致。
            check(files.findFile(fileId).isPresent()&&"original/sub".equals(Values.text(catalog.metadata(fileService.entry(fileId)),"directoryPath")),"FILE_RECOVERY_CREATES_FILE_AND_ORIGINAL_PERSONAL_DIRECTORY");
            catalog.update(actor,fileId,"renamed.txt","moved");
            var retry=new LinkedHashMap<>(files.getFileWriteJob(jobId).data());retry.put("status","FAILED");files.saveFileWriteJob(jobId,owner,"",retry);fileService.recoverWrites();
            check("moved".equals(Values.text(catalog.metadata(fileService.entry(fileId)),"directoryPath"))&&"renamed.txt".equals(Values.text(catalog.metadata(fileService.entry(fileId)),"displayName")),"RECOVERY_PRESERVES_USER_DIRECTORY_EDITS");
            catalog.remove(actor,fileId);var removed=fm.findPersonalEntry(fileId);long removedVersion=removed.version;
            check("VALID".equals(removed.statusCd)&&"DELETED".equals(removed.placementLifecycle)&&files.findFile(fileId).isPresent(),"REMOVAL_LIFECYCLE_IS_INDEPENDENT_AND_REFERENCED_FILE_RETAINED");
            retry=new LinkedHashMap<>(files.getFileWriteJob(jobId).data());retry.put("status","FAILED");files.saveFileWriteJob(jobId,owner,"",retry);fileService.recoverWrites();
            boolean editRejected=false;try{catalog.update(actor,fileId,"revive.txt","");}catch(ApiException expected){editRejected="NO_DATA".equals(expected.code());}
            check(editRejected&&fm.findPersonalEntry(fileId).version==removedVersion&&fileService.list(actor).stream().noneMatch(x->fileId.equals(x.get("id"))),"EDIT_AND_RECOVERY_CANNOT_REVIVE_REMOVED_ENTRY");
            String localId=prefix+"-local";Map<String,Object> local=file(localId,owner,hash,bytes.length,business,null);
            files.importRecord(new LegacyRecord("file",localId,owner,"",local,17,"VALID",Instant.parse("2026-10-25T00:00:00Z"),Instant.parse("2026-10-25T01:00:00Z")));
            storage.write(StorageReference.local(localId),bytes,"text/plain",hash);
            try(var readable=fileService.openReadable(actor,localId)){check(readable.path().equals(root.resolve("files").resolve(localId))&&Arrays.equals(Files.readAllBytes(readable.path()),bytes),"LEGACY_LOCAL_DEFAULT_RESOLVES_REAL_ID_FILE");}
            files.importRecord(new LegacyRecord("file-personal-entry",localId,owner,"",Map.of("fileId",localId,"displayName","local.txt","directoryPath","","lifecycle","ACTIVE"),19,"DELETED",Instant.parse("2026-10-25T00:00:00Z"),Instant.parse("2026-10-25T01:00:00Z")));
            check("DELETED".equals(fm.findPersonalEntry(localId).statusCd)&&"ACTIVE".equals(fm.findPersonalEntry(localId).placementLifecycle)&&"DELETED".equals(Values.text(catalog.metadata(fileService.entry(localId)),"lifecycle")),"SOURCE_ROW_TOMBSTONE_AND_ACTIVE_LIFECYCLE_REMAIN_INDEPENDENT");
            stage="FILE_ROLLBACK";String rolled=prefix+"-rollback",rolledFolder=prefix+"-rollback-folder";boolean rolledBack=false;
            try{support.locked("fixture-rollback:"+rolled,()->{files.createFile(rolled,owner,"",file(rolled,owner,hash,bytes.length,business,support.map(StorageReference.local(rolled))));files.createFileFolder(rolledFolder,owner,"",Map.of("path","rollback-folder"));files.createPersonalEntry(rolled,owner,"",Map.of("fileId",rolled,"displayName","report.txt","directoryPath","rollback-folder","lifecycle","ACTIVE"));files.createFileWriteJob(rolled,owner,"",Map.of("file",file(rolled,owner,hash,bytes.length,business,support.map(StorageReference.local(rolled))),"status","STAGED"));throw new IllegalStateException("EXPECTED_SYNTHETIC_ROLLBACK");});}catch(IllegalStateException expected){rolledBack="EXPECTED_SYNTHETIC_ROLLBACK".equals(expected.getMessage());}
            check(rolledBack&&fm.findFile(rolled)==null&&fm.findPersonalEntry(rolled)==null&&fm.findFileWriteJob(rolled)==null&&fm.findFileFolder(rolledFolder)==null,"FILE_ENTRY_FOLDER_AND_TASK_ATOMIC_ROLLBACK");
            var config=Map.<String,Object>of("qdrantUrl","https://vectors.invalid","qdrantCredentialRef","fixture/vector-ref");
            String oldCollection="newplatform_fixture_old_"+UUID.randomUUID().toString().replace("-",""),currentCollection="newplatform_fixture_current_"+UUID.randomUUID().toString().replace("-","");
            var vectors=new DeleteVectorFixture(Set.of(oldCollection,currentCollection),config);
            try(MemoryServiceScope memory=new MemoryServiceScope(memories,support,assets,access,identities,vectors)){
                stage="MEMORY_REVISIONS";
                var first=memory.service.create(actor,Map.of("content","synthetic A","tags",List.of("one","two")));String memoryId=Values.text(first,"id");var initial=memories.getMemory(memoryId);String tokenA=Values.text(initial.data(),"contentRevisionToken");
                String oldJob=prefix+"-old-index";memories.createMemoryVectorJob(oldJob,owner,"",Map.of("memoryId",memoryId,"kind","MEMORY_INDEX","status","QUEUED","details",Map.of("contentHash",Values.text(initial.data(),"contentHash"),"contentUpdatedAt",tokenA)));
                memory.service.update(actor,memoryId,Map.of("content","synthetic B","tags",List.of("b")));String tokenB=Values.text(memories.getMemory(memoryId).data(),"contentRevisionToken");
                memory.service.update(actor,memoryId,Map.of("content","synthetic A","tags",List.of("one","two")));var current=memories.getMemory(memoryId);String tokenA2=Values.text(current.data(),"contentRevisionToken");
                check(!tokenA.equals(tokenB)&&!tokenA.equals(tokenA2)&&!tokenB.equals(tokenA2)&&Values.text(initial.data(),"contentHash").equals(Values.text(current.data(),"contentHash")),"MEMORY_A_B_A_USES_UNIQUE_CONTENT_REVISIONS");
                var technical=new LinkedHashMap<>(current.data());technical.putAll(Map.of("indexStatus","INDEXED","collection",currentCollection,"indexConfig",config,"indexModelId",model,"indexModelVersion",1L,"indexDimensions",3));
                memories.saveMemory(memoryId,owner,"",technical);
                check(tokenA2.equals(Values.text(memories.getMemory(memoryId).data(),"contentRevisionToken"))&&Objects.equals(current.data().get("updatedAt"),memories.getMemory(memoryId).data().get("updatedAt")),"INDEX_STATE_UPDATE_PRESERVES_CONTENT_TOKEN_AND_BUSINESS_TIME");
                var partial=new LinkedHashMap<>(memories.getMemoryVectorJob(oldJob).data());partial.putAll(Map.of("collection",oldCollection,"config",config,"indexModelId",model,"indexModelVersion",1L,"indexDimensions",3));memories.saveMemoryVectorJob(oldJob,owner,"",partial);
                var beforeStale=memories.getMemory(memoryId);invoke(memory.service,"indexMemory",RecordDocument.class,memories.getMemoryVectorJob(oldJob));
                check(beforeStale.equals(memories.getMemory(memoryId))&&vectors.deletes==0&&memories.listMemoryVectorJobsByMemory(memoryId).stream().anyMatch(x->"MEMORY_DELETE".equals(Values.text(x.data(),"kind"))&&oldCollection.equals(Values.text(Values.object(x.data(),"details"),"collection"))),"STALE_TOKEN_CANNOT_OVERWRITE_A2_AND_ONLY_QUEUES_OLD_TARGET_CLEANUP");
                var done=new LinkedHashMap<>(memories.getMemoryVectorJob(oldJob).data());done.put("status","SUCCEEDED");memories.saveMemoryVectorJob(oldJob,owner,"",done);process(memory.service);
                check(memories.listMemoryVectorJobsByMemory(memoryId).stream().allMatch(x->"SUCCEEDED".equals(Values.text(x.data(),"status"))),"OLD_TARGET_CLEANUP_USES_REAL_PERSISTED_JOB");
                stage="MEMORY_FORGET";String retainedHash=Values.text(memories.getMemory(memoryId).data(),"contentHash");memory.service.forget(actor,memoryId);var forgotten=memories.getMemory(memoryId);String forgetToken=Values.text(forgotten.data(),"contentRevisionToken");
                check("FORGOTTEN".equals(Values.text(forgotten.data(),"status"))&&Values.text(forgotten.data(),"content").isEmpty()&&Values.strings(forgotten.data(),"tags").isEmpty()&&retainedHash.equals(Values.text(forgotten.data(),"contentHash"))&&!forgetToken.equals(tokenA2),"FORGET_ERASES_BODY_TAGS_AND_RETAINS_HASH_WITH_NEW_TOKEN");
                try(var connection=source.getConnection();var statement=connection.prepareStatement("SELECT COUNT(*) FROM memory_tag WHERE memory_id=?")){statement.setString(1,memoryId);try(var rows=statement.executeQuery()){check(rows.next()&&rows.getLong(1)==0,"FORGET_PHYSICALLY_ERASES_ALL_TAG_RELATIONS");}}
                var deletions=memories.listMemoryVectorJobsByMemory(memoryId).stream().filter(x->"MEMORY_DELETE".equals(Values.text(x.data(),"kind"))&&"QUEUED".equals(Values.text(x.data(),"status"))).toList();
                check(!deletions.isEmpty()&&deletions.stream().allMatch(x->!x.data().containsKey("content")&&!Values.object(x.data(),"details").containsKey("content")&&config.equals(Values.object(Values.object(x.data(),"details"),"config"))&&model.equals(Values.text(Values.object(x.data(),"details"),"indexModelId"))&&Values.number(Values.object(x.data(),"details"),"indexDimensions",0)==3),"DELETE_JOBS_FREEZE_REAL_TARGET_MODEL_DIMENSIONS_WITHOUT_BODY");
                vectors.failNext=true;process(memory.service);
                var failures=memories.listMemoryVectorJobsByMemory(memoryId).stream().filter(x->"FAILED".equals(Values.text(x.data(),"status"))).toList();
                check(!failures.isEmpty()&&failures.stream().allMatch(x->Values.number(x.data(),"attempts",0)>0&&Values.number(x.data(),"nextAttemptAt",0)>System.currentTimeMillis()&&"MEMORY_VECTOR_FAILED".equals(Values.text(x.data(),"errorCode"))),"DELETE_FAILURE_PERSISTS_RETRY_STATE_AND_BACKOFF");
                boolean reviveRejected=false;try{memory.service.update(actor,memoryId,Map.of("content","synthetic forbidden revive"));}catch(ApiException expected){reviveRejected="NO_DATA".equals(expected.code());}
                check(reviveRejected&&Values.text(memories.getMemory(memoryId).data(),"content").isEmpty(),"FORGOTTEN_MEMORY_CANNOT_BE_REVIVED_BY_EDIT");
                for(var failed:failures){var interrupted=new LinkedHashMap<>(failed.data());interrupted.put("status","RUNNING");interrupted.put("nextAttemptAt",0L);memories.saveMemoryVectorJob(failed.id(),owner,"",interrupted);}
                try(MemoryServiceScope restarted=new MemoryServiceScope(memories,support,assets,access,identities,vectors)){restarted.service.recoverVectorJobs();check(failures.stream().allMatch(x->"QUEUED".equals(Values.text(memories.getMemoryVectorJob(x.id()).data(),"status"))),"RESTART_RECOVERS_RUNNING_DELETE_JOBS");process(restarted.service);}
                var finalTombstone=memories.getMemory(memoryId);
                check("DELETED".equals(Values.text(finalTombstone.data(),"indexStatus"))&&forgetToken.equals(Values.text(finalTombstone.data(),"contentRevisionToken"))&&retainedHash.equals(Values.text(finalTombstone.data(),"contentHash"))&&Values.text(finalTombstone.data(),"content").isEmpty(),"DELETE_RETRY_COMPLETES_WITHOUT_RESTORING_FORGOTTEN_CONTENT");
                check(memories.listMemoryAuditsByMemory(memoryId).stream().anyMatch(x->"FORGET".equals(Values.text(x.data(),"action")))&&memories.listMemoryAuditsByMemory(memoryId).stream().allMatch(x->!x.data().containsKey("content")&&!x.data().containsKey("tags")),"AUDIT_RETAINS_HASH_EVENTS_WITHOUT_BODY_OR_TAGS");
                stage="MEMORY_ROLLBACK";String[] rolledMemory={null};boolean memoryRollback=false;
                try(var configuredScope=new MemoryServiceScope(memories,support,assets,access,identities,vectors,model,"https://vectors.invalid","fixture/vector-ref")){
                    MemoryService configured=configuredScope.service;
                    try{support.locked("fixture-memory-rollback:"+prefix,()->{rolledMemory[0]=Values.text(configured.create(actor,Map.of("content","synthetic transactional memory","tags",List.of("rollback"))),"id");throw new IllegalStateException("EXPECTED_MEMORY_ROLLBACK");});}catch(IllegalStateException expected){memoryRollback="EXPECTED_MEMORY_ROLLBACK".equals(expected.getMessage());}
                }
                check(memoryRollback&&rolledMemory[0]!=null&&mm.findMemory(rolledMemory[0])==null&&mm.listMemoryTags(rolledMemory[0]).isEmpty()&&memories.listMemoryVectorJobsByMemory(rolledMemory[0]).isEmpty(),"MEMORY_BODY_TAGS_AND_INDEX_TASK_ATOMIC_ROLLBACK");
            }
            check(storage.opens>=3,"S3_FIXTURE_ONLY_EXTERNAL_READ_BOUNDARY_CALLED");
            System.out.println("FILES_MEMORY_LIVE_PASSED checks="+passed);
        }
    }
}


try{if(Boolean.parseBoolean(System.getenv("FILES_MEMORY_LIVE_EXECUTE")))FilesMemoryLive.execute();else FilesMemoryLive.prepare();}catch(Throwable failure){while(failure instanceof InvocationTargetException&&failure.getCause()!=null)failure=failure.getCause();String sqlState="";for(Throwable cause=failure;cause!=null;cause=cause.getCause())if(cause instanceof SQLException sql){sqlState=sql.getSQLState();break;}System.out.println("FILES_MEMORY_LIVE_FAILED stage="+FilesMemoryLive.stage+" errorType="+failure.getClass().getName()+" sqlState="+sqlState);}
/exit
