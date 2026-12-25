package com.shenzhenenergy.newplatform.persistence.operations;

import com.shenzhenenergy.newplatform.core.ApiException;
import com.shenzhenenergy.newplatform.core.PageRequest;
import com.shenzhenenergy.newplatform.core.RecordDocument;
import com.shenzhenenergy.newplatform.core.Values;
import com.shenzhenenergy.newplatform.operations.AuditChainService;
import com.shenzhenenergy.newplatform.persistence.shared.DomainRow;
import com.shenzhenenergy.newplatform.persistence.shared.LegacyImportHandler;
import com.shenzhenenergy.newplatform.persistence.shared.LegacyRecord;
import com.shenzhenenergy.newplatform.persistence.shared.PersistenceSupport;
import org.springframework.stereotype.Component;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/** 治理领域的明确实体存储；审计证据、组织事实和归档清单均映射独立列。 */
@Component
public final class OperationsData implements LegacyImportHandler {
    private static final String AUDIT="runtime-audit", HEAD="operations-audit-head", POLICY="retention-policy", ARCHIVE="retention-archive";
    /** V1沿用既有canonical算法；归档V1原文件不重写，新副本单独标记聚合投影格式。 */
    public static final String LEGACY_ARCHIVE_FORMAT="LEGACY_RECORD_V1", ARCHIVE_FORMAT="DOMAIN_DOCUMENT_V2";
    private static final Set<String> AUDIT_FIELDS=Set.of("id","userId","orgIds","runId","resourceId","apiKeyId","requestId","module","action","timestamp","details","chain");
    /** 固定审计正文列的存在位顺序，持久化后不得调整；缺失身份字段不能由存储信封补成正文。 */
    private static final List<String> AUDIT_BODY_FIELDS=List.of("id","userId","orgIds","runId","resourceId","apiKeyId","requestId","module","action","timestamp","details");
    private final OperationsMapper mapper;
    private final PersistenceSupport support;

    /** 注入固定治理Mapper和只提供事务/转换的公共组件。 */
    public OperationsData(OperationsMapper mapper,PersistenceSupport support){this.mapper=mapper;this.support=support;}

    /** 查询有效审计；纳链数据先校验拆列投影与原始证据。 */
    public Optional<RecordDocument> findAudit(String id){return valid(mapper.findAudit(id)).map(this::auditDocument);}
    /** 获取必须存在的有效审计。 */
    public RecordDocument getAudit(String id){return required(findAudit(id));}
    /** 分页读取有效审计，兼容既有列表调用。 */
    public List<RecordDocument> listAudits(){return listAuditsForActor("",true);}
    /** 在SQL内完成身份、组织、时间和动作筛选。 */
    public List<RecordDocument> queryAudits(OperationsFilter filter){return mapper.queryAudits(filter).stream().map(this::auditDocument).toList();}

    /**
     * 历史名称只来自唯一不可变发布版本，不查询当前资源或当前授权内容。
     */
    public Map<PublishedAuditRef, PublishedAuditTarget> publishedAuditTargets(List<PublishedAuditRef> versions) {
        Map<PublishedAuditRef, PublishedAuditTarget> result = new LinkedHashMap<>();
        if (!versions.isEmpty()) for (var row : mapper.publishedAuditTargets(versions))
            result.put(new PublishedAuditRef(row.resourceId, row.publishedVersion), row);
        return result;
    }

    /**
     * 一页内去重的精确发布定位键。
     */
    public record PublishedAuditRef(String resourceId, long publishedVersion) {
    }

