package com.shenzhenenergy.newplatform.persistence.memory;
import com.shenzhenenergy.newplatform.core.ApiException;
import com.shenzhenenergy.newplatform.core.RecordDocument;
import com.shenzhenenergy.newplatform.core.Values;
import com.shenzhenenergy.newplatform.persistence.shared.*;
import java.util.*;
import java.sql.Timestamp;
import org.springframework.stereotype.Component;
/** 以明确实体方法访问关系表；Map只作为旧服务投影，不落成整对象字段。 */
@Component
public final class MemoryData implements LegacyImportHandler {
    private final MemoryMapper mapper;
    private final PersistenceSupport support;
    /** 注入本领域专用Mapper和短事务支持。 */
    public MemoryData(MemoryMapper mapper,PersistenceSupport support){this.mapper=mapper;this.support=support;}
    /** 读取有效的memory，删除墓碑不作为有效业务对象返回。 */
    public Optional<RecordDocument> findMemory(String id){MemoryRow r=mapper.findMemory(id);return r==null||!"VALID".equals(r.statusCd)?Optional.empty():Optional.of(document(r));}
    /** 读取必需的memory，不存在时保留标准错误语义。 */
    public RecordDocument getMemory(String id){return findMemory(id).orElseThrow(()->missing());}
    /** 查询有效的memory；关键业务路径使用下方专用过滤查询。 */
    public List<RecordDocument> listMemories(){return mapper.listMemories().stream().map(this::document).toList();}
    /** 创建明确的memory，ID冲突及已删除墓碑均不会覆盖。 */
    public RecordDocument createMemory(String id,String ownerId,String resourceId,Map<String,Object> data){return writeMemory(id,ownerId,data,true);}
    /** 保存明确的memory；事务锁与CAS只保护本领域数据库操作。 */
    public RecordDocument saveMemory(String id,String ownerId,String resourceId,Map<String,Object> data){return writeMemory(id,ownerId,data,false);}
    /** 对memory保留逻辑墓碑，不级联物理删除其他实体。 */
    public void deleteMemory(String id){support.locked("memory:"+id,()->{MemoryRow old=mapper.findMemory(id);if(old!=null&&"VALID".equals(old.statusCd)){long expected=old.version;old.version++;old.statusCd="DELETED";old.updatedAt=Timestamp.from(java.time.Instant.now());support.changed(mapper.updateMemory(old,expected));}return null;});}
    private RecordDocument writeMemory(String id,String ownerId,Map<String,Object> data,boolean create){return support.locked("memory:"+id,()->{
        MemoryRow old=mapper.findMemory(id);if(create&&old!=null)throw conflict();if(old!=null&&!"VALID".equals(old.statusCd))throw deleted();
        MemoryRow row=toMemory(id,ownerId,data);if(old!=null&&"FORGOTTEN".equals(old.memoryStatus)&&!"FORGOTTEN".equals(row.memoryStatus))throw deleted();if(old==null){support.initialize(row);prepare(row,data);mapper.insertMemory(row);}else{support.updated(row,old);prepare(row,data);support.changed(mapper.updateMemory(row,old.version));}
        after(row,data,null);return document(row);});}
    /** 读取有效的memory-audit，删除墓碑不作为有效业务对象返回。 */
    public Optional<RecordDocument> findMemoryAudit(String id){MemoryAuditRow r=mapper.findMemoryAudit(id);return r==null||!"VALID".equals(r.statusCd)?Optional.empty():Optional.of(document(r));}
    /** 读取必需的memory-audit，不存在时保留标准错误语义。 */
    public RecordDocument getMemoryAudit(String id){return findMemoryAudit(id).orElseThrow(()->missing());}
    /** 查询有效的memory-audit；关键业务路径使用下方专用过滤查询。 */
    public List<RecordDocument> listMemoryAudits(){return mapper.listMemoryAudits().stream().map(this::document).toList();}
    /** 创建明确的memory-audit，ID冲突及已删除墓碑均不会覆盖。 */
    public RecordDocument createMemoryAudit(String id,String ownerId,String resourceId,Map<String,Object> data){return writeMemoryAudit(id,ownerId,data,true);}
    /** 保存明确的memory-audit；事务锁与CAS只保护本领域数据库操作。 */
    public RecordDocument saveMemoryAudit(String id,String ownerId,String resourceId,Map<String,Object> data){return writeMemoryAudit(id,ownerId,data,false);}
    /** 对memory-audit保留逻辑墓碑，不级联物理删除其他实体。 */
    public void deleteMemoryAudit(String id){support.locked("memory-audit:"+id,()->{MemoryAuditRow old=mapper.findMemoryAudit(id);if(old!=null&&"VALID".equals(old.statusCd)){long expected=old.version;old.version++;old.statusCd="DELETED";old.updatedAt=Timestamp.from(java.time.Instant.now());support.changed(mapper.updateMemoryAudit(old,expected));}return null;});}
    private RecordDocument writeMemoryAudit(String id,String ownerId,Map<String,Object> data,boolean create){return support.locked("memory-audit:"+id,()->{
        MemoryAuditRow old=mapper.findMemoryAudit(id);if(create&&old!=null)throw conflict();if(old!=null&&!"VALID".equals(old.statusCd))throw deleted();
        MemoryAuditRow row=toMemoryAudit(id,ownerId,data);if(old==null){support.initialize(row);mapper.insertMemoryAudit(row);}else{support.updated(row,old);support.changed(mapper.updateMemoryAudit(row,old.version));}
        return document(row);});}
    /** 读取有效的memory-vector-job，删除墓碑不作为有效业务对象返回。 */
    public Optional<RecordDocument> findMemoryVectorJob(String id){MemoryVectorJobRow r=mapper.findMemoryVectorJob(id);return r==null||!"VALID".equals(r.statusCd)?Optional.empty():Optional.of(document(r));}
    /** 读取必需的memory-vector-job，不存在时保留标准错误语义。 */
    public RecordDocument getMemoryVectorJob(String id){return findMemoryVectorJob(id).orElseThrow(()->missing());}
    /** 查询有效的memory-vector-job；关键业务路径使用下方专用过滤查询。 */
    public List<RecordDocument> listMemoryVectorJobs(){return mapper.listMemoryVectorJobs().stream().map(this::document).toList();}
    /** 创建明确的memory-vector-job，ID冲突及已删除墓碑均不会覆盖。 */
    public RecordDocument createMemoryVectorJob(String id,String ownerId,String resourceId,Map<String,Object> data){return writeMemoryVectorJob(id,ownerId,data,true);}
    /** 保存明确的memory-vector-job；事务锁与CAS只保护本领域数据库操作。 */
    public RecordDocument saveMemoryVectorJob(String id,String ownerId,String resourceId,Map<String,Object> data){return writeMemoryVectorJob(id,ownerId,data,false);}
    /** 对memory-vector-job保留逻辑墓碑，不级联物理删除其他实体。 */
    public void deleteMemoryVectorJob(String id){support.locked("memory-vector-job:"+id,()->{MemoryVectorJobRow old=mapper.findMemoryVectorJob(id);if(old!=null&&"VALID".equals(old.statusCd)){long expected=old.version;old.version++;old.statusCd="DELETED";old.updatedAt=Timestamp.from(java.time.Instant.now());support.changed(mapper.updateMemoryVectorJob(old,expected));}return null;});}
    private RecordDocument writeMemoryVectorJob(String id,String ownerId,Map<String,Object> data,boolean create){return support.locked("memory-vector-job:"+id,()->{
        MemoryVectorJobRow old=mapper.findMemoryVectorJob(id);if(create&&old!=null)throw conflict();if(old!=null&&!"VALID".equals(old.statusCd))throw deleted();
        MemoryVectorJobRow row=toMemoryVectorJob(id,ownerId,data);if(old==null){support.initialize(row);mapper.insertMemoryVectorJob(row);}else{support.updated(row,old);support.changed(mapper.updateMemoryVectorJob(row,old.version));}
        return document(row);});}
    /** 仅离线迁移入口使用旧kind分流，在线路径没有kind参数。 */
    @Override public Set<String> kinds(){return Set.of("memory","memory-audit","memory-vector-job");}
    /** 导入源版本、时间与墓碑；父实体缺失时显式报告而非伪造。 */
    @Override public void importRecord(LegacyRecord source){support.locked("legacy:"+source.kind()+":"+source.id(),()->{switch(source.kind()){
        case "memory" -> {checkMemoryImport(source.data());if(mapper.findMemory(source.id())!=null)throw conflict();MemoryRow row=toMemory(source.id(),source.ownerId(),source.data());support.initialize(row,source);prepare(row,source.data());mapper.insertMemory(row);after(row,source.data(),source);}
        case "memory-audit" -> {checkMemoryAuditImport(source.data());if(mapper.findMemoryAudit(source.id())!=null)throw conflict();MemoryAuditRow row=toMemoryAudit(source.id(),source.ownerId(),source.data());support.initialize(row,source);mapper.insertMemoryAudit(row);}
        case "memory-vector-job" -> {checkMemoryVectorJobImport(source.data());if(mapper.findMemoryVectorJob(source.id())!=null)throw conflict();MemoryVectorJobRow row=toMemoryVectorJob(source.id(),source.ownerId(),source.data());support.initialize(row,source);mapper.insertMemoryVectorJob(row);}
        default -> throw new ApiException(400,"UNSUPPORTED_LEGACY_KIND","领域不支持此旧类别");}return null;});}
    private static ApiException missing(){return new ApiException(404,"NOT_FOUND","记录不存在或已删除");}
    private static ApiException conflict(){return new ApiException(409,"CONFLICT","记录已存在");}
    private static ApiException deleted(){return new ApiException(409,"DELETED_RECORD","已删除记录不可隐式恢复");}
    private static String nullable(String value){return value==null||value.isBlank()?null:value;}
    private static String text(String value){return value==null?"":value;}
    // 原ISO只表达对应业务事件；内容修订、可查询时间与行元数据各自独立。
    private static String rawTime(Map<String,Object> data,String field){Object value=data.get(field);return value==null?null:String.valueOf(value);}
    private static void putTime(Map<String,Object> data,String field,String iso){if(iso!=null)data.put(field,iso);}
    private static void keys(Map<String,Object> data,String... allowed){Set<String> valid=Set.of(allowed);for(String key:data.keySet())if(!valid.contains(key))throw new ApiException(400,"LEGACY_FIELD_UNMAPPED","未映射的旧字段："+key);}
    // 以下是明确列与旧服务投影之间的双向转换。
    /** 仅查询本人未遗忘记忆。 */
    public List<RecordDocument> listMemoriesByOwner(String ownerId){return mapper.listMemoriesByOwner(ownerId,false).stream().map(this::document).toList();}
    /** 仅查询本人已经完成索引的活动记忆。 */
    public List<RecordDocument> listIndexedMemoriesByOwner(String ownerId){return mapper.listMemoriesByOwner(ownerId,true).stream().map(this::document).toList();}
    /** 仅查询本人的补偿任务。 */
    public List<RecordDocument> listMemoryVectorJobsByOwner(String ownerId){return mapper.listMemoryVectorJobsByOwner(ownerId).stream().map(this::document).toList();}
    /** 按原记忆ID查询已冻结向量落点，源已删除时也可清理。 */
    public List<RecordDocument> listMemoryVectorJobsByMemory(String memoryId){return mapper.listMemoryVectorJobsByMemory(memoryId).stream().map(this::document).toList();}
    /** 到期队列查询使用SQL状态和时间索引。 */
    public List<RecordDocument> listDueMemoryVectorJobs(java.time.Instant now){return mapper.listDueMemoryVectorJobs(Timestamp.from(now)).stream().map(this::document).toList();}
    /** 启动恢复只定位中断的任务。 */
    public List<RecordDocument> listRunningMemoryVectorJobs(){return mapper.listRunningMemoryVectorJobs().stream().map(this::document).toList();}
    /** 查询某条记忆的摘要审计。 */
    public List<RecordDocument> listMemoryAuditsByMemory(String memoryId){return mapper.listMemoryAuditsByMemory(memoryId).stream().map(this::document).toList();}
    private MemoryRow toMemory(String id,String owner,Map<String,Object>d){
        MemoryRow r=new MemoryRow();r.id=id;r.ownerPrincipalId=owner;r.content=Values.text(d,"content");r.contentHash=Values.text(d,"contentHash");r.memoryCreatedAtIso=rawTime(d,"createdAt");r.memoryUpdatedAtIso=rawTime(d,"updatedAt");r.contentUpdatedAtIso=d.containsKey("contentUpdatedAt")?rawTime(d,"contentUpdatedAt"):r.memoryUpdatedAtIso;r.contentRevisionToken=Values.text(d,"contentRevisionToken",Values.text(d,"updatedAt"));r.contentUpdatedAt=support.timestamp(r.contentUpdatedAtIso);if(r.contentRevisionToken.isBlank()||r.contentUpdatedAt==null)throw new ApiException(400,"LEGACY_FIELD_MISSING","记忆缺少独立内容修订及更新时间");
        r.memoryStatus=Values.text(d,"status");r.indexStatus=nullable(Values.text(d,"indexStatus"));r.vectorCollection=nullable(Values.text(d,"collection"));r.vectorDimension=d.containsKey("indexDimensions")?(int)Values.number(d,"indexDimensions",0):null;r.embeddingModelId=nullable(Values.text(d,"indexModelId"));r.embeddingRevisionId=nullable(Values.text(d,"indexRevisionId"));r.embeddingModelVersion=d.containsKey("indexModelVersion")?Values.number(d,"indexModelVersion",0):null;var config=Values.object(d,"indexConfig");r.vectorEndpoint=nullable(Values.text(config,"qdrantUrl"));r.vectorCredentialRef=nullable(Values.text(config,"qdrantCredentialRef"));return r;
    }
    private MemoryAuditRow toMemoryAudit(String id,String owner,Map<String,Object>d){MemoryAuditRow r=new MemoryAuditRow();r.id=id;r.sourceMemoryId=Values.text(d,"memoryId");r.memoryId=mapper.findMemory(r.sourceMemoryId)==null?null:r.sourceMemoryId;r.ownerPrincipalId=owner;r.actionCode=Values.text(d,"action");r.contentHash=nullable(Values.text(d,"contentHash"));r.occurredAtIso=rawTime(d,"timestamp");r.occurredAt=support.timestamp(r.occurredAtIso);if(r.occurredAt==null)throw new ApiException(400,"LEGACY_FIELD_MISSING","记忆审计缺少真实发生时间");return r;}
    private MemoryVectorJobRow toMemoryVectorJob(String id,String owner,Map<String,Object>d){
        MemoryVectorJobRow r=new MemoryVectorJobRow();r.id=id;r.sourceMemoryId=Values.text(d,"memoryId");r.memoryId=mapper.findMemory(r.sourceMemoryId)==null?null:r.sourceMemoryId;r.ownerPrincipalId=nullable(owner);r.operation=Values.text(d,"kind");r.jobStatus=Values.text(d,"status");r.attempts=(int)Values.number(d,"attempts",0);r.jobCreatedAtIso=rawTime(d,"createdAt");r.stateUpdatedAtIso=rawTime(d,"updatedAt");if(d.get("nextAttemptAt") instanceof Number n)r.nextAttemptAt=new Timestamp(n.longValue());else if(d.get("nextAttemptAt") instanceof String iso&&!iso.isBlank()){r.nextAttemptAtIso=iso;r.nextAttemptAt=support.timestamp(iso);}
        var details=Values.object(d,"details");r.vectorCollection=nullable(Values.text(d,"collection",Values.text(details,"collection")));var config=d.containsKey("config")?Values.object(d,"config"):Values.object(details,"config");r.vectorEndpoint=nullable(Values.text(config,"qdrantUrl"));r.vectorCredentialRef=nullable(Values.text(config,"qdrantCredentialRef"));r.embeddingModelId=nullable(Values.text(d,"indexModelId",Values.text(details,"indexModelId")));r.embeddingRevisionId=nullable(Values.text(d,"indexRevisionId",Values.text(details,"indexRevisionId")));if(d.containsKey("indexModelVersion"))r.embeddingModelVersion=Values.number(d,"indexModelVersion",0);else if(details.containsKey("indexModelVersion"))r.embeddingModelVersion=Values.number(details,"indexModelVersion",0);if(d.containsKey("indexDimensions"))r.vectorDimension=(int)Values.number(d,"indexDimensions",0);else if(details.containsKey("indexDimensions"))r.vectorDimension=(int)Values.number(details,"indexDimensions",0);
        r.expectedContentHash=nullable(Values.text(d,"contentHash",Values.text(details,"contentHash")));r.expectedContentRevisionToken=nullable(Values.text(d,"contentRevisionToken",Values.text(d,"contentUpdatedAt",Values.text(details,"contentRevisionToken",Values.text(details,"contentUpdatedAt")))));
        if("MEMORY_INDEX".equals(r.operation)&&(r.expectedContentHash==null||r.expectedContentRevisionToken==null))throw new ApiException(400,"LEGACY_FIELD_MISSING","索引任务缺少冻结的内容hash或修订token，必须列入迁移预检");
        r.errorCode=nullable(Values.text(d,"errorCode"));r.errorMessage=nullable(Values.text(d,"error"));return r;
    }
    private void prepare(MemoryRow r,Map<String,Object>d){if("FORGOTTEN".equals(r.memoryStatus))r.content="";}
    private void after(MemoryRow r,Map<String,Object>d,LegacyRecord source){
        if("FORGOTTEN".equals(r.memoryStatus)){mapper.eraseMemoryTags(r.id);return;}
        // 原接口接收有序数组且允许重复；以位置作为关系键，不能按标签值去重。
        List<String> wanted=Values.strings(d,"tags");
        for(MemoryTagRow tag:mapper.listMemoryTags(r.id))if("VALID".equals(tag.statusCd)&&tag.ordinal>=wanted.size()){long version=tag.version;tag.version++;tag.statusCd="DELETED";tag.updatedAt=r.updatedAt;support.changed(mapper.updateMemoryTag(tag,version));}
        // 派生标签行的VALID表示最后快照成员；父墓碑控制在线可见性，不能混入已退役标签。
        // 导入DELETED父行也保留其最后数组；FORGOTTEN已在上方擦除，与逻辑删除分开。
        for(int ordinal=0;ordinal<wanted.size();ordinal++){String value=wanted.get(ordinal);MemoryTagRow old=mapper.findMemoryTag(r.id,ordinal);if(old!=null&&"VALID".equals(old.statusCd)&&Objects.equals(old.tag,value))continue;MemoryTagRow tag=new MemoryTagRow();tag.memoryId=r.id;tag.tag=value;tag.ordinal=ordinal;if(source==null)support.initialize(tag);else support.initialize(tag,source);tag.statusCd="VALID";if(old==null)mapper.insertMemoryTag(tag);else{support.updated(tag,old);tag.statusCd="VALID";support.changed(mapper.updateMemoryTag(tag,old.version));}}
    }
    private Map<String,Object> config(String endpoint,String credential){return Map.of("qdrantUrl",text(endpoint),"qdrantCredentialRef",text(credential));}
    private RecordDocument document(MemoryRow r){Map<String,Object>d=new LinkedHashMap<>();d.put("id",r.id);d.put("ownerId",r.ownerPrincipalId);d.put("content","FORGOTTEN".equals(r.memoryStatus)?"":r.content);d.put("tags","FORGOTTEN".equals(r.memoryStatus)?List.of():mapper.listMemoryTags(r.id).stream().filter(t->"VALID".equals(t.statusCd)).map(t->t.tag).toList());d.put("contentHash",r.contentHash);d.put("contentRevisionToken",r.contentRevisionToken);putTime(d,"contentUpdatedAt",r.contentUpdatedAtIso);d.put("status",r.memoryStatus);putTime(d,"createdAt",r.memoryCreatedAtIso);putTime(d,"updatedAt",r.memoryUpdatedAtIso);if(r.indexStatus!=null)d.put("indexStatus",r.indexStatus);if(r.vectorCollection!=null)d.put("collection",r.vectorCollection);if(r.vectorDimension!=null)d.put("indexDimensions",r.vectorDimension);if(r.embeddingModelId!=null)d.put("indexModelId",r.embeddingModelId);if(r.embeddingRevisionId!=null)d.put("indexRevisionId",r.embeddingRevisionId);if(r.embeddingModelVersion!=null)d.put("indexModelVersion",r.embeddingModelVersion);if(r.vectorEndpoint!=null||r.vectorCredentialRef!=null)d.put("indexConfig",config(r.vectorEndpoint,r.vectorCredentialRef));return support.document("memory",r,r.ownerPrincipalId,"",d);}
    private RecordDocument document(MemoryAuditRow r){Map<String,Object>d=new LinkedHashMap<>();d.put("id",r.id);d.put("memoryId",r.sourceMemoryId);d.put("action",r.actionCode);d.put("contentHash",text(r.contentHash));putTime(d,"timestamp",r.occurredAtIso);return support.document("memory-audit",r,r.ownerPrincipalId,"",d);}
    private RecordDocument document(MemoryVectorJobRow r){
        Map<String,Object>d=new LinkedHashMap<>();d.put("id",r.id);d.put("memoryId",r.sourceMemoryId);d.put("kind",r.operation);d.put("status",r.jobStatus);d.put("attempts",r.attempts);putTime(d,"createdAt",r.jobCreatedAtIso);putTime(d,"updatedAt",r.stateUpdatedAtIso);if(r.nextAttemptAtIso!=null)d.put("nextAttemptAt",r.nextAttemptAtIso);else if(r.nextAttemptAt!=null)d.put("nextAttemptAt",r.nextAttemptAt.getTime());
        Map<String,Object>details=new LinkedHashMap<>();if("MEMORY_INDEX".equals(r.operation)){details.put("contentHash",text(r.expectedContentHash));details.put("contentUpdatedAt",text(r.expectedContentRevisionToken));}else{details.put("collection",text(r.vectorCollection));details.put("config",config(r.vectorEndpoint,r.vectorCredentialRef));}
        if(r.embeddingModelId!=null)details.put("indexModelId",r.embeddingModelId);if(r.embeddingRevisionId!=null)details.put("indexRevisionId",r.embeddingRevisionId);if(r.embeddingModelVersion!=null)details.put("indexModelVersion",r.embeddingModelVersion);if(r.vectorDimension!=null)details.put("indexDimensions",r.vectorDimension);d.put("details",details);if(r.expectedContentHash!=null)d.put("contentHash",r.expectedContentHash);if(r.expectedContentRevisionToken!=null){d.put("contentRevisionToken",r.expectedContentRevisionToken);d.put("contentUpdatedAt",r.expectedContentRevisionToken);}if(r.vectorCollection!=null)d.put("collection",r.vectorCollection);if(r.vectorEndpoint!=null||r.vectorCredentialRef!=null)d.put("config",config(r.vectorEndpoint,r.vectorCredentialRef));if(r.embeddingModelId!=null)d.put("indexModelId",r.embeddingModelId);if(r.embeddingRevisionId!=null)d.put("indexRevisionId",r.embeddingRevisionId);if(r.embeddingModelVersion!=null)d.put("indexModelVersion",r.embeddingModelVersion);if(r.vectorDimension!=null)d.put("indexDimensions",r.vectorDimension);d.put("errorCode",text(r.errorCode));d.put("error",text(r.errorMessage));return support.document("memory-vector-job",r,text(r.ownerPrincipalId),"",d);
    }
    private void checkMemoryImport(Map<String,Object>d){keys(d,"id","ownerId","content","tags","contentHash","status","createdAt","updatedAt","contentUpdatedAt","contentRevisionToken","indexStatus","collection","indexConfig","indexDimensions","indexModelId","indexRevisionId","indexModelVersion");keys(Values.object(d,"indexConfig"),"qdrantUrl","qdrantCredentialRef");}
    private void checkMemoryAuditImport(Map<String,Object>d){keys(d,"id","memoryId","action","contentHash","timestamp");}
    private void checkMemoryVectorJobImport(Map<String,Object>d){keys(d,"id","memoryId","kind","status","attempts","details","createdAt","updatedAt","nextAttemptAt","collection","config","contentHash","contentUpdatedAt","contentRevisionToken","indexModelId","indexRevisionId","indexModelVersion","indexDimensions","errorCode","error");var details=Values.object(d,"details");keys(details,"contentHash","contentUpdatedAt","contentRevisionToken","collection","config","indexModelId","indexRevisionId","indexModelVersion","indexDimensions");keys(Values.object(d,"config"),"qdrantUrl","qdrantCredentialRef");keys(Values.object(details,"config"),"qdrantUrl","qdrantCredentialRef");}
    /** 读取已在SQL限定范围的一页或兼容数组，投影不再截取记录。 */
    public List<RecordDocument> queryMemories(MemoryMapper.CatalogQuery query) { return mapper.queryMemories(query).stream().map(this::document).toList(); }
    /** 按与页面相同的权限和筛选条件计数。 */
    public long countMemories(MemoryMapper.CatalogQuery query) { return mapper.countMemories(query); }
    /** 读取已在SQL限定范围的一页或兼容数组，投影不再截取记录。 */
    public List<RecordDocument> queryMemoryJobs(MemoryMapper.CatalogQuery query) { return mapper.queryMemoryJobs(query).stream().map(this::document).toList(); }
    /** 按与页面相同的权限和筛选条件计数。 */
    public long countMemoryJobs(MemoryMapper.CatalogQuery query) { return mapper.countMemoryJobs(query); }
}
