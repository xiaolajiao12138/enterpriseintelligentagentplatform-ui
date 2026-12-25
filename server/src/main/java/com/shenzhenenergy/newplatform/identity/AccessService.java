package com.shenzhenenergy.newplatform.identity;

import com.shenzhenenergy.newplatform.core.ApiException;
import com.shenzhenenergy.newplatform.core.RecordDocument;
import com.shenzhenenergy.newplatform.core.Values;
import com.shenzhenenergy.newplatform.persistence.access.AccessData;
import com.shenzhenenergy.newplatform.persistence.assets.AssetData;
import com.shenzhenenergy.newplatform.persistence.runtime.RuntimeData;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/** 组织/个人直接授权与运行依赖随用使用同一资源体系，当前权限每次重新核验。 */
@Service
public class AccessService {
    private final AccessData data;private final AssetData assets;private final RuntimeData runtime;private final IdentityService identities;
    private static final Set<String> ACTIONS=Set.of("USE","VIEW","EDIT","PUBLISH","ASSIGN");
    /** 目录回显动作顺序与原ResourceService逐项判断保持一致。 */
    private static final List<String> RESOURCE_ACTIONS=List.of("USE","VIEW","EDIT","PUBLISH","ASSIGN");
    /** 注入当前身份与授权记录。 */
    public AccessService(AccessData data,AssetData assets,RuntimeData runtime,IdentityService identities){this.data=data;this.assets=assets;this.runtime=runtime;this.identities=identities;}
    /** 不足权限明确拒绝，不把无权限数据当空数据。 */
    public void require(Actor actor,String resourceId,String action){if(!can(actor,resourceId,action))throw new ApiException(403,"PERMISSION_DENIED","没有资源「"+assets.findResource(resourceId).map(r->Values.text(r.data(),"name",resourceId)).orElse(resourceId)+"」的"+action+"权限");}
    /** 正向授权取并集；SELF仅匹配明确成员关系。 */
    public boolean can(Actor supplied,String resourceId,String action){
        Actor actor=identities.current(supplied);String normalized="DELETE".equals(action)?"EDIT":action;
        if(!ACTIONS.contains(normalized))return false;Optional<RecordDocument> found=assets.findResource(resourceId);if(found.isEmpty())return false;
        return can(actor, found.get(), action, normalized);
    }
    private boolean can(Actor actor, RecordDocument resource, String action, String normalized) {
        String resourceId = resource.id();
        if("USE".equals(normalized)&&"DISABLED".equals(Values.text(resource.data(),"status")))return false;
        // Key仅有绑定包当前有效成员的USE，不继承组织、创建者、个人或平台角色授权。
        if(actor.apiKey())return "USE".equals(normalized)&&Values.number(resource.data(),"publishedVersion",0)>0&&keyBundles(actor,resourceId).size()>0;
        if(actor.admin())return true;
        // 创建者拥有资源维护权，不据此读取其他人的会话和文件。
        if(actor.userId().equals(resource.ownerId()))return true;
        // 知识库的编辑授权不包含整库删除。
        if ("DELETE".equals(action) && "KNOWLEDGE".equals(Values.text(resource.data(), "type"))) return false;
        return !data.matchingBundleSources(actor.userId(),actor.orgIds(),resourceId,normalized).isEmpty();
    }
    /** 按已读取的有效资源批量求动作；身份和授权仅在本次请求内复用，不缓存撤权结果。 */
    public Map<String,List<String>> actionsForResources(Actor supplied,List<RecordDocument> resources){
        if(resources.isEmpty())return Map.of();Actor actor=identities.current(supplied);
        List<String> ids=resources.stream().map(RecordDocument::id).toList();
        Map<String,Set<String>> granted=actor.apiKey()||actor.admin()?Map.of():data.grantedActionsForResources(actor.userId(),actor.orgIds(),ids);
        Set<String> keyResources=actor.apiKey()?data.keyResourceIds(actor.apiKeyId(),ids):Set.of();
        Map<String,List<String>> result=new HashMap<>();
        for(RecordDocument resource:resources){
            List<String> actions=new ArrayList<>();
            for(String action:RESOURCE_ACTIONS){
                if("USE".equals(action)&&"DISABLED".equals(Values.text(resource.data(),"status")))continue;
                // Key只获得已发布且仍在绑定包中的USE，不能通过创建者或平台角色分支获得管理动作。
                if(actor.apiKey()){if("USE".equals(action)&&Values.number(resource.data(),"publishedVersion",0)>0&&keyResources.contains(resource.id()))actions.add(action);continue;}
                if(actor.admin()){actions.add(action);continue;}
                if(actor.userId().equals(resource.ownerId())||granted.getOrDefault(resource.id(),Set.of()).contains(action))actions.add(action);
            }
            result.put(resource.id(),List.copyOf(actions));
        }
        return result;
    }
    /** 展示每条有效权限来源，避免撤销单条后误显示全部撤销。 */
    public List<Map<String,Object>> sources(Actor supplied,String resourceId){
        Actor actor=identities.current(supplied);List<Map<String,Object>> result=new ArrayList<>();RecordDocument resource=assets.getResource(resourceId);
        if(actor.apiKey()){if(can(actor,resourceId,"USE"))for(String bundle:keyBundles(actor,resourceId))result.add(Map.of("type","API_KEY_BUNDLE","bundleId",bundle,"actions",List.of("USE")));return result;}
        List<String> effective=RESOURCE_ACTIONS.stream().filter(action->!"USE".equals(action)||!"DISABLED".equals(Values.text(resource.data(),"status"))).toList();
        if(actor.admin())result.add(Map.of("type","PLATFORM_ROLE","label","平台管理员","actions",effective));if(actor.userId().equals(resource.ownerId()))result.add(Map.of("type","CREATOR","label","资源创建者","actions",effective));
        for(var row:data.matchingBundleSources(actor.userId(),actor.orgIds(),resourceId,null)){
            var source=new LinkedHashMap<>(row);source.put("actions",Values.strings(row,"actions").stream().filter(action->!"USE".equals(action)||!"DISABLED".equals(Values.text(resource.data(),"status"))).toList());result.add(source);
        }
        return result;
    }
    /** 组织授权页按管理范围查看人员有效资源及来源，不暴露配置或个人内容。 */
    public Map<String,Object> subjectPermissions(Actor actor,String userId){
        requireCapability(actor,"AUTHORIZATION_ASSIGN");
        if(!canManageSubject(actor,"USER",userId))throw new ApiException(403,"PERMISSION_DENIED","人员不在管理组织范围："+userId);
        Actor target=identities.actor(userId);Set<String> ids=new LinkedHashSet<>();
        for(String action:RESOURCE_ACTIONS)ids.addAll(data.accessibleResourceIds(target,action));
        if(!actor.admin())ids.retainAll(data.accessibleResourceIds(actor,"ASSIGN"));
        List<RecordDocument> resources=ids.stream().map(assets::getResource).toList();Map<String,List<String>> actions=actionsForResources(target,resources);
        List<Map<String,Object>> result=resources.stream().map(r->Map.<String,Object>of("id",r.id(),"name",Values.text(r.data(),"name"),"actions",actions.get(r.id()),"sources",sources(target,r.id()))).toList();
        return Map.of("userId",userId,"resources",result,"limitedToManageableResources",!actor.admin());
    }
    /** 按原发布版本固定入口及递归依赖。 */
    public ExecutionScope scope(Actor actor,String runId,String resourceId){require(actor,resourceId,"USE");return build(actor,runId,resourceId,false);}
    /** 发布入口已校验PUBLISH。先比较不可变版本图，再校验新增依赖，失败时尚未写入新版本。 */
    public void validatePublicationGraph(Actor actor,String resourceId,Map<String,Object> candidate){
        RecordDocument current=assets.getResource(resourceId);
        Map<String,Map<String,Object>> next=new LinkedHashMap<>();Set<String> stack=new LinkedHashSet<>(Set.of(resourceId));
        Map<String,Object> versions=Values.object(candidate,"bindingVersions");
        for(String binding:Values.strings(candidate,"bindings"))collect(binding,resourceId,false,Values.number(versions,binding,0),next,stack,1);
        Set<String> previous=new HashSet<>();long previousVersion=Values.number(current.data(),"publishedVersion",0);
        if(previousVersion>0)collectPublishedIds(resourceId,previousVersion,previous);
        Set<String> added=new LinkedHashSet<>(next.keySet());added.removeAll(previous);
        List<Map<String,Object>> audiences=new ArrayList<>(data.resourceAudiences(resourceId).stream().filter(a->Set.of("USE","EDIT").contains(Values.text(a,"action")))
                .filter(a->!"USER".equals(Values.text(a,"subjectType"))||!current.ownerId().equals(Values.text(a,"subjectId"))).toList());
        // 协作者发布也会使创建者受益；私人免转授仅适用于本人发布本人资源。
        if(!actor.userId().equals(current.ownerId()))audiences.add(Map.of("subjectType","USER","subjectId",current.ownerId(),"action","USE","type","CREATOR"));
        // 新选择的直接入口需要USE；已有发布依赖沿用入口随用，不强求独立授权。
        for(String binding:Values.strings(candidate,"bindings"))if(audiences.isEmpty()&&(previousVersion<1||added.contains(binding)))require(actor,binding,"USE");
        if(!added.isEmpty()&&!audiences.isEmpty()){
            requireCapability(actor,"AUTHORIZATION_ASSIGN");
            for(var audience:audiences)if(!canManageSubject(actor,Values.text(audience,"subjectType"),Values.text(audience,"subjectId")))throw new ApiException(403,"SHARED_DEPENDENCY_SCOPE_DENIED","新增依赖将影响管理范围外的受众："+Values.text(audience,"subjectId"));
            for(String dependency:added){require(actor,dependency,"USE");require(actor,dependency,"ASSIGN");}
        }
    }