    /**
     * 历史补全只读取名称与类型，不装载不可变配置正文。
     */
    public static final class PublishedAuditTarget {
        public String resourceId, type, name;
        public long publishedVersion;
    }
    /** 页面总数沿用审计查询的主体及业务条件，不读取审计正文或推进摘要链。 */
    public long countAudits(OperationsFilter filter){return mapper.countAudits(filter);}
    /** 运行域兼容审计列表；身份边界在SQL内限制，管理员只扩大元数据范围。 */
    public List<RecordDocument> listAuditsForActor(String ownerId,boolean admin){
        OperationsFilter filter=new OperationsFilter();filter.principalId=admin?null:ownerId;List<RecordDocument> result=new ArrayList<>();
        while(true){List<AuditRow> page=mapper.queryAudits(filter);page.forEach(row->result.add(auditDocument(row)));if(page.size()<filter.limit)return result;AuditRow last=page.get(page.size()-1);filter.beforeAt=last.occurredAt;filter.beforeId=last.id;}
    }
    /** 用游标分批读取链验证快照，包含墓碑，禁止把历史删除事件重新签名。 */
    public List<RecordDocument> scanAudits(String after,int limit){return mapper.scanAudits(after,limit).stream().map(this::auditDocument).toList();}
    /** 核对是否已有纳链事件，缺少链头时拒绝重新起链。 */
    public boolean hasChainedAudits(){return mapper.chainedAuditCount()>0;}
    /** 原子插入审计和有序组织事实；链头推进由调用者在同一短事务完成。 */
    public RecordDocument createAudit(String id,String ownerId,String resourceId,Map<String,Object> data){
        return support.locked("runtime-audit:"+id,()->{
            if(mapper.findAudit(id)!=null)throw conflict();
            AuditRow row=auditRow(id,ownerId,resourceId,data);support.initialize(row);mapper.insertAudit(row);insertOrganizations(row,Values.strings(data,"orgIds"));
            return getAudit(id);
        });
    }
    /** 审计事实不可覆盖，兼容实体签名仅允许首次创建。 */
    public RecordDocument saveAudit(String id,String ownerId,String resourceId,Map<String,Object> data){return createAudit(id,ownerId,resourceId,data);}
    /** 普通业务不得删除审计；墓碑仅通过显式迁移原样导入。 */
    public void deleteAudit(String id){throw new ApiException(403,"PERMISSION_DENIED","审计事实不可由业务删除");}

    /** 读取有效链头；不自动修复或创建缺失水位。 */
    public Optional<RecordDocument> findAuditHead(String id){return valid(mapper.findAuditHead(id)).map(this::headDocument);}
    /** 获取有效链头。 */
    public RecordDocument getAuditHead(String id){return required(findAuditHead(id));}
    /** 列出服务端链头。 */
    public List<RecordDocument> listAuditHeads(){return mapper.listAuditHeads().stream().map(this::headDocument).toList();}
    /** 只在审计追加事务或迁移中创建链头。 */
    public RecordDocument createAuditHead(String id,String ownerId,String resourceId,Map<String,Object> data){return writeHead(id,data,true);}
    /** CAS推进链头；调用方必须持有operations:audit-chain事务锁。 */
    public RecordDocument saveAuditHead(String id,String ownerId,String resourceId,Map<String,Object> data){return writeHead(id,data,false);}
    /** 链头不得由普通业务删除。 */
    public void deleteAuditHead(String id){throw new ApiException(403,"PERMISSION_DENIED","摘要链头不可由业务删除");}

    /** 读取有效五类策略。 */
    public Optional<RecordDocument> findRetentionPolicy(String id){return valid(mapper.findRetentionPolicy(id)).map(this::policyDocument);}
    /** 获取有效五类策略。 */
    public RecordDocument getRetentionPolicy(String id){return required(findRetentionPolicy(id));}
    /** 列出有效策略。 */
    public List<RecordDocument> listRetentionPolicies(){return mapper.listRetentionPolicies().stream().map(this::policyDocument).toList();}
    /** 创建策略，保留维护者归属。 */
    public RecordDocument createRetentionPolicy(String id,String ownerId,String resourceId,Map<String,Object> data){return writePolicy(id,ownerId,data,true);}
    /** 原子替换五项策略，不触发在线删除。 */
    public RecordDocument saveRetentionPolicy(String id,String ownerId,String resourceId,Map<String,Object> data){return writePolicy(id,ownerId,data,false);}
    /** 软删除策略覆盖，后续恢复配置默认值。 */
    public void deleteRetentionPolicy(String id){support.locked("retention-policy:"+id,()->{mapper.deleteRetentionPolicy(id);return null;});}

