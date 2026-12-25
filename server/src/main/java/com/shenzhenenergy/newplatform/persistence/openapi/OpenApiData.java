package com.shenzhenenergy.newplatform.persistence.openapi;

import com.shenzhenenergy.newplatform.core.ApiException;
import com.shenzhenenergy.newplatform.core.PageRequest;
import com.shenzhenenergy.newplatform.core.RecordDocument;
import com.shenzhenenergy.newplatform.core.Values;
import com.shenzhenenergy.newplatform.persistence.identity.IdentityData;
import com.shenzhenenergy.newplatform.persistence.shared.LegacyImportHandler;
import com.shenzhenenergy.newplatform.persistence.shared.LegacyRecord;
import com.shenzhenenergy.newplatform.persistence.shared.PersistenceSupport;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;

/** openapi领域明确实体存储；接口聚合由列与关系装配，在线不通过kind路由。 */
@Component
public final class OpenApiData implements LegacyImportHandler {
    private final OpenApiMapper mapper;
    private final PersistenceSupport p;
    private final IdentityData identity;
    /** 注入固定领域Mapper与短事务支持。 */
    public OpenApiData(OpenApiMapper mapper,PersistenceSupport p,IdentityData identity){this.mapper=mapper;this.p=p;this.identity=identity;}
    /** 在现有业务键上保持跨实体短事务，调用者不可在锁中联网。 */
    public <T>T locked(String key,Supplier<T> work){return p.locked(key,work);}
    /** 明确DTO到接口对象的类型转换。 */
    public Map<String,Object> map(Object value){return p.map(value);}
    /** 读取有效平台API Key；不存在或墓碑返回空。 */
    public Optional<RecordDocument> findApiKey(String id){checkId(id);ApiKeyRow row=mapper.findApiKey(id);return row==null||!"VALID".equals(row.statusCd)?Optional.empty():Optional.of(document(row));}
    /** 读取必需平台API Key，维持原NOT_FOUND语义。 */
    public RecordDocument getApiKey(String id){return findApiKey(id).orElseThrow(()->new ApiException(404,"NOT_FOUND","记录不存在或已删除"));}
    /** 查询有效平台API Key，业务筛选使用同域专用SQL查询。 */
    public List<RecordDocument> listApiKeys(){return mapper.listApiKeys().stream().map(this::document).toList();}
    /** 按文本和运行状态读取Key，SQL内筛选后分页，避免装配全量Key关系。 */
    public List<RecordDocument> queryApiKeys(ApiKeyFilter filter,PageRequest page){return mapper.queryApiKeys(filter,page).stream().map(this::document).toList();}
    /** 统计同一筛选和状态时点下的有效Key数量，包含业务上已吊销记录。 */
    public long countApiKeys(ApiKeyFilter filter){return mapper.countApiKeys(filter);}
    /** 创建平台API Key；参数保持既有聚合接口契约。 */
    public RecordDocument createApiKey(String id,String ownerId,String resourceId,Map<String,Object> data){return writeApiKey(id,ownerId,resourceId,data,true,null);}
    /** 保存平台API Key并在同一短事务内同步多值关系。 */
    public RecordDocument saveApiKey(String id,String ownerId,String resourceId,Map<String,Object> data){return writeApiKey(id,ownerId,resourceId,data,false,null);}