    /**
     * 包内已删除成员保留历史引用，但不参与直接分配、角色或Key的转授判断。
     */
    public void requireBundleTransfer(Actor actor, RecordDocument bundle, List<String> actions, String subjectType, String subjectId) {
        List<String> members = data.activeBundleResourceIds(bundle.id());
        requireBundleTransfer(actor, members, members.isEmpty() && data.hasBundleMenus(bundle.id()), actions, subjectType, subjectId);
    }

    /**
     * 同一事务的授权快照和转授校验复用同份直接成员与菜单。
     */
    public void requireBundleTransfer(Actor actor, List<String> members, boolean hasMenus, List<String> actions, String subjectType, String subjectId) {
        if (members.isEmpty()) {
            if (!hasMenus)
                throw new ApiException(409, "RESOURCE_BUNDLE_EMPTY", "资源包暂无有效内容");
            if (!actions.equals(List.of("USE")))
                throw new ApiException(400, "VALIDATION_FAILED", "纯菜单资源包仅支持USE菜单访问");
        }
        requireTransfer(actor, members, actions, subjectType, subjectId);
    }

    /**
     * 严格校验有效资源及其依赖；不把未知资源或损坏依赖当作已清理成员。
     */
    public void requireTransfer(Actor actor,List<String> resourceIds,List<String> actions,String subjectType,String subjectId){
        requireCapability(actor,"AUTHORIZATION_ASSIGN");
        if(!canManageSubject(actor,subjectType,subjectId))throw new ApiException(403,"PERMISSION_DENIED","目标不在管理组织范围："+subjectId);
        Map<String,Set<String>> required=new LinkedHashMap<>();
        for(String id:resourceIds){
            var direct=required.computeIfAbsent(id,key->new LinkedHashSet<>());direct.addAll(actions);direct.add("ASSIGN");
            var resource=assets.getResource(id);
            boolean privateTarget="USER".equals(subjectType)&&resource.ownerId().equals(subjectId);
            if(!privateTarget&&(actions.contains("USE")||actions.contains("EDIT"))&&Values.number(resource.data(),"publishedVersion",0)>0){
                var graph=build(actor,"transfer-"+id,id,false);
                for(String dependency:graph.resources().keySet())if(!dependency.equals(id))required.computeIfAbsent(dependency,key->new LinkedHashSet<>()).addAll(List.of("USE","ASSIGN"));
            }
        }
        for(var entry:required.entrySet())for(String action:entry.getValue())require(actor,entry.getKey(),action);
    }
    public void requireCapability(Actor actor,String capability){if(!actor.capable(capability))throw new ApiException(403,"PERMISSION_DENIED","缺少平台功能资格："+capability);}
    /** 维护者的真实调试使用草稿，仍不授予任意依赖执行权。 */
    public ExecutionScope diagnosticScope(Actor actor,String runId,String resourceId){require(actor,resourceId,"EDIT");var scope=build(actor,runId,resourceId,true);requireDraftDependencies(actor,resourceId,scope.resources().keySet());return scope;}
    /** 草稿运行的显式别名，便于调试接口使用。 */
    public ExecutionScope scopeDraft(Actor actor,String runId,String resourceId){return diagnosticScope(actor,runId,resourceId);}
    /** 仅本次服务器运行快照内的依赖可随用，且入口/账号撤权立即影响后续调用。 */
    public void requireUse(ExecutionScope scope,String targetId){
        requireUses(scope, java.util.Collections.singletonList(targetId));
    }