    /** 读取有效清单，不打开归档正文。 */
    public Optional<RecordDocument> findArchive(String id){return valid(mapper.findArchive(id)).map(this::archiveDocument);}
    /** 获取有效归档清单。 */
    public RecordDocument getArchive(String id){return required(findArchive(id));}
    /** 兼容全量清单接口，实际SQL使用稳定主键游标分批读取。 */
    public List<RecordDocument> listArchives(){List<RecordDocument> result=new ArrayList<>();String after="";while(true){List<RecordDocument> page=pageArchives(after,200);if(page.isEmpty())return result;result.addAll(page);after=page.get(page.size()-1).id();}}
    /** 按稳定主键游标读取清单，不把领域名解释为表名。 */
    public List<RecordDocument> pageArchives(String after,int limit){return mapper.pageArchives(after,limit).stream().map(this::archiveDocument).toList();}
    /** 按页面偏移读取有效归档清单，顺序与原列表相同。 */
    public List<RecordDocument> pageArchives(PageRequest page){return mapper.queryArchivePage(page.pageSize(),page.offset()).stream().map(this::archiveDocument).toList();}
    /** 统计原列表相同有效状态范围内的归档清单。 */
    public long countArchives(){return mapper.countArchives();}
    /** 创建新归档定位记录。 */
    public RecordDocument createArchive(String id,String ownerId,String resourceId,Map<String,Object> data){return writeArchive(id,ownerId,resourceId,data,true);}
    /** CAS推进清单状态，原路径、摘要和格式来自该条清单。 */
    public RecordDocument saveArchive(String id,String ownerId,String resourceId,Map<String,Object> data){return writeArchive(id,ownerId,resourceId,data,false);}
    /** 仅删除清单墓碑，绝不删除归档文件和在线源数据。 */
    public void deleteArchive(String id){support.locked("retention-archive:"+id,()->{mapper.deleteArchive(id);return null;});}

    /** 只向迁移工具暴露四种遗留来源；在线访问使用明确实体方法。 */
    @Override public Set<String> kinds(){return Set.of(AUDIT,HEAD,POLICY,ARCHIVE);}
    /** 无损导入旧ID、CAS版本、墓碑、时间、链证据及组织顺序；冲突不覆盖目标。 */
    @Override public void importRecord(LegacyRecord source){
        if(!kinds().contains(source.kind()))throw new IllegalArgumentException("不支持的治理来源："+source.kind());
        Set<String> allowed=switch(source.kind()){
            case AUDIT->AUDIT_FIELDS;
            case HEAD->Set.of("sequence","hash","recordId");
            case POLICY->Set.of("sessionDays","fileDays","knowledgeDays","usageDays","auditDays");
            case ARCHIVE->Set.of("id","domain","sourceKind","sourceId","sourceVersion","ownerId","resourceId","anchorAt","archivedAt","sha256","path","status","errorCode","originalDataRetained","sourceFormat");
            default->throw new IllegalArgumentException("未知治理来源");
        };
        for(String field:source.data().keySet())if(!allowed.contains(field))throw new ApiException(409,"UNMAPPED_LEGACY_FIELD","未建模治理字段："+field);
        if((HEAD.equals(source.kind())&&(!blank(source.ownerId())||!blank(source.resourceId())))||(POLICY.equals(source.kind())&&!blank(source.resourceId())))throw new ApiException(409,"UNMAPPED_LEGACY_REFERENCE","治理源包含未建模的所有者或资源引用");
        support.locked("operations:import:"+source.kind()+":"+source.id(),()->{
            switch(source.kind()){
                case AUDIT->{AuditRow row=auditRow(source.id(),source.ownerId(),source.resourceId(),source.data());support.initialize(row,source);AuditRow old=mapper.findAudit(source.id());
                    if(old==null){mapper.insertAudit(row);insertOrganizations(row,Values.strings(source.data(),"orgIds"));}
                    else{sameImport(row,old);if(!Values.strings(source.data(),"orgIds").equals(organizations(old.id)))throw conflict();}}
                case HEAD->{AuditHeadRow row=headRow(source.id(),source.data());support.initialize(row,source);AuditHeadRow old=mapper.findAuditHead(source.id());if(old==null)mapper.insertAuditHead(row);else sameImport(row,old);}
                case POLICY->{RetentionPolicyRow row=policyRow(source.id(),source.ownerId(),source.data());support.initialize(row,source);RetentionPolicyRow old=mapper.findRetentionPolicy(source.id());if(old==null)mapper.insertRetentionPolicy(row);else sameImport(row,old);}
                case ARCHIVE->{ArchiveRow row=archiveRow(source.id(),source.ownerId(),source.resourceId(),source.data(),true);support.initialize(row,source);ArchiveRow old=mapper.findArchive(source.id());if(old==null)mapper.insertArchive(row);else sameImport(row,old);}
                default->throw new IllegalArgumentException("未知治理来源");
            }return null;
        });
    }