    /**
     * 逻辑删除平台API Key，不删除历史关系与其他授权来源；返回是否命中有效记录。
     */
    public boolean deleteApiKey(String id) {
        checkId(id);
        return p.locked("platform-api-key:" + id, () -> mapper.deleteApiKey(id) > 0);
    }
    private RecordDocument writeApiKey(String id,String ownerId,String resourceId,Map<String,Object> data,boolean create,LegacyRecord source){
        checkId(id);
        return p.locked("platform-api-key:"+id,()->{
            ApiKeyRow old=mapper.findApiKey(id);
            if(old!=null&&create)throw new ApiException(409,source==null?"CONFLICT":"MIGRATION_TARGET_EXISTS","记录已存在，迁移须按账本核对后跳过");
            if(old!=null&&source==null&&!"VALID".equals(old.statusCd))throw new ApiException(409,"DELETED_RECORD","已删除记录不可隐式恢复");
            ApiKeyRow row=new ApiKeyRow();row.id=id;
            if(source!=null)p.initialize(row,source);else if(old==null)p.initialize(row);else p.updated(row,old);
            row.principalId="api-key:"+id;
            row.name=Values.text(data,"name");
            row.ownerOrgId=Values.text(data,"ownerOrgId");
            row.description=Values.text(data,"description");
            row.secretDigest=Values.text(data,"secretDigest");
            row.secretPrefix=Values.text(data,"secretPrefix");
            row.enabled=Values.bool(data,"enabled",false);
            row.expiresAt=p.timestamp(Values.text(data,"expiresAt"));
            row.revokedAt=p.timestamp(Values.text(data,"revokedAt"));
            row.createdBy=Values.text(data,"createdBy",ownerId);
            row.businessCreatedAt=p.timestamp(Values.text(data,"createdAt"));
            row.businessUpdatedAt=p.timestamp(Values.text(data,"updatedAt"));
            if(source==null)identity.ensurePrincipal(row.principalId,"API_KEY");else identity.importPrincipal(row.principalId,"API_KEY",source);
            if(source!=null)metadata(source,row.createdBy,null);
            if(old==null)mapper.insertApiKey(row);else{if(source!=null)throw new ApiException(409,"MIGRATION_TARGET_EXISTS","迁移目标已存在，需由迁移账本核对源摘要后跳过");p.changed(mapper.updateApiKey(row,old.version));}
            mapper.clearApiKeyScopes(id,row.updatedAt);int ordinalApiKeyScope=0;
            for(String value:new LinkedHashSet<>(Values.strings(data,"apiScopes"))){ApiKeyScopeRow relation=new ApiKeyScopeRow();relation.keyId=id;relation.scopeCode=value;relation.ordinal=ordinalApiKeyScope++;relation.version=source==null?1:source.version();relation.statusCd=row.statusCd;relation.createdAt=source==null?row.updatedAt:row.createdAt;relation.updatedAt=row.updatedAt;if(mapper.restoreApiKeyScope(relation)==0)mapper.insertApiKeyScope(relation);}
            mapper.clearApiKeyBundles(id,row.updatedAt);int ordinalApiKeyBundle=0;
            for(String value:new LinkedHashSet<>(Values.strings(data,"bundleIds"))){ApiKeyBundleRow relation=new ApiKeyBundleRow();relation.keyId=id;relation.bundleId=value;relation.ordinal=ordinalApiKeyBundle++;relation.version=source==null?1:source.version();relation.statusCd=row.statusCd;relation.createdAt=source==null?row.updatedAt:row.createdAt;relation.updatedAt=row.updatedAt;if(mapper.restoreApiKeyBundle(relation)==0)mapper.insertApiKeyBundle(relation);}
            return document(row);
        });
    }
    private RecordDocument document(ApiKeyRow row){
        Map<String,Object> data=new LinkedHashMap<>();
        data.put("id",row.id);
        data.put("name",row.name);
        data.put("ownerOrgId",row.ownerOrgId);
        data.put("description",row.description);
        data.put("secretDigest",row.secretDigest);
        data.put("secretPrefix",row.secretPrefix);
        data.put("enabled",row.enabled);
        data.put("expiresAt",p.instant(row.expiresAt));
        data.put("createdBy",row.createdBy);
        data.put("apiScopes",mapper.listApiKeyScopes(row.id).stream().map(value->value.scopeCode).toList());
        data.put("bundleIds",mapper.listApiKeyBundles(row.id).stream().map(value->value.bundleId).toList());
        if(row.revokedAt!=null)data.put("revokedAt",p.instant(row.revokedAt));if(row.businessCreatedAt!=null)data.put("createdAt",p.instant(row.businessCreatedAt));if(row.businessUpdatedAt!=null)data.put("updatedAt",p.instant(row.businessUpdatedAt));
        return p.document("platform-api-key",row,row.createdBy,null,data);
    }
    /** 读取有效Key请求审计；不存在或墓碑返回空。 */
    public Optional<RecordDocument> findApiRequest(String id){checkId(id);ApiRequestRow row=mapper.findApiRequest(id);return row==null||!"VALID".equals(row.statusCd)?Optional.empty():Optional.of(document(row));}
    /** 读取必需Key请求审计，维持原NOT_FOUND语义。 */
    public RecordDocument getApiRequest(String id){return findApiRequest(id).orElseThrow(()->new ApiException(404,"NOT_FOUND","记录不存在或已删除"));}
    /** 查询有效Key请求审计，业务筛选使用同域专用SQL查询。 */
    public List<RecordDocument> listApiRequests(){return mapper.listApiRequests().stream().map(this::document).toList();}
    /** 创建Key请求审计；参数保持既有聚合接口契约。 */
    public RecordDocument createApiRequest(String id,String ownerId,String resourceId,Map<String,Object> data){return writeApiRequest(id,ownerId,resourceId,data,true,null);}
    /** 保存Key请求审计并在同一短事务内同步多值关系。 */
    public RecordDocument saveApiRequest(String id,String ownerId,String resourceId,Map<String,Object> data){return writeApiRequest(id,ownerId,resourceId,data,false,null);}
    /** 逻辑删除Key请求审计，不删除历史关系与其他授权来源。 */
    public void deleteApiRequest(String id){checkId(id);p.locked("api-key-audit:"+id,()->{mapper.deleteApiRequest(id);return null;});}
    private RecordDocument writeApiRequest(String id,String ownerId,String resourceId,Map<String,Object> data,boolean create,LegacyRecord source){
        checkId(id);
        return p.locked("api-key-audit:"+id,()->{
            ApiRequestRow old=mapper.findApiRequest(id);
            if(old!=null&&create)throw new ApiException(409,source==null?"CONFLICT":"MIGRATION_TARGET_EXISTS","记录已存在，迁移须按账本核对后跳过");
            if(old!=null&&source==null&&!"VALID".equals(old.statusCd))throw new ApiException(409,"DELETED_RECORD","已删除记录不可隐式恢复");
            ApiRequestRow row=new ApiRequestRow();row.id=id;
            if(source!=null)p.initialize(row,source);else if(old==null)p.initialize(row);else p.updated(row,old);
            row.apiKeyId=Values.text(data,"keyId");
            row.requestId=Values.text(data,"requestId");
            row.traceId=Values.text(data,"traceId");
            row.httpMethod=Values.text(data,"method");
            row.requestPath=Values.text(data,"path");
            row.httpStatus=(int)Values.number(data,"status",0);
            row.errorCode=Values.text(data,"errorCode");
            row.outcome=Values.text(data,"outcome");
            row.durationMs=Values.number(data,"durationMs",0);
            row.requestedAt=p.timestamp(Values.text(data,"timestamp"));
            if(source!=null)metadata(source,"api-key:"+row.apiKeyId,null);
            if(old==null)mapper.insertApiRequest(row);else{if(source!=null)throw new ApiException(409,"MIGRATION_TARGET_EXISTS","迁移目标已存在，需由迁移账本核对源摘要后跳过");p.changed(mapper.updateApiRequest(row,old.version));}
            return document(row);
        });
    }
    private RecordDocument document(ApiRequestRow row){
        Map<String,Object> data=new LinkedHashMap<>();
        data.put("id",row.id);
        data.put("keyId",row.apiKeyId);
        data.put("requestId",row.requestId);
        data.put("traceId",row.traceId);
        data.put("method",row.httpMethod);
        data.put("path",row.requestPath);
        data.put("status",row.httpStatus);
        data.put("errorCode",text(row.errorCode));
        data.put("outcome",row.outcome);
        data.put("durationMs",row.durationMs);
        data.put("timestamp",p.instant(row.requestedAt));
        return p.document("api-key-audit",row,"api-key:"+row.apiKeyId,null,data);
    }
    /** 声明本领域支持的旧实体类别，仅供离线导入分流。 */
    @Override public Set<String> kinds(){return Set.of("platform-api-key","api-key-audit");}
    /** 显式导入各类实体，保留源ID、版本、时间、墓碑并展开关系。 */
    @Override public void importRecord(LegacyRecord source){
        switch(source.kind()){
            case "platform-api-key" -> {coverage(source,Set.of("id","name","ownerOrgId","description","secretDigest","secretPrefix","enabled","expiresAt","createdBy","apiScopes","bundleIds","revokedAt","createdAt","updatedAt"));writeApiKey(source.id(),source.ownerId(),source.resourceId(),source.data(),true,source);}
            case "api-key-audit" -> {coverage(source,Set.of("id","keyId","requestId","traceId","method","path","status","errorCode","outcome","durationMs","timestamp"));writeApiRequest(source.id(),source.ownerId(),source.resourceId(),source.data(),true,source);}
            default -> throw new ApiException(400,"MIGRATION_KIND_UNSUPPORTED","领域不支持该源类别");
        }
    }
    private void metadata(LegacyRecord source,String ownerId,String resourceId){if(!Objects.equals(source.ownerId(),ownerId)||!Objects.equals(source.resourceId(),resourceId))throw new ApiException(409,"MIGRATION_METADATA_UNMAPPED","源owner/resource与领域列不一致："+source.kind()+"/"+source.id());if(source.data().containsKey("id")&&!Objects.equals(source.id(),Values.text(source.data(),"id")))throw new ApiException(409,"MIGRATION_ID_CONFLICT","源聚合ID与记录ID不一致："+source.kind()+"/"+source.id());}
    private void coverage(LegacyRecord source,Set<String> keys){Set<String> unknown=new LinkedHashSet<>(source.data().keySet());unknown.removeAll(keys);if(!unknown.isEmpty())throw new ApiException(409,"MIGRATION_FIELD_UNMAPPED","未映射源字段："+source.kind()+"/"+source.id()+" "+unknown);}
    private void checkId(String id){if(id==null||id.isBlank()||id.length()>240)throw new ApiException(400,"VALIDATION_FAILED","存储标识无效");}
    private String nullable(String value){return value==null||value.isBlank()?null:value;}
    private String text(String value){return value==null?"":value;}
    /** 当前绑定指定包且未吊销的Key，避免全Key扫描。 */
    public List<RecordDocument> apiKeysByBundle(String bundleId){return mapper.apiKeysByBundle(bundleId).stream().map(this::document).toList();}
    /** 按明确条件筛选请求审计，排序交给数据库。 */
    public List<RecordDocument> queryRequests(ApiRequestFilter filter){return mapper.queryRequests(filter).stream().map(this::document).toList();}
    /** 只读取指定页请求，空page沿用旧查询；模型用量和Run只装配当前页请求。 */
    public List<RecordDocument> queryRequests(ApiRequestFilter filter,PageRequest page){return page==null?queryRequests(filter):mapper.queryRequestsPage(filter,page).stream().map(this::document).toList();}
    /** 读取SQL请求统计。 */
    public Map<String,Object> requestSummary(ApiRequestFilter filter){return p.map(mapper.requestSummary(filter));}
    /** 读取按模型调用主表计算的总量。 */
    public Map<String,Object> usageSummary(ApiRequestFilter filter){return p.map(mapper.usageSummary(filter));}
    /** 读取调用时模型/版本分组统计，不关联当前草稿。 */
    public List<Map<String,Object>> modelSummary(ApiRequestFilter filter){return mapper.modelSummary(filter).stream().map(p::map).toList();}
    /** 请求关联的模型调用；未知token保持NULL。 */
    public List<Map<String,Object>> requestUsage(String keyId,String requestId){return mapper.requestUsage(keyId,requestId).stream().map(row->{Map<String,Object> value=p.map(row);value.put("startedAt",p.instant(row.startedAt));if(row.finishedAt==null)value.remove("finishedAt");else value.put("finishedAt",p.instant(row.finishedAt));if(row.runId==null)value.remove("runId");if(row.outcome==null)value.remove("outcome");if(row.errorCode==null)value.remove("errorCode");return value;}).toList();}
    /** 请求关联的真实运行；无需预先存在请求行。 */
    public List<Map<String,Object>> requestRuns(String keyId,String requestId){return mapper.requestRuns(keyId,requestId).stream().map(row->{Map<String,Object> value=p.map(row);value.put("acceptedAt",p.instant(row.acceptedAt));if(row.startedAt==null)value.remove("startedAt");else value.put("startedAt",p.instant(row.startedAt));if(row.finishedAt==null)value.remove("finishedAt");else value.put("finishedAt",p.instant(row.finishedAt));if(row.errorCode==null)value.remove("errorCode");return value;}).toList();}
}