    /** 同一次调用校验多个目标，按资源和当前发布版本复用已读行。 */
    public void requireUses(ExecutionScope scope, List<String> targetIds) {
        if(scope==null||scope.resources()==null||!scope.resources().keySet().containsAll(targetIds))throw new ApiException(403,"DEPENDENCY_NOT_BOUND","能力不在本次发布依赖中");
        Actor current=identities.current(scope.actor());String entryId=scope.entryResourceId();
        Map<String,Object> entry=scope.resources().get(entryId);if(entry==null)throw new ApiException(403,"INVALID_EXECUTION_SCOPE","入口不在执行上下文中");
        boolean diagnostic=Values.bool(entry,"_diagnostic",false);
        // 持久Run的后续能力调用继续检查执行范围，直接工具HTTP则由其独立目录范围控制。
        if(current.apiKey()&&runtime.findRun(scope.runId()).isPresent())identities.requireApiKeyEndpoint(current,"POST","/api/sessions/_/runs");
        var resources = new HashMap<String, Optional<RecordDocument>>();
        var published = new HashMap<String, Map<String, Object>>();
        var entryRow = resources.computeIfAbsent(entryId, assets::findResource);
        String action = diagnostic ? "EDIT" : "USE";
        if (entryRow.isEmpty() || !can(current, entryRow.get(), action, action)) {
            String name = entryRow.map(row -> Values.text(row.data(), "name", entryId)).orElse(entryId);
            throw new ApiException(403, "PERMISSION_DENIED", "没有资源「" + name + "」的" + action + "权限");
        }
        for (String targetId : targetIds) {
            RecordDocument target = resources.computeIfAbsent(targetId, assets::findResource)
                    .orElseThrow(() -> new ApiException(404, "NOT_FOUND", "记录不存在或已删除"));
            if (!liveReachable(entryId, targetId, diagnostic, new HashSet<>(), 0, resources, published)) {
                throw new ApiException(403, "DEPENDENCY_REVOKED", "当前入口已撤销该依赖绑定");
            }
            if ("DISABLED".equals(Values.text(target.data(),"status"))) {
                throw new ApiException(403, "RESOURCE_DISABLED", "资源已停用");
            }
            if (!diagnostic && Values.number(target.data(),"publishedVersion",0)<1) {
                throw new ApiException(409, "RESOURCE_NOT_PUBLISHED", "资源尚未发布");
            }
        }
        if (diagnostic) requireDraftDependencies(current, entryId, targetIds);
    }
    /** 保留冻结内容版本，仅刷新真实用户组织与角色以注入下游数据权限。 */
    public ExecutionScope currentScope(ExecutionScope scope) {
        return new ExecutionScope(identities.current(scope.actor()), scope.runId(), scope.entryResourceId(),
                scope.resources(), scope.knowledgeAuthorization(), scope.projectKnowledgeResourceId(), scope.thinkingEnabled());
    }
    /** 会话/个人文件必须属于当前用户，管理员角色不绕过正文访问。 */
    public void requireOwner(Actor actor,String ownerId){Actor current=identities.current(actor);if(!current.userId().equals(ownerId))throw new ApiException(403,"PERMISSION_DENIED","无权读取其他用户的个人内容");}