    private AuditRow auditRow(String id,String owner,String resource,Map<String,Object> data){
        // 未建模字段必须交给迁移预检报告，不能塞入万能extra_json或静默丢失。
        for(String field:data.keySet())if(!AUDIT_FIELDS.contains(field))throw new ApiException(409,"UNMAPPED_LEGACY_FIELD","未建模审计字段："+field);
        if((data.containsKey("id")&&!id.equals(Values.text(data,"id")))||(data.containsKey("userId")&&!Objects.toString(owner,"").equals(Values.text(data,"userId")))||(data.containsKey("resourceId")&&!Objects.toString(resource,"").equals(Values.text(data,"resourceId"))))throw new ApiException(409,"AUDIT_SOURCE_ENVELOPE_MISMATCH","审计正文身份与原存储信封不一致");
        AuditRow row=new AuditRow();row.id=id;row.actorRef=owner;row.resourceRef=resource;
        for(int index=0;index<AUDIT_BODY_FIELDS.size();index++)if(data.containsKey(AUDIT_BODY_FIELDS.get(index)))row.bodyFieldMask|=1<<index;
        String run=Values.text(data,"runId");if(!run.isBlank()){if(mapper.runExists(run))row.runId=run;else row.executionRef=run;}
        row.apiKeyId=nullable(Values.text(data,"apiKeyId"));row.requestId=nullable(Values.text(data,"requestId"));
        Map<String,Object> details=Values.object(data,"details");row.details=support.json(details);
        row.module=Values.text(data,"module",Values.text(details,"resourceType",Values.text(details,"type","RUNTIME")));row.actionCode=Values.text(data,"action");
        row.occurredAt=auditTime(Values.text(data,"timestamp"));row.durationMs=number(details,"durationMs");row.errorCode=nullable(Values.text(details,"errorCode"));row.errorType=nullable(Values.text(details,"errorType"));row.toolName=nullable(Values.text(details,"toolName"));
        if(data.containsKey("chain")){
            Map<String,Object> link=Values.object(data,"chain");row.chainSequence=Values.number(link,"sequence",-1);row.previousHash=Values.text(link,"previousHash");row.eventHash=Values.text(link,"hash");row.hashFormatVersion=1;
            Map<String,Object> body=new LinkedHashMap<>(data);body.remove("chain");row.hashBodyJson=support.json(body);
            if(row.chainSequence<1||!AuditChainService.digest(row.chainSequence,row.previousHash,body).equals(row.eventHash))throw new ApiException(409,"AUDIT_CHAIN_INVALID","原审计摘要不一致，禁止迁移重签");
            verifyProjection(row,body,Values.strings(data,"orgIds"));
        }
        return row;
    }
    private RecordDocument auditDocument(AuditRow row){
        List<String> orgs=organizations(row.id);Map<String,Object> data;
        if(row.chainSequence!=null){
            if(row.hashFormatVersion==null||row.hashFormatVersion!=1||row.hashBodyJson==null)throw corrupted();
            data=support.object(row.hashBodyJson);verifyProjection(row,data,orgs);
            if(!AuditChainService.digest(row.chainSequence,row.previousHash,data).equals(row.eventHash))throw corrupted();
            data.put("chain",Map.of("sequence",row.chainSequence,"previousHash",row.previousHash,"hash",row.eventHash));
        }else{
            if(row.previousHash!=null||row.eventHash!=null||row.hashFormatVersion!=null||row.hashBodyJson!=null)throw corrupted();
            data=new LinkedHashMap<>();data.put("id",row.id);data.put("userId",row.actorRef);data.put("resourceId",row.resourceRef);data.put("orgIds",orgs);
            data.put("runId",row.runId==null?Objects.toString(row.executionRef,""):row.runId);data.put("apiKeyId",Objects.toString(row.apiKeyId,""));data.put("requestId",Objects.toString(row.requestId,""));
            data.put("module",row.module);data.put("action",row.actionCode);data.put("timestamp",support.instant(row.occurredAt));data.put("details",support.object(row.details));
            // 查询投影仍使用拆列默认值，正文只返回原来存在的字段，避免给历史未纳链记录补造身份。
            for(int index=0;index<AUDIT_BODY_FIELDS.size();index++)if((row.bodyFieldMask&(1<<index))==0)data.remove(AUDIT_BODY_FIELDS.get(index));
        }
        return support.document(AUDIT,row,row.actorRef,row.resourceRef,data);
    }
    private void verifyProjection(AuditRow row,Map<String,Object> body,List<String> orgs){
        Map<String,Object> details=Values.object(body,"details");
        boolean same=row.id.equals(Values.text(body,"id"))&&Objects.toString(row.actorRef,"").equals(Values.text(body,"userId"))
                &&Objects.toString(row.resourceRef,"").equals(Values.text(body,"resourceId"))&&orgs.equals(Values.strings(body,"orgIds"))
                &&Objects.toString(row.runId==null?row.executionRef:row.runId,"").equals(Values.text(body,"runId"))
                &&Objects.toString(row.apiKeyId,"").equals(Values.text(body,"apiKeyId"))&&Objects.toString(row.requestId,"").equals(Values.text(body,"requestId"))
                &&Objects.equals(row.module,Values.text(body,"module",Values.text(details,"resourceType",Values.text(details,"type","RUNTIME"))))
                &&Objects.equals(row.actionCode,Values.text(body,"action"))&&Objects.equals(row.occurredAt,auditTime(Values.text(body,"timestamp")))
                &&Objects.equals(row.durationMs,number(details,"durationMs"))&&Objects.equals(row.errorCode,nullable(Values.text(details,"errorCode")))
                &&Objects.equals(row.errorType,nullable(Values.text(details,"errorType")))&&Objects.equals(row.toolName,nullable(Values.text(details,"toolName")))
                &&AuditChainService.digest(0,"projection",support.object(row.details)).equals(AuditChainService.digest(0,"projection",details));
        if(!same)throw new ApiException(500,"AUDIT_PROJECTION_MISMATCH","审计结构化投影与原始摘要证据不一致");
    }
    private void insertOrganizations(AuditRow row,List<String> orgs){
        if(new HashSet<>(orgs).size()!=orgs.size())throw new ApiException(409,"DUPLICATE_AUDIT_ORGANIZATION","原审计组织数组重复，禁止去重后伪造等价证据");
        int ordinal=0;for(String org:orgs){AuditOrgRow relation=new AuditOrgRow();relation.auditId=row.id;relation.orgId=org;relation.ordinal=ordinal++;relation.version=row.version;relation.statusCd=row.statusCd;relation.createdAt=row.createdAt;relation.updatedAt=row.updatedAt;mapper.insertAuditOrganization(relation);}
    }
    private List<String> organizations(String id){return mapper.auditOrganizations(id).stream().map(row->row.orgId).toList();}
    private RecordDocument writeHead(String id,Map<String,Object> data,boolean create){return support.locked("operations:audit-chain",()->{AuditHeadRow old=mapper.findAuditHead(id);checkWrite(old,create);AuditHeadRow row=headRow(id,data);if(old==null){support.initialize(row);mapper.insertAuditHead(row);}else{support.updated(row,old);support.changed(mapper.updateAuditHead(row,old.version));}return getAuditHead(id);});}
    private RecordDocument writePolicy(String id,String owner,Map<String,Object> data,boolean create){return support.locked("retention-policy:"+id,()->{RetentionPolicyRow old=mapper.findRetentionPolicy(id);checkWrite(old,create);RetentionPolicyRow row=policyRow(id,owner,data);if(old==null){support.initialize(row);mapper.insertRetentionPolicy(row);}else{support.updated(row,old);support.changed(mapper.updateRetentionPolicy(row,old.version));}return getRetentionPolicy(id);});}
    private RecordDocument writeArchive(String id,String owner,String resource,Map<String,Object> data,boolean create){return support.locked("retention-archive:"+id,()->{ArchiveRow old=mapper.findArchive(id);checkWrite(old,create);ArchiveRow row=archiveRow(id,owner,resource,data,false);if(old==null){support.initialize(row);mapper.insertArchive(row);}else{support.updated(row,old);support.changed(mapper.updateArchive(row,old.version));}return getArchive(id);});}
    private AuditHeadRow headRow(String id,Map<String,Object> data){AuditHeadRow row=new AuditHeadRow();row.id=id;row.sequence=Values.number(data,"sequence",0);row.hash=Values.text(data,"hash");row.auditEventId=Values.text(data,"recordId");return row;}
    private RetentionPolicyRow policyRow(String id,String owner,Map<String,Object> data){RetentionPolicyRow row=new RetentionPolicyRow();row.id=id;row.maintainedByRef=owner;row.sessionDays=Math.toIntExact(Values.number(data,"sessionDays",0));row.fileDays=Math.toIntExact(Values.number(data,"fileDays",0));row.knowledgeDays=Math.toIntExact(Values.number(data,"knowledgeDays",0));row.usageDays=Math.toIntExact(Values.number(data,"usageDays",0));row.auditDays=Math.toIntExact(Values.number(data,"auditDays",0));return row;}
    private ArchiveRow archiveRow(String id,String owner,String resource,Map<String,Object> data,boolean legacy){ArchiveRow row=new ArchiveRow();row.id=id;row.ownerRef=owner;row.resourceRef=resource;row.sourceDomain=Values.text(data,"domain");row.sourceKind=Values.text(data,"sourceKind");row.sourceId=Values.text(data,"sourceId");row.sourceVersion=Values.number(data,"sourceVersion",0);row.anchorAt=support.timestamp(Values.text(data,"anchorAt"));row.archivedAt=support.timestamp(Values.text(data,"archivedAt"));row.contentHash=Values.text(data,"sha256");row.archivePath=Values.text(data,"path");row.archiveStatus=Values.text(data,"status");row.errorCode=Values.text(data,"errorCode");row.originalDataRetained=Values.bool(data,"originalDataRetained",true);row.sourceFormat=legacy?LEGACY_ARCHIVE_FORMAT:Values.text(data,"sourceFormat",ARCHIVE_FORMAT);return row;}
    private RecordDocument headDocument(AuditHeadRow row){return support.document(HEAD,row,null,null,Map.of("sequence",row.sequence,"hash",row.hash,"recordId",row.auditEventId));}
    private RecordDocument policyDocument(RetentionPolicyRow row){return support.document(POLICY,row,row.maintainedByRef,null,Map.of("sessionDays",row.sessionDays,"fileDays",row.fileDays,"knowledgeDays",row.knowledgeDays,"usageDays",row.usageDays,"auditDays",row.auditDays));}
    private RecordDocument archiveDocument(ArchiveRow row){Map<String,Object> data=new LinkedHashMap<>();data.put("id",row.id);data.put("domain",row.sourceDomain);data.put("sourceKind",row.sourceKind);data.put("sourceId",row.sourceId);data.put("sourceVersion",row.sourceVersion);data.put("ownerId",row.ownerRef);data.put("resourceId",row.resourceRef);data.put("anchorAt",support.instant(row.anchorAt));data.put("archivedAt",support.instant(row.archivedAt));data.put("sha256",row.contentHash);data.put("path",row.archivePath);data.put("status",row.archiveStatus);data.put("errorCode",row.errorCode);data.put("originalDataRetained",row.originalDataRetained);data.put("sourceFormat",row.sourceFormat);return support.document(ARCHIVE,row,row.ownerRef,row.resourceRef,data);}
    private void sameImport(DomainRow expected,DomainRow actual){if(!Objects.equals(expected.createdAt,actual.createdAt)||!Objects.equals(expected.updatedAt,actual.updatedAt)||!AuditChainService.digest(0,"import",support.map(expected)).equals(AuditChainService.digest(0,"import",support.map(actual))))throw new ApiException(409,"MIGRATION_TARGET_CONFLICT","目标已存在不同内容或来源版本，禁止覆盖");}
    private void checkWrite(DomainRow old,boolean create){if(old!=null){if(create)throw conflict();if(!"VALID".equals(old.statusCd))throw new ApiException(409,"DELETED_RECORD","已删除记录不可隐式恢复");}}
    private <T extends DomainRow>Optional<T> valid(T row){return row==null||!"VALID".equals(row.statusCd)?Optional.empty():Optional.of(row);}
    private RecordDocument required(Optional<RecordDocument> row){return row.orElseThrow(()->new ApiException(404,"NOT_FOUND","记录不存在或已删除"));}
    private ApiException conflict(){return new ApiException(409,"CONFLICT","记录已存在");}
    private ApiException corrupted(){return new ApiException(500,"AUDIT_CHAIN_INVALID","审计原始证据或摘要已损坏");}
    private static String nullable(String value){return value==null||value.isBlank()?null:value;}
    private static boolean blank(String value){return value==null||value.isBlank();}
    private static Long number(Map<String,Object> data,String key){return data.get(key)==null?null:Values.number(data,key,0);}
    // PostgreSQL时间列精度为微秒，原纳秒时间字符串仍完整保存在hash_body_json，不参与重签。
    private static Timestamp auditTime(String value){return value==null||value.isBlank()?null:Timestamp.from(Instant.parse(value).truncatedTo(ChronoUnit.MICROS));}
}
