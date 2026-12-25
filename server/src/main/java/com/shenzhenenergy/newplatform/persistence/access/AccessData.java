package com.shenzhenenergy.newplatform.persistence.access;

import com.shenzhenenergy.newplatform.core.ApiException;
import com.shenzhenenergy.newplatform.core.RecordDocument;
import com.shenzhenenergy.newplatform.core.Values;
import com.shenzhenenergy.newplatform.persistence.shared.LegacyImportHandler;
import com.shenzhenenergy.newplatform.persistence.shared.LegacyRecord;
import com.shenzhenenergy.newplatform.persistence.shared.PersistenceSupport;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;

/** access领域明确实体存储；接口聚合由列与关系装配，在线不通过kind路由。 */
@Component
public final class AccessData implements LegacyImportHandler {
    private final AccessMapper mapper;
    private final PersistenceSupport p;
    /** 注入固定领域Mapper与短事务支持。 */
    public AccessData(AccessMapper mapper,PersistenceSupport p){this.mapper=mapper;this.p=p;}
    /** 在现有业务键上保持跨实体短事务，调用者不可在锁中联网。 */
    public <T>T locked(String key,Supplier<T> work){return p.locked(key,work);}
    /** 明确DTO到接口对象的类型转换。 */
    public Map<String,Object> map(Object value){return p.map(value);}
    public List<String> ownedResourceTypes(String userId){return mapper.ownedResourceTypes(userId);}
    /** 读取有效资源包；不存在或墓碑返回空。 */
    public Optional<RecordDocument> findResourceBundle(String id){checkId(id);ResourceBundleRow row=mapper.findResourceBundle(id);return row==null||!"VALID".equals(row.statusCd)?Optional.empty():Optional.of(document(row));}
    /** 初始化判断是否曾登记，含逻辑删除记录；不将墓碑暴露为有效资源包。 */
    public boolean hasResourceBundleRecord(String id){checkId(id);return mapper.findResourceBundle(id)!=null;}
    /** 读取必需资源包，维持原NOT_FOUND语义。 */
    public RecordDocument getResourceBundle(String id){return findResourceBundle(id).orElseThrow(()->new ApiException(404,"NOT_FOUND","记录不存在或已删除"));}

    /**
     * 有效成员与历史关联分开读取，不因清理而改写资源包快照。
     */
    public List<String> activeBundleResourceIds(String bundleId) {
        checkId(bundleId);
        return mapper.activeBundleResourceIds(bundleId);
    }

    /**
     * 批量快照只在本次业务事务内使用；空列表不查询数据库。
     */
    public List<BundleAuditResourceRow> auditBundleResources(List<String> bundleIds) {
        bundleIds.forEach(this::checkId);
        return bundleIds.isEmpty() ? List.of() : mapper.auditBundleResources(bundleIds);
    }

    public List<Map<String, Object>> auditBundleAudiences(List<String> bundleIds) {
        bundleIds.forEach(this::checkId);
        return bundleIds.isEmpty() ? List.of() : mapper.auditBundleAudiences(bundleIds);
    }

    /**
     * 已清理成员只提供包维护页面需要的安全元数据。
     */
    public List<Map<String, Object>> cleanedBundleResources(String bundleId) {
        checkId(bundleId);
        return mapper.cleanedBundleResources(bundleId);
    }