    /**
     * 显式选择组织只能使用当前身份的有效本级和后代；空归属不放行。
     */
    public void requireOrganizationScope(Actor actor, String orgId) {
        if (!canManageSubject(actor, "ORG", orgId))
            throw new ApiException(403, "PERMISSION_DENIED", "组织不在当前组织范围：" + orgId);
    }
    /** 授权人员范围限其明确管理组织子树，管理员不受此组织限制。 */
    public boolean canManageSubject(Actor actor,String subjectType,String subjectId){if(actor.admin())return true;if("USER".equals(subjectType)){if(actor.userId().equals(subjectId))return true;return identities.subjectOrganizations(subjectId).stream().anyMatch(org->actor.orgIds().stream().anyMatch(root->descendant(org,root)));}return actor.orgIds().stream().anyMatch(root->descendant(subjectId,root));}
    /** 撤权只读取目标当前组织归属，允许清理停用人员授权，但不产生可登录或可执行身份。 */
    public boolean canRevokeSubject(Actor actor,String subjectType,String subjectId){return canManageSubject(actor,subjectType,subjectId);}
    /** 从当前身份求资源目录SQL条件，包含各独立授权来源并集。 */
    public List<String> accessibleResourceIds(Actor supplied,String action){return data.accessibleResourceIds(identities.current(supplied),action);}
    private ExecutionScope build(Actor actor,String runId,String resourceId,boolean draft){Map<String,Map<String,Object>> resources=new LinkedHashMap<>();collect(resourceId,resourceId,draft,null,resources,new LinkedHashSet<>(),0);return new ExecutionScope(actor,runId,resourceId,Collections.unmodifiableMap(resources));}
    /** 草稿依赖可沿根发布路径或当前有USE的绑定入口随用，其余能力由调试者独立持有USE。 */
    private void requireDraftDependencies(Actor actor,String entry,Collection<String> dependencies){
        var resource=assets.getResource(entry);Set<String> published=new HashSet<>();long version=Values.number(resource.data(),"publishedVersion",0);
        if(version>0)collectPublishedIds(entry,version,published);
        List<String> usableBindings=Values.strings(resource.data(),"bindings").stream().filter(id->can(actor,id,"USE")).toList();
        for(String dependency:dependencies)if(!entry.equals(dependency)&&(!published.contains(dependency)||!liveReachable(entry,dependency,false,new HashSet<>(),0))&&usableBindings.stream().noneMatch(id->liveReachable(id,dependency,false,new HashSet<>(),0)))require(actor,dependency,"USE");
    }
    /** 不可变发布快照只提供历史依赖集合，不据当前资源启停或删除状态过滤。 */
    private void collectPublishedIds(String id,long version,Set<String> result){
        if(!result.add(id))return;Map<String,Object> snapshot=assets.getResourceVersion(id+":"+version).data();Map<String,Object> versions=Values.object(snapshot,"bindingVersions");
        for(String dependency:Values.strings(snapshot,"bindings"))collectPublishedIds(dependency,Values.number(versions,dependency,0),result);
    }
    private void collect(String id,String entry,boolean draft,Long pinnedVersion,Map<String,Map<String,Object>> result,Set<String> stack,int depth){
        if (depth > 16) throw new ApiException(400, "DEPENDENCY_DEPTH_EXCEEDED", "资源依赖层级过深");
        if (stack.contains(id)) throw new ApiException(400, "DEPENDENCY_CYCLE", "资源依赖包含循环");
        if (result.containsKey(id)) {
            long requested = pinnedVersion == null ? Values.number(assets.getResource(id).data(), "publishedVersion", 0) : pinnedVersion;
            if (Values.number(result.get(id), "publishedVersion", 0) != requested)
                throw new ApiException(409, "DEPENDENCY_VERSION_CONFLICT", "同一运行的依赖版本冲突，请统一依赖发布版本");
            return;
        }
        RecordDocument current = assets.findResource(id).orElseThrow(() -> id.equals(entry)
                ? new ApiException(404, "NOT_FOUND", "记录不存在或已删除")
                : new ApiException(409, "DEPENDENCY_UNAVAILABLE", "绑定依赖已删除或不存在：" + id));
        if ("DISABLED".equals(Values.text(current.data(), "status")))
            throw new ApiException(409, "RESOURCE_DISABLED", "绑定资源已停用");
        Map<String, Object> data;
        if(draft&&id.equals(entry)){data=new LinkedHashMap<>(current.data());data.put("_diagnostic",true);}else{long version=pinnedVersion==null?Values.number(current.data(),"publishedVersion",0):pinnedVersion;if(version<1)throw new ApiException(409,"RESOURCE_NOT_PUBLISHED","绑定资源尚未发布："+Values.text(current.data(),"name",id));data=new LinkedHashMap<>(assets.getResourceVersion(id+":"+version).data());}
        stack.add(id);Map<String,Object> versions=Values.object(data,"bindingVersions");for(String binding:Values.strings(data,"bindings")){Long pinned=versions.containsKey(binding)?Values.number(versions,binding,0):null;collect(binding,entry,draft,pinned,result,stack,depth+1);}stack.remove(id);result.put(id,Collections.unmodifiableMap(data));
    }
    private List<String> keyBundles(Actor actor,String resourceId){return data.keyBundleIdsForResource(actor.apiKeyId(),resourceId);}
    private boolean liveReachable(String id,String target,boolean draft,Set<String>visited,int depth) {
        return liveReachable(id, target, draft, visited, depth, new HashMap<>(), new HashMap<>());
    }
    private boolean liveReachable(String id, String target, boolean draft, Set<String> visited, int depth,
                                  Map<String, Optional<RecordDocument>> resources,
                                  Map<String, Map<String, Object>> published) {
        if (depth>16 || !visited.add(id)) return false;
        var row = resources.computeIfAbsent(id, assets::findResource);
        if (row.isEmpty() || "DISABLED".equals(Values.text(row.get().data(),"status"))) return false;
        if (id.equals(target)) return true;
        var data = row.get().data();
        if (!draft) {
            long version = Values.number(data,"publishedVersion",0);
            if (version<1) return false;
            data = published.computeIfAbsent(id+":"+version, key -> assets.getResourceVersion(key).data());
        }
        for (String child : Values.strings(data,"bindings")) {
            if (liveReachable(child, target, false, visited, depth+1, resources, published)) return true;
        }
        return false;
    }
    private boolean descendant(String org,String ancestor){return data.isDescendant(org,ancestor);}
}
