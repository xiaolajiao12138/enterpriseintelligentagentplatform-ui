package com.shenzhenenergy.newplatform.persistence.files;
import com.shenzhenenergy.newplatform.core.ApiException;
import com.shenzhenenergy.newplatform.core.RecordDocument;
import com.shenzhenenergy.newplatform.core.Values;
import com.shenzhenenergy.newplatform.persistence.shared.*;
import java.util.*;
import java.sql.Timestamp;
import org.springframework.stereotype.Component;
/** 以明确实体方法访问关系表；Map只作为旧服务投影，不落成整对象字段。 */
@Component
public final class FileData implements LegacyImportHandler {
    private final FileMapper mapper;
    private final PersistenceSupport support;
    /** 注入本领域专用Mapper和短事务支持。 */
    public FileData(FileMapper mapper,PersistenceSupport support){this.mapper=mapper;this.support=support;}
    /** 读取有效的file，删除墓碑不作为有效业务对象返回。 */
    public Optional<RecordDocument> findFile(String id){FileRow r=mapper.findFile(id);return r==null||!"VALID".equals(r.statusCd)?Optional.empty():Optional.of(document(r));}
    /** 读取必需的file，不存在时保留标准错误语义。 */
    public RecordDocument getFile(String id){return findFile(id).orElseThrow(()->missing());}
    /** 查询有效的file；关键业务路径使用下方专用过滤查询。 */
    public List<RecordDocument> listFiles(){return mapper.listFiles().stream().map(this::document).toList();}
    /** 创建明确的file，ID冲突及已删除墓碑均不会覆盖。 */
    public RecordDocument createFile(String id,String ownerId,String resourceId,Map<String,Object> data){return writeFile(id,ownerId,data,true);}
    /** 保存明确的file；事务锁与CAS只保护本领域数据库操作。 */
    public RecordDocument saveFile(String id,String ownerId,String resourceId,Map<String,Object> data){return writeFile(id,ownerId,data,false);}
    /** 对file保留逻辑墓碑，不级联物理删除其他实体。 */
    public void deleteFile(String id){support.locked("file:"+id,()->{FileRow old=mapper.findFile(id);if(old!=null&&"VALID".equals(old.statusCd)){long expected=old.version;old.version++;old.statusCd="DELETED";old.updatedAt=Timestamp.from(java.time.Instant.now());support.changed(mapper.updateFile(old,expected));}return null;});}
    private RecordDocument writeFile(String id,String ownerId,Map<String,Object> data,boolean create){return support.locked("file:"+id,()->{
        FileRow old=mapper.findFile(id);if(create&&old!=null)throw conflict();if(old!=null&&!"VALID".equals(old.statusCd))throw deleted();
        FileRow row=toFile(id,ownerId,data);if(old==null){support.initialize(row);mapper.insertFile(row);}else{support.updated(row,old);support.changed(mapper.updateFile(row,old.version));}
        return document(row);});}
    /** 读取有效的file-write-job，删除墓碑不作为有效业务对象返回。 */
    public Optional<RecordDocument> findFileWriteJob(String id){FileWriteJobRow r=mapper.findFileWriteJob(id);return r==null||!"VALID".equals(r.statusCd)?Optional.empty():Optional.of(document(r));}
    /** 读取必需的file-write-job，不存在时保留标准错误语义。 */
    public RecordDocument getFileWriteJob(String id){return findFileWriteJob(id).orElseThrow(()->missing());}
    /** 查询有效的file-write-job；关键业务路径使用下方专用过滤查询。 */
    public List<RecordDocument> listFileWriteJobs(){return mapper.listFileWriteJobs().stream().map(this::document).toList();}
    /** 创建明确的file-write-job，ID冲突及已删除墓碑均不会覆盖。 */
    public RecordDocument createFileWriteJob(String id,String ownerId,String resourceId,Map<String,Object> data){return writeFileWriteJob(id,ownerId,data,true);}
    /** 保存明确的file-write-job；事务锁与CAS只保护本领域数据库操作。 */
    public RecordDocument saveFileWriteJob(String id,String ownerId,String resourceId,Map<String,Object> data){return writeFileWriteJob(id,ownerId,data,false);}
    /** 对file-write-job保留逻辑墓碑，不级联物理删除其他实体。 */
    public void deleteFileWriteJob(String id){support.locked("file-write-job:"+id,()->{FileWriteJobRow old=mapper.findFileWriteJob(id);if(old!=null&&"VALID".equals(old.statusCd)){long expected=old.version;old.version++;old.statusCd="DELETED";old.updatedAt=Timestamp.from(java.time.Instant.now());support.changed(mapper.updateFileWriteJob(old,expected));}return null;});}
    private RecordDocument writeFileWriteJob(String id,String ownerId,Map<String,Object> data,boolean create){return support.locked("file-write-job:"+id,()->{
        FileWriteJobRow old=mapper.findFileWriteJob(id);if(create&&old!=null)throw conflict();if(old!=null&&!"VALID".equals(old.statusCd))throw deleted();
        FileWriteJobRow row=toFileWriteJob(id,ownerId,data);if(old==null){support.initialize(row);mapper.insertFileWriteJob(row);}else{support.updated(row,old);support.changed(mapper.updateFileWriteJob(row,old.version));}
        return document(row);});}
    /** 读取有效的file-folder，删除墓碑不作为有效业务对象返回。 */
    public Optional<RecordDocument> findFileFolder(String id){FileFolderRow r=mapper.findFileFolder(id);return r==null||!"VALID".equals(r.statusCd)?Optional.empty():Optional.of(document(r));}
    /** 读取必需的file-folder，不存在时保留标准错误语义。 */
    public RecordDocument getFileFolder(String id){return findFileFolder(id).orElseThrow(()->missing());}
    /** 查询有效的file-folder；关键业务路径使用下方专用过滤查询。 */
    public List<RecordDocument> listFileFolders(){return mapper.listFileFolders().stream().map(this::document).toList();}
    /** 创建明确的file-folder，ID冲突及已删除墓碑均不会覆盖。 */
    public RecordDocument createFileFolder(String id,String ownerId,String resourceId,Map<String,Object> data){return writeFileFolder(id,ownerId,data,true);}
    /** 保存明确的file-folder；事务锁与CAS只保护本领域数据库操作。 */
    public RecordDocument saveFileFolder(String id,String ownerId,String resourceId,Map<String,Object> data){return writeFileFolder(id,ownerId,data,false);}
    /** 对file-folder保留逻辑墓碑，不级联物理删除其他实体。 */
    public void deleteFileFolder(String id){support.locked("file-folder:"+id,()->{FileFolderRow old=mapper.findFileFolder(id);if(old!=null&&"VALID".equals(old.statusCd)){long expected=old.version;old.version++;old.statusCd="DELETED";old.updatedAt=Timestamp.from(java.time.Instant.now());support.changed(mapper.updateFileFolder(old,expected));}return null;});}
    private RecordDocument writeFileFolder(String id,String ownerId,Map<String,Object> data,boolean create){return support.locked("file-folder:"+id,()->{
        FileFolderRow old=mapper.findFileFolder(id);if(create&&old!=null)throw conflict();if(old!=null&&!"VALID".equals(old.statusCd))throw deleted();
        FileFolderRow row=toFileFolder(id,ownerId,data);if(old==null){support.initialize(row);mapper.insertFileFolder(row);}else{support.updated(row,old);support.changed(mapper.updateFileFolder(row,old.version));}
        return document(row);});}
    /** 读取有效的file-personal-entry，删除墓碑不作为有效业务对象返回。 */
    public Optional<RecordDocument> findPersonalEntry(String id){PersonalEntryRow r=mapper.findPersonalEntry(id);return r==null||!"VALID".equals(r.statusCd)||"DELETED".equals(r.placementLifecycle)?Optional.empty():Optional.of(document(r));}
    /** 读取必需的file-personal-entry，不存在时保留标准错误语义。 */
    public RecordDocument getPersonalEntry(String id){return findPersonalEntry(id).orElseThrow(()->missing());}
    /** 查询有效的file-personal-entry；关键业务路径使用下方专用过滤查询。 */
    public List<RecordDocument> listPersonalEntries(){return mapper.listPersonalEntries().stream().map(this::document).toList();}
    /** 创建明确的file-personal-entry，ID冲突及已删除墓碑均不会覆盖。 */
    public RecordDocument createPersonalEntry(String id,String ownerId,String resourceId,Map<String,Object> data){return writePersonalEntry(id,ownerId,data,true);}
    /** 保存明确的file-personal-entry；事务锁与CAS只保护本领域数据库操作。 */
    public RecordDocument savePersonalEntry(String id,String ownerId,String resourceId,Map<String,Object> data){return writePersonalEntry(id,ownerId,data,false);}
    /** 对file-personal-entry保留逻辑墓碑，不级联物理删除其他实体。 */
    public void deletePersonalEntry(String id){support.locked("file-personal-entry:"+id,()->{PersonalEntryRow old=mapper.findPersonalEntry(id);if(old!=null&&"VALID".equals(old.statusCd)){long expected=old.version;old.version++;old.statusCd="DELETED";old.updatedAt=Timestamp.from(java.time.Instant.now());support.changed(mapper.updatePersonalEntry(old,expected));}return null;});}
    private RecordDocument writePersonalEntry(String id,String ownerId,Map<String,Object> data,boolean create){return support.locked("file-personal-entry:"+id,()->{
        PersonalEntryRow old=mapper.findPersonalEntry(id);if(create&&old!=null)throw conflict();if(old!=null&&!"VALID".equals(old.statusCd))throw deleted();
        PersonalEntryRow row=toPersonalEntry(id,ownerId,data);if(old==null){support.initialize(row);prepare(row,data);mapper.insertPersonalEntry(row);}else{support.updated(row,old);prepare(row,data);support.changed(mapper.updatePersonalEntry(row,old.version));}
        return document(row);});}
    /** 仅离线迁移入口使用旧kind分流，在线路径没有kind参数。 */
    @Override public Set<String> kinds(){return Set.of("file","file-write-job","file-folder","file-personal-entry");}
    /** 导入源版本、时间与墓碑；父实体缺失时显式报告而非伪造。 */
    @Override public void importRecord(LegacyRecord source){support.locked("legacy:"+source.kind()+":"+source.id(),()->{switch(source.kind()){
        case "file" -> {checkFileImport(source.data());if(mapper.findFile(source.id())!=null)throw conflict();FileRow row=toFile(source.id(),source.ownerId(),source.data());support.initialize(row,source);mapper.insertFile(row);}
        case "file-write-job" -> {checkFileWriteJobImport(source.data());if(mapper.findFileWriteJob(source.id())!=null)throw conflict();FileWriteJobRow row=toFileWriteJob(source.id(),source.ownerId(),source.data());support.initialize(row,source);mapper.insertFileWriteJob(row);}
        case "file-folder" -> {checkFileFolderImport(source.data());if(mapper.findFileFolder(source.id())!=null)throw conflict();FileFolderRow row=toImportedFileFolder(source.id(),source.ownerId(),source.data());support.initialize(row,source);mapper.insertFileFolder(row);}
        case "file-personal-entry" -> {checkPersonalEntryImport(source.data());if(mapper.findPersonalEntry(source.id())!=null)throw conflict();PersonalEntryRow row=toImportedPersonalEntry(source.id(),source.ownerId(),source.data());support.initialize(row,source);prepare(row,source.data());mapper.insertPersonalEntry(row);}
        default -> throw new ApiException(400,"UNSUPPORTED_LEGACY_KIND","领域不支持此旧类别");}return null;});}
    private static ApiException missing(){return new ApiException(404,"NOT_FOUND","记录不存在或已删除");}
    private static ApiException conflict(){return new ApiException(409,"CONFLICT","记录已存在");}
    private static ApiException deleted(){return new ApiException(409,"DELETED_RECORD","已删除记录不可隐式恢复");}
    private static String nullable(String value){return value==null||value.isBlank()?null:value;}
    private static String text(String value){return value==null?"":value;}
    // 业务ISO时间逐字保留，缺失字段不由记录元数据补造。
    private static String rawTime(Map<String,Object> data,String field){Object value=data.get(field);return value==null?null:String.valueOf(value);}
    private static void putTime(Map<String,Object> data,String field,String iso){if(iso!=null)data.put(field,iso);}
    private static void keys(Map<String,Object> data,String... allowed){Set<String> valid=Set.of(allowed);for(String key:data.keySet())if(!valid.contains(key))throw new ApiException(400,"LEGACY_FIELD_UNMAPPED","未映射的旧字段："+key);}
    // 以下是明确列与旧服务投影之间的双向转换。
    /** SQL按所有者过滤文件，避免全类扫描。 */
    public List<RecordDocument> listFilesByOwner(String ownerId){return mapper.listFilesByOwner(ownerId).stream().map(this::document).toList();}
    /** SQL按所有者及虚拟目录子树过滤个人入口。 */
    public List<RecordDocument> listFilesInFolderTree(String ownerId,String folderId){return mapper.listFilesInFolderTree(ownerId,folderId).stream().map(this::document).toList();}
    /** 只查询未成功写任务，恢复时不扫描成功历史。 */
    public List<RecordDocument> listUnfinishedFileWriteJobs(){return mapper.listUnfinishedFileWriteJobs().stream().map(this::document).toList();}
    /** SQL按所有者查询目录及推导路径。 */
    public List<RecordDocument> listFileFoldersByOwner(String ownerId){return mapper.listFileFoldersByOwner(ownerId).stream().map(this::document).toList();}
    /** 按主体和精确虚拟路径定位目录。 */
    public Optional<RecordDocument> findFileFolderByPath(String ownerId,String path){return Optional.ofNullable(mapper.findFileFolderByPath(ownerId,path)).map(this::document);}
    /** 界面同时识别行墓碑和业务移除状态；迁移原值仍由document独立投影。 */
    public Optional<RecordDocument> findPersonalEntryState(String id){return Optional.ofNullable(mapper.findPersonalEntry(id)).map(r->{RecordDocument state=document(r);if("DELETED".equals(r.statusCd))state.data().put("lifecycle","DELETED");return state;});}
    /** 写恢复必须识别原文件墓碑，不能重新插入同ID文件。 */
    public boolean fileRecordExists(String id){return mapper.findFile(id)!=null;}
    private FileRow toFile(String id,String owner,Map<String,Object> data){
        FileRow r=new FileRow();r.id=id;r.ownerPrincipalId=owner;r.name=Values.text(data,"name");r.sizeBytes=Values.number(data,"size",0);r.mimeType=Values.text(data,"mimeType");r.sha256=Values.text(data,"sha256");r.category=Values.text(data,"category");r.fileCreatedAtIso=rawTime(data,"createdAt");
        String run=Values.text(data,"runId");if(!run.isBlank()){if(mapper.hasRun(run))r.runId=run;else r.executionRef=run;}
        var storage=Values.object(data,"storage");
        if(!Set.of("database","s3").contains(Values.text(storage,"backend"))||Values.text(storage,"key").isBlank())throw new ApiException(400,"VALIDATION_FAILED","文件必须提供database或s3存储引用");
        r.storageBackend=Values.text(storage,"backend");r.endpoint=nullable(Values.text(storage,"endpoint"));r.region=nullable(Values.text(storage,"region"));r.bucket=nullable(Values.text(storage,"bucket"));r.objectKey=Values.text(storage,"key");r.pathStyle=Boolean.TRUE.equals(storage.get("pathStyle"));r.accessKeyCredentialRef=nullable(Values.text(storage,"accessKeyCredentialRef"));r.secretKeyCredentialRef=nullable(Values.text(storage,"secretKeyCredentialRef"));return r;
    }
    private FileWriteJobRow toFileWriteJob(String id,String owner,Map<String,Object> data){
        var file=Values.object(data,"file");if(file.isEmpty())throw new ApiException(400,"LEGACY_FIELD_MISSING","文件写任务缺少完整待提交文件元数据");
        FileRow f=toFile(Values.text(file,"id",id),owner,file);FileWriteJobRow r=new FileWriteJobRow();r.id=id;r.targetFileId=f.id;r.ownerPrincipalId=owner;r.fileId=mapper.findFile(f.id)==null?null:f.id;r.runId=f.runId;r.executionRef=f.executionRef;r.fileName=f.name;r.mimeType=f.mimeType;r.fileCategory=f.category;r.fileCreatedAtIso=f.fileCreatedAtIso;r.fileCreatedAt=support.timestamp(r.fileCreatedAtIso);r.stateUpdatedAtIso=rawTime(data,"updatedAt");if(r.fileCreatedAt==null)throw new ApiException(400,"LEGACY_FIELD_MISSING","文件写任务缺少原始创建时间");
        r.relativeUploadPath=data.containsKey("relativePath")?(String)data.get("relativePath"):null;r.jobStatus=Values.text(data,"status");r.stage=nullable(Values.text(data,"stage"));r.attempts=data.containsKey("attempts")?(int)Values.number(data,"attempts",0):null;r.expectedSha256=f.sha256;r.expectedSize=f.sizeBytes;r.storageBackend=f.storageBackend;r.endpoint=f.endpoint;r.region=f.region;r.bucket=f.bucket;r.objectKey=f.objectKey;r.pathStyle=f.pathStyle;r.accessKeyCredentialRef=f.accessKeyCredentialRef;r.secretKeyCredentialRef=f.secretKeyCredentialRef;r.errorCode=nullable(Values.text(data,"errorCode"));r.errorMessage=nullable(Values.text(data,"error"));return r;
    }
    private FileFolderRow toFileFolder(String id,String owner,Map<String,Object> data){
        String path=Values.text(data,"path");int slash=path.lastIndexOf('/');FileFolderRow r=new FileFolderRow();r.id=id;r.ownerPrincipalId=owner;r.name=slash<0?path:path.substring(slash+1);
        if(slash>=0){FileFolderRow parent=mapper.findFileFolderByPath(owner,path.substring(0,slash));if(parent==null)throw new ApiException(400,"LEGACY_PARENT_MISSING","虚拟父目录尚未导入或不存在："+path.substring(0,slash));r.parentFolderId=parent.id;}return r;
    }
    private PersonalEntryRow toPersonalEntry(String id,String owner,Map<String,Object> data){
        PersonalEntryRow r=new PersonalEntryRow();r.id=id;r.fileId=Values.text(data,"fileId",id);r.ownerPrincipalId=owner;r.displayName=Values.text(data,"displayName");r.placementUpdatedAtIso=rawTime(data,"updatedAt");String path=Values.text(data,"directoryPath");if(!path.isBlank()){FileFolderRow folder=mapper.findFileFolderByPath(owner,path);if(folder==null)throw new ApiException(400,"LEGACY_PARENT_MISSING","个人文件的虚拟目录尚未导入或不存在："+path);r.folderId=folder.id;}return r;
    }
    private FileFolderRow toImportedFileFolder(String id,String owner,Map<String,Object>d){
        String path=Values.text(d,"path");int slash=path.lastIndexOf('/');FileFolderRow r=new FileFolderRow();r.id=id;r.ownerPrincipalId=owner;r.name=slash<0?path:path.substring(slash+1);
        if(slash>=0){FileFolderRow parent=mapper.findFileFolderByPath(owner,path.substring(0,slash));if(parent==null)parent=mapper.findAnyFileFolderByPath(owner,path.substring(0,slash));if(parent==null)throw new ApiException(400,"LEGACY_PARENT_MISSING","迁移必须先按路径深度导入父目录："+path);r.parentFolderId=parent.id;}return r;
    }
    private PersonalEntryRow toImportedPersonalEntry(String id,String owner,Map<String,Object>d){
        String path=Values.text(d,"directoryPath");if(path.isBlank()||mapper.findFileFolderByPath(owner,path)!=null)return toPersonalEntry(id,owner,d);
        FileFolderRow folder=mapper.findAnyFileFolderByPath(owner,path);if(folder==null)throw new ApiException(400,"LEGACY_PARENT_MISSING","迁移必须先导入个人文件所在目录："+path);
        PersonalEntryRow r=new PersonalEntryRow();r.id=id;r.fileId=Values.text(d,"fileId",id);r.ownerPrincipalId=owner;r.displayName=Values.text(d,"displayName");r.placementUpdatedAtIso=rawTime(d,"updatedAt");r.folderId=folder.id;return r;
    }
    // 业务移除仅写专用生命周期列，不改写源行的逻辑删除状态与版本元数据。
    private void prepare(PersonalEntryRow r,Map<String,Object> data){r.placementLifecycle=data.get("lifecycle")==null?null:String.valueOf(data.get("lifecycle"));}
    private Map<String,Object> storage(String backend,String endpoint,String region,String bucket,String key,Boolean style,String access,String secret){return Map.of("backend",text(backend),"endpoint",text(endpoint),"region",text(region),"bucket",text(bucket),"key",text(key),"pathStyle",Boolean.TRUE.equals(style),"accessKeyCredentialRef",text(access),"secretKeyCredentialRef",text(secret));}
    private RecordDocument document(FileRow r){Map<String,Object>d=new LinkedHashMap<>();d.put("id",r.id);d.put("name",r.name);d.put("size",r.sizeBytes);d.put("mimeType",r.mimeType);d.put("sha256",r.sha256);d.put("ownerId",r.ownerPrincipalId);d.put("runId",r.runId==null?text(r.executionRef):r.runId);d.put("category",r.category);putTime(d,"createdAt",r.fileCreatedAtIso);d.put("storage",storage(r.storageBackend,r.endpoint,r.region,r.bucket,r.objectKey,r.pathStyle,r.accessKeyCredentialRef,r.secretKeyCredentialRef));return support.document("file",r,r.ownerPrincipalId,"",d);}
    private RecordDocument document(FileWriteJobRow r){
        Map<String,Object>file=new LinkedHashMap<>();file.put("id",r.targetFileId);file.put("name",r.fileName);file.put("size",r.expectedSize);file.put("mimeType",r.mimeType);file.put("sha256",r.expectedSha256);file.put("ownerId",r.ownerPrincipalId);file.put("runId",r.runId==null?text(r.executionRef):r.runId);file.put("category",r.fileCategory);putTime(file,"createdAt",r.fileCreatedAtIso);file.put("storage",storage(r.storageBackend,r.endpoint,r.region,r.bucket,r.objectKey,r.pathStyle,r.accessKeyCredentialRef,r.secretKeyCredentialRef));
        Map<String,Object>d=new LinkedHashMap<>();d.put("id",r.id);d.put("file",file);if(r.relativeUploadPath!=null)d.put("relativePath",r.relativeUploadPath);d.put("status",r.jobStatus);if(r.stage!=null)d.put("stage",r.stage);if(r.attempts!=null)d.put("attempts",r.attempts);d.put("errorCode",text(r.errorCode));d.put("error",text(r.errorMessage));putTime(d,"updatedAt",r.stateUpdatedAtIso);return support.document("file-write-job",r,r.ownerPrincipalId,"",d);
    }
    private String folderPath(FileFolderRow r,Set<String> seen){if(r==null)return "";if(!seen.add(r.id))throw new ApiException(500,"STORAGE_CORRUPTED","虚拟目录存在循环");return r.parentFolderId==null?r.name:folderPath(mapper.findFileFolder(r.parentFolderId),seen)+"/"+r.name;}
    private RecordDocument document(FileFolderRow r){String path=r.path==null?folderPath(r,new HashSet<>()):r.path;return support.document("file-folder",r,r.ownerPrincipalId,"",Map.of("id",r.id,"name",r.name,"path",path));}
    private RecordDocument document(PersonalEntryRow r){String directory=r.folderId==null?"":folderPath(mapper.findFileFolder(r.folderId),new HashSet<>());Map<String,Object>d=new LinkedHashMap<>(Map.of("id",r.id,"displayName",r.displayName,"directoryPath",directory,"relativePath",directory.isEmpty()?r.displayName:directory+"/"+r.displayName));if(r.placementLifecycle!=null)d.put("lifecycle",r.placementLifecycle);putTime(d,"updatedAt",r.placementUpdatedAtIso);return support.document("file-personal-entry",r,r.ownerPrincipalId,"",d);}
    private void checkFileImport(Map<String,Object>d){keys(d,"id","name","size","mimeType","sha256","ownerId","runId","category","createdAt","storage");keys(Values.object(d,"storage"),"backend","endpoint","region","bucket","key","pathStyle","accessKeyCredentialRef","secretKeyCredentialRef");}
    private void checkFileWriteJobImport(Map<String,Object>d){keys(d,"id","status","file","relativePath","stage","attempts","errorCode","error","updatedAt");checkFileImport(Values.object(d,"file"));}
    private void checkFileFolderImport(Map<String,Object>d){keys(d,"id","name","path");}
    private void checkPersonalEntryImport(Map<String,Object>d){keys(d,"id","fileId","displayName","directoryPath","relativePath","lifecycle","updatedAt");}
    /** 读取已在SQL限定范围的一页或兼容数组，投影不再截取记录。 */
    public List<RecordDocument> queryFiles(FileMapper.CatalogQuery query) { return mapper.queryFiles(query).stream().map(this::document).toList(); }
    /** 按与页面相同的权限和筛选条件计数。 */
    public long countFiles(FileMapper.CatalogQuery query) { return mapper.countFiles(query); }
}