    public boolean hasBundleMenus(String bundleId) {
        checkId(bundleId);
        return mapper.hasBundleMenus(bundleId);
    }
    /** 查询有效资源包，业务筛选使用同域专用SQL查询。 */
    public List<RecordDocument> listResourceBundles(){return mapper.listResourceBundles().stream().map(this::document).toList();}
    /** 创建资源包；参数保持既有聚合接口契约。 */
    public RecordDocument createResourceBundle(String id,String ownerId,String resourceId,Map<String,Object> data){return writeResourceBundle(id,ownerId,resourceId,data,true,null);}
    /** 保存资源包并在同一短事务内同步多值关系。 */
    public RecordDocument saveResourceBundle(String id,String ownerId,String resourceId,Map<String,Object> data){return writeResourceBundle(id,ownerId,resourceId,data,false,null);}
    /** 逻辑删除资源包，不删除历史关系与其他授权来源。 */
    public void deleteResourceBundle(String id){checkId(id);p.locked("resource-bundle:"+id,()->{mapper.deleteResourceBundle(id);return null;});}
    private RecordDocument writeResourceBundle(String id,String ownerId,String resourceId,Map<String,Object> data,boolean create,LegacyRecord source){
        checkId(id);
        return p.locked("resource-bundle:"+id,()->{
            ResourceBundleRow old=mapper.findResourceBundle(id);
            if(old!=null&&create)throw new ApiException(409,source==null?"CONFLICT":"MIGRATION_TARGET_EXISTS","记录已存在，迁移须按账本核对后跳过");
            if(old!=null&&source==null&&!"VALID".equals(old.statusCd))throw new ApiException(409,"DELETED_RECORD","已删除记录不可隐式恢复");
            ResourceBundleRow row=new ResourceBundleRow();row.id=id;
            if(source!=null)p.initialize(row,source);else if(old==null)p.initialize(row);else p.updated(row,old);
            row.name=Values.text(data,"name");
            row.description=Values.text(data,"description");
            row.createdBy=Values.text(data,"createdBy",ownerId);
            row.businessUpdatedAt=p.timestamp(Values.text(data,"updatedAt"));
            if(source!=null)metadata(source,row.createdBy,row.id);
            if(old==null)mapper.insertResourceBundle(row);else{if(source!=null)throw new ApiException(409,"MIGRATION_TARGET_EXISTS","迁移目标已存在，需由迁移账本核对源摘要后跳过");p.changed(mapper.updateResourceBundle(row,old.version));}
            mapper.clearBundleItems(id,row.updatedAt);int ordinalBundleItem=0;
            for(String value:new LinkedHashSet<>(Values.strings(data,"resourceIds"))){BundleItemRow relation=new BundleItemRow();relation.bundleId=id;relation.resourceId=value;relation.ordinal=ordinalBundleItem++;relation.snapshotMember=true;relation.version=source==null?1:source.version();relation.statusCd=row.statusCd;relation.createdAt=source==null?row.updatedAt:row.createdAt;relation.updatedAt=row.updatedAt;if(mapper.restoreBundleItem(relation)==0)mapper.insertBundleItem(relation);}
            return document(row);
        });
    }
    private RecordDocument document(ResourceBundleRow row){
        Map<String,Object> data=new LinkedHashMap<>();
        data.put("id",row.id);
        data.put("name",row.name);
        data.put("description",row.description);
        data.put("createdBy",row.createdBy);
        data.put("updatedAt",p.instant(row.businessUpdatedAt));
        // 仅墓碑装配读取最后一次成员快照；在线根实体与权限查询仍只接受VALID。
        data.put("resourceIds",("DELETED".equals(row.statusCd)?mapper.listBundleSnapshotItems(row.id):mapper.listBundleItems(row.id)).stream().map(value->value.resourceId).toList());
        return p.document("resource-bundle",row,row.createdBy,row.id,data);
    }
    /** 读取有效资源包授权；不存在或墓碑返回空。 */
    public Optional<RecordDocument> findBundleGrant(String id){checkId(id);BundleGrantRow row=mapper.findBundleGrant(id);return row==null||!"VALID".equals(row.statusCd)?Optional.empty():Optional.of(document(row));}
    /** 读取必需资源包授权，维持原NOT_FOUND语义。 */
    public RecordDocument getBundleGrant(String id){return findBundleGrant(id).orElseThrow(()->new ApiException(404,"NOT_FOUND","记录不存在或已删除"));}
    /** 查询有效资源包授权，业务筛选使用同域专用SQL查询。 */
    public List<RecordDocument> listBundleGrants(){return mapper.listBundleGrants().stream().map(this::document).toList();}
    /** 创建资源包授权；参数保持既有聚合接口契约。 */
    public RecordDocument createBundleGrant(String id,String ownerId,String resourceId,Map<String,Object> data){return writeBundleGrant(id,ownerId,resourceId,data,true,null);}
    /** 保存资源包授权并在同一短事务内同步多值关系。 */
    public RecordDocument saveBundleGrant(String id,String ownerId,String resourceId,Map<String,Object> data){return writeBundleGrant(id,ownerId,resourceId,data,false,null);}
    /** 逻辑删除资源包授权，不删除历史关系与其他授权来源。 */
    public void deleteBundleGrant(String id){checkId(id);p.locked("resource-bundle-grant:"+id,()->{mapper.deleteBundleGrant(id);return null;});}
    private RecordDocument writeBundleGrant(String id,String ownerId,String resourceId,Map<String,Object> data,boolean create,LegacyRecord source){
        checkId(id);
        return p.locked("resource-bundle-grant:"+id,()->{
            BundleGrantRow old=mapper.findBundleGrant(id);
            if(old!=null&&create)throw new ApiException(409,source==null?"CONFLICT":"MIGRATION_TARGET_EXISTS","记录已存在，迁移须按账本核对后跳过");
            if(old!=null&&source==null&&!"VALID".equals(old.statusCd))throw new ApiException(409,"DELETED_RECORD","已删除记录不可隐式恢复");
            BundleGrantRow row=new BundleGrantRow();row.id=id;
            if(source!=null)p.initialize(row,source);else if(old==null)p.initialize(row);else p.updated(row,old);
            row.bundleId=Values.text(data,"bundleId",resourceId);
            row.subjectType=Values.text(data,"subjectType");
            row.subjectUserId="USER".equals(row.subjectType)?Values.text(data,"subjectId"):null;
            row.subjectOrgId="ORG".equals(row.subjectType)?Values.text(data,"subjectId"):null;
            row.orgScope=Values.text(data,"orgScope","SELF");
            row.grantedBy=Values.text(data,"grantedBy",ownerId);
            row.grantedAt=p.timestamp(Values.text(data,"createdAt"));
            if(source!=null)metadata(source,row.grantedBy,row.bundleId);
            if(old==null)mapper.insertBundleGrant(row);else{if(source!=null)throw new ApiException(409,"MIGRATION_TARGET_EXISTS","迁移目标已存在，需由迁移账本核对源摘要后跳过");p.changed(mapper.updateBundleGrant(row,old.version));}
            mapper.clearBundleGrantActions(id,row.updatedAt);int ordinalBundleGrantAction=0;
            for(String value:new LinkedHashSet<>(Values.strings(data,"actions"))){BundleGrantActionRow relation=new BundleGrantActionRow();relation.grantId=id;relation.actionCode=value;relation.ordinal=ordinalBundleGrantAction++;relation.snapshotMember=true;relation.version=source==null?1:source.version();relation.statusCd=row.statusCd;relation.createdAt=source==null?row.updatedAt:row.createdAt;relation.updatedAt=row.updatedAt;if(mapper.restoreBundleGrantAction(relation)==0)mapper.insertBundleGrantAction(relation);}
            return document(row);
        });
    }
    private RecordDocument document(BundleGrantRow row){
        Map<String,Object> data=new LinkedHashMap<>();
        data.put("id",row.id);
        data.put("bundleId",row.bundleId);
        data.put("subjectType",row.subjectType);
        data.put("subjectId","USER".equals(row.subjectType)?row.subjectUserId:row.subjectOrgId);
        data.put("orgScope",row.orgScope);
        data.put("grantedBy",row.grantedBy);
        data.put("createdAt",p.instant(row.grantedAt));
        // 墓碑只保留最后一次业务动作集合，不改变正常授权匹配的VALID条件。
        data.put("actions",("DELETED".equals(row.statusCd)?mapper.listBundleGrantSnapshotActions(row.id):mapper.listBundleGrantActions(row.id)).stream().map(value->value.actionCode).toList());
        return p.document("resource-bundle-grant",row,row.grantedBy,row.bundleId,data);
    }
    /** 读取有效资源收藏；不存在或墓碑返回空。 */
    public Optional<RecordDocument> findFavorite(String id){checkId(id);FavoriteRow row=mapper.findFavorite(id);return row==null||!"VALID".equals(row.statusCd)?Optional.empty():Optional.of(document(row));}
    /** 读取必需资源收藏，维持原NOT_FOUND语义。 */
    public RecordDocument getFavorite(String id){return findFavorite(id).orElseThrow(()->new ApiException(404,"NOT_FOUND","记录不存在或已删除"));}
    /** 查询有效资源收藏，业务筛选使用同域专用SQL查询。 */
    public List<RecordDocument> listFavorites(){return mapper.listFavorites().stream().map(this::document).toList();}
    /** 创建资源收藏；参数保持既有聚合接口契约。 */
    public RecordDocument createFavorite(String id,String ownerId,String resourceId,Map<String,Object> data){return writeFavorite(id,ownerId,resourceId,data,true,null);}
    /** 保存资源收藏并在同一短事务内同步多值关系。 */
    public RecordDocument saveFavorite(String id,String ownerId,String resourceId,Map<String,Object> data){return writeFavorite(id,ownerId,resourceId,data,false,null);}
    /** 逻辑删除资源收藏，不删除历史关系与其他授权来源。 */
    public void deleteFavorite(String id){checkId(id);p.locked("resource-favorite:"+id,()->{mapper.deleteFavorite(id);return null;});}
    private RecordDocument writeFavorite(String id,String ownerId,String resourceId,Map<String,Object> data,boolean create,LegacyRecord source){
        checkId(id);
        return p.locked("resource-favorite:"+id,()->{
            FavoriteRow old=mapper.findFavorite(id);
            if(old!=null&&create)throw new ApiException(409,source==null?"CONFLICT":"MIGRATION_TARGET_EXISTS","记录已存在，迁移须按账本核对后跳过");
            if(old!=null&&source==null&&!"VALID".equals(old.statusCd))throw new ApiException(409,"DELETED_RECORD","已删除记录不可隐式恢复");
            FavoriteRow row=new FavoriteRow();row.id=id;
            if(source!=null)p.initialize(row,source);else if(old==null)p.initialize(row);else p.updated(row,old);
            row.principalId=ownerId;
            row.resourceId=Values.text(data,"resourceId",resourceId);
            row.enabled=Values.bool(data,"enabled",false);
            if(source!=null)metadata(source,row.principalId,row.resourceId);
            if(old==null)mapper.insertFavorite(row);else{if(source!=null)throw new ApiException(409,"MIGRATION_TARGET_EXISTS","迁移目标已存在，需由迁移账本核对源摘要后跳过");p.changed(mapper.updateFavorite(row,old.version));}
            return document(row);
        });
    }
    private RecordDocument document(FavoriteRow row){
        Map<String,Object> data=new LinkedHashMap<>();
        data.put("resourceId",row.resourceId);
        data.put("enabled",row.enabled);
        return p.document("resource-favorite",row,row.principalId,row.resourceId,data);
    }
    /** 声明本领域支持的旧实体类别，仅供离线导入分流。 */
    @Override public Set<String> kinds(){return Set.of("resource-bundle","resource-bundle-grant","resource-favorite");}
    /** 显式导入各类实体，保留源ID、版本、时间、墓碑并展开关系。 */
    @Override public void importRecord(LegacyRecord source){
        switch(source.kind()){
            case "resource-bundle" -> {coverage(source,Set.of("id","name","description","createdBy","updatedAt","resourceIds"));writeResourceBundle(source.id(),source.ownerId(),source.resourceId(),source.data(),true,source);}
            case "resource-bundle-grant" -> {coverage(source,Set.of("id","bundleId","subjectType","subjectId","orgScope","grantedBy","createdAt","actions"));writeBundleGrant(source.id(),source.ownerId(),source.resourceId(),source.data(),true,source);}
            case "resource-favorite" -> {coverage(source,Set.of("resourceId","enabled"));writeFavorite(source.id(),source.ownerId(),source.resourceId(),source.data(),true,source);}
            default -> throw new ApiException(400,"MIGRATION_KIND_UNSUPPORTED","领域不支持该源类别");
        }
    }
    private void metadata(LegacyRecord source,String ownerId,String resourceId){if(!Objects.equals(source.ownerId(),ownerId)||!Objects.equals(source.resourceId(),resourceId))throw new ApiException(409,"MIGRATION_METADATA_UNMAPPED","源owner/resource与领域列不一致："+source.kind()+"/"+source.id());if(source.data().containsKey("id")&&!Objects.equals(source.id(),Values.text(source.data(),"id")))throw new ApiException(409,"MIGRATION_ID_CONFLICT","源聚合ID与记录ID不一致："+source.kind()+"/"+source.id());}
    private void coverage(LegacyRecord source,Set<String> keys){Set<String> unknown=new LinkedHashSet<>(source.data().keySet());unknown.removeAll(keys);if(!unknown.isEmpty())throw new ApiException(409,"MIGRATION_FIELD_UNMAPPED","未映射源字段："+source.kind()+"/"+source.id()+" "+unknown);}
    private void checkId(String id){if(id==null||id.isBlank()||id.length()>240)throw new ApiException(400,"VALIDATION_FAILED","存储标识无效");}
    private String nullable(String value){return value==null||value.isBlank()?null:value;}
    private String text(String value){return value==null?"":value;}
    /** 指定资源的直接授权列表；空ID用于原管理列表。 */
    /** 资源包的有效授权来源。 */
    public List<RecordDocument> bundleGrantsFor(String bundleId){return mapper.bundleGrantsFor(bundleId).stream().map(this::document).toList();}
    /** 当前主体收藏记录。 */
    public List<RecordDocument> favoritesFor(String principalId){return mapper.favoritesFor(principalId).stream().map(this::document).toList();}
    /** 当前列表按收藏ID批量读取启用状态，空列表不访问数据库。 */
    public Map<String,Boolean> favoritesByIds(List<String> ids){
        ids.forEach(this::checkId);if(ids.isEmpty())return Map.of();
        Map<String,Boolean> result=new HashMap<>();for(FavoriteRow row:mapper.favoritesByIds(ids))result.put(row.id,row.enabled);return result;
    }
    /** 当前请求内汇总直接授权与资源包授权，沿用SELF/SUBTREE及逻辑删除规则。 */
    public Map<String,Set<String>> grantedActionsForResources(String userId,List<String> orgIds,List<String> resourceIds){
        resourceIds.forEach(this::checkId);if(resourceIds.isEmpty())return Map.of();
        Map<String,Set<String>> result=new HashMap<>();for(ResourceActionRow row:mapper.grantedActionsForResources(userId,orgIds,resourceIds))result.computeIfAbsent(row.resourceId,id->new HashSet<>()).add(row.actionCode);return result;
    }
    /** Key有效性及当前包成员由SQL实时判定，不缓存跨请求权限。 */
    public Set<String> keyResourceIds(String keyId,List<String> resourceIds){resourceIds.forEach(this::checkId);return resourceIds.isEmpty()?Set.of():new HashSet<>(mapper.keyResourceIds(keyId,resourceIds));}
    /** 直接授权主体与动作全部在SQL筛选；action为空时返回来源。 */
    /** 按主体、动作与当前包成员查询有效来源。 */
    public List<Map<String,Object>> matchingBundleSources(String userId,List<String> orgIds,String resourceId,String action){
        Map<String,Map<String,Object>> sources=new LinkedHashMap<>();
        for(var row:mapper.matchingBundleActions(userId,orgIds,resourceId,action)){
            String key=Values.text(row,"type")+":"+Values.text(row,"id")+":"+Values.text(row,"bundleId");
            var source=sources.computeIfAbsent(key,k->{var d=new LinkedHashMap<>(row);d.remove("action");d.put("actions",new ArrayList<String>());return d;});
            @SuppressWarnings("unchecked") var actions=(List<String>)source.get("actions");actions.add(Values.text(row,"action"));
        }
        return List.copyOf(sources.values());
    }
    public List<Map<String,Object>> bundleAudiences(String bundleId){return mapper.bundleAudiences(bundleId,null);}
    public List<Map<String,Object>> resourceAudiences(String resourceId){return mapper.bundleAudiences(null,resourceId);}
    /** Key只获得有效包当前成员的USE，组织不产生授权。 */
    public List<String> keyBundleIdsForResource(String keyId,String resourceId){return mapper.keyBundleIdsForResource(keyId,resourceId);}
    /** 目录所需资源ID在SQL求并集，不在Java加载全量资源/授权。 */
    public List<String> accessibleResourceIds(com.shenzhenenergy.newplatform.identity.Actor actor,String action){String normalized="DELETE".equals(action)?"EDIT":action;if(!Set.of("USE","VIEW","EDIT","PUBLISH","ASSIGN").contains(normalized))return List.of();return mapper.accessibleResourceIds(actor.userId(),actor.orgIds(),normalized,actor.admin(),actor.apiKey()?actor.apiKeyId():"");}
    /** 保留SELF/SUBTREE既有组织语义。 */
    public boolean isDescendant(String orgId,String ancestorId){return mapper.isDescendant(orgId,ancestorId);}
    /** 只读取已确认有ASSIGN权限资源的直接授权，不加载全授权类再筛选。 */
    /** 资源包目录在SQL筛选全部有效成员与既有清理范围。 */
    public List<RecordDocument> manageableResourceBundles(com.shenzhenenergy.newplatform.identity.Actor actor,List<String> assignableResources){return mapper.manageableBundles(actor.userId(),actor.admin(),actor.capable("BUNDLE_MANAGE") || actor.capable("AUTHORIZATION_ASSIGN"),assignableResources).stream().map(this::document).toList();}
}
