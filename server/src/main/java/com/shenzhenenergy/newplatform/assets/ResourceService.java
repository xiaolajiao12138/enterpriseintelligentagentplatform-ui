package com.shenzhenenergy.newplatform.assets;

import com.shenzhenenergy.newplatform.capabilities.AttachmentModelConnections;
import com.shenzhenenergy.newplatform.capabilities.CapabilityService;
import com.shenzhenenergy.newplatform.capabilities.HttpRequestDefinition;
import com.shenzhenenergy.newplatform.capabilities.JavaQueryTool;
import com.shenzhenenergy.newplatform.capabilities.ToolInputSchema;
import com.shenzhenenergy.newplatform.capabilities.WebSearchService;
import com.shenzhenenergy.newplatform.core.ApiException;
import com.shenzhenenergy.newplatform.core.PageRequest;
import com.shenzhenenergy.newplatform.core.PageResult;
import com.shenzhenenergy.newplatform.core.RecordDocument;
import com.shenzhenenergy.newplatform.core.Values;
import com.shenzhenenergy.newplatform.identity.AccessService;
import com.shenzhenenergy.newplatform.identity.Actor;
import com.shenzhenenergy.newplatform.knowledge.DocumentChunker;
import com.shenzhenenergy.newplatform.knowledge.InvestmentProjectAuthorizationClient;
import com.shenzhenenergy.newplatform.knowledge.KnowledgePolicy;
import com.shenzhenenergy.newplatform.knowledge.KnowledgeVectorSettings;
import com.shenzhenenergy.newplatform.knowledge.ProjectAuthorization;
import com.shenzhenenergy.newplatform.operations.OperationAudit;
import com.shenzhenenergy.newplatform.operations.OperationAuditService;
import com.shenzhenenergy.newplatform.persistence.access.AccessData;
import com.shenzhenenergy.newplatform.persistence.assets.AssetData;
import com.shenzhenenergy.newplatform.persistence.assets.ResourceCatalogFilter;
import com.shenzhenenergy.newplatform.persistence.assets.ResourceCatalogMapper;
import com.shenzhenenergy.newplatform.persistence.assets.ResourceListEntry;
import com.shenzhenenergy.newplatform.persistence.identity.IdentityData;
import com.shenzhenenergy.newplatform.runtime.WorkflowEngine;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;

/** 资源草稿、不可变发布版本和直接授权；发布依赖是运行时随用权限的唯一来源。 */
@Service
public class ResourceService {
    private static final Set<String> TYPES=Set.of("AGENT","KNOWLEDGE","TOOL","SCRIPT","SKILL","MCP","MODEL","WORKFLOW","GRAPH","HTTP_REQUEST");
    private static final List<String> ACTIONS=List.of("USE","VIEW","EDIT","PUBLISH","ASSIGN");
    private static final String ATTACHMENT_MODEL_DESCRIPTION = "由附件模型YAML配置维护，凭证不保存到资源";
    private static final String INTERNAL_POLICY_TYPE = KnowledgePolicy.INVESTMENT_PROJECT_V1.name();
    private final ResourceCatalogMapper catalog;
    private final AssetData store;
    private final AccessData accessData;
    private final IdentityData identities;
    private final AccessService access;
    private final WorkflowEngine workflow;
    private final OperationAuditService audit;
    private final AgentAvatarService avatars;
    private final Map<String,JavaQueryTool> javaTools;
    private InvestmentProjectAuthorizationClient projectAuthorization;

    /**
     * 使用资源、权限和身份领域Mapper投影、流程校验及操作审计。
     */
    public ResourceService(AssetData store, AccessData accessData, IdentityData identities, AccessService access, WorkflowEngine workflow, OperationAuditService audit, AgentAvatarService avatars, ResourceCatalogMapper catalog) {
        this(store, accessData, identities, access, workflow, audit, avatars, catalog, List.of());
    }
    /** 固定Java实现同时用于保存、发布和运行时参数契约校验。 */
    @Autowired
    public ResourceService(AssetData store, AccessData accessData, IdentityData identities, AccessService access, WorkflowEngine workflow, OperationAuditService audit, AgentAvatarService avatars, ResourceCatalogMapper catalog, List<JavaQueryTool> javaTools) {
        this.catalog = catalog;
        this.store = store;
        this.accessData = accessData;
        this.identities = identities;
        this.access = access;
        this.workflow = workflow;
        this.audit = audit;
        this.avatars = avatars;
        var registered = new LinkedHashMap<String, JavaQueryTool>();
        for (var tool : javaTools) registered.put(tool.handlerId(), tool);
        this.javaTools = Map.copyOf(registered);}

    @Autowired(required = false)
    void projectAuthorization(InvestmentProjectAuthorizationClient projectAuthorization) {
        this.projectAuthorization = projectAuthorization;
    }

    /** 列出有指定直接权限的资源；USE视图只包含目录元信息。 */
    public List<Map<String,Object>> list(Actor actor,String type,String action){
        String a=action==null||action.isBlank()?"USE":action;if(!ACTIONS.contains(a))throw invalid("未知权限动作");
        return listView(actor,store.listResourceEntries(type,access.accessibleResourceIds(actor,a)),"USE".equals(a));
    }

    /**
     * 服务端调用方可限制资源类型及排除工具子类型，分页和计数共用此范围。
     */
    public Object list(Actor actor, CatalogRequest request, PageRequest page, List<String> allowedTypes, String excludedToolKind) {
        String type=criterion(request.type());
        boolean unfiltered=request.actions()==null&&searchText(request.q())==null&&criterion(request.status())==null
                &&criterion(request.category())==null&&criterion(request.tag())==null&&criterion(request.provider())==null
                &&criterion(request.protocol())==null&&criterion(request.capability())==null&&criterion(request.agentRole())==null
                &&!Boolean.TRUE.equals(request.onlyMine())&&!Boolean.TRUE.equals(request.onlyFavorites())&&request.ids()==null
                &&request.excludeIds()==null&&criterion(request.retrievalMode())==null&&criterion(request.toolKind()) == null;
        if (page == null && unfiltered && !request.excludeInternal() && allowedTypes.isEmpty() && excludedToolKind == null)
            return list(actor, type, request.action());
        CatalogSelection selection = selectCatalog(actor, request, allowedTypes, excludedToolKind);
        ResourceCatalogFilter filter = selection.filter();
        long total=page==null?0:catalog.countResources(filter);
        List<String> ids=page!=null&&page.offset()>=total?List.of():catalog.resourceIds(filter,page==null?0:page.offset(),page==null?Integer.MAX_VALUE:page.pageSize());
        List<Map<String,Object>> items=listView(actor,store.listResourceEntries(type,ids),selection.useOnly());
        return page==null?items:PageResult.of(page,items,total);
    }

    /** 可选分页目录：先求原ACL动作并集，再按可见投影在SQL中筛选、计数和分页。 */
    public Object list(Actor actor,CatalogRequest request,PageRequest page){
        return list(actor, request, page, List.of(), null);
    }

    /** 联网搜索专页的分类和标签必须限制在同一工具子类型及可见版本内。 */
    public Map<String,List<String>> facets(Actor actor,String type,String action,String actions,String toolKind){
        return facets(actor, type, action, actions, toolKind, false);
    }

    /**
     * 返回当前主体可使用的、已发布固定知识策略资源；不返回策略协议或凭证。
     */
    public List<Map<String, Object>> knowledgePolicyOptions(Actor actor) {
        var request = new CatalogRequest("TOOL", "USE", null, null, "PUBLISHED", null, null, null, null, null, null, null, null, null, null, null, KnowledgePolicy.RESOURCE_KIND);
        return (List<Map<String, Object>>) list(actor, request, null);
    }
    /** 返回完整可见目录的筛选元数据；SQL只查询唯一值，不装配全部资源配置。 */
    public Map<String,List<String>> facets(Actor actor,String type,String action,String actions){
        return facets(actor,type,action,actions,null);
    }

    public Map<String, List<String>> facets(Actor actor, String type, String action, String actions, String toolKind, boolean excludeInternal) {
        var request = new CatalogRequest(type, action, actions, null, null, null, null, null, null, null, null, null, null, null, null, null, toolKind, excludeInternal);
        ResourceCatalogFilter filter = selectCatalog(actor, request, List.of(), null).filter();
        return Map.of("categories",catalog.categories(filter),"tags",catalog.tags(filter),"providers",catalog.providers(filter),"protocols",catalog.protocols(filter));
    }

    private CatalogSelection selectCatalog(Actor actor, CatalogRequest request, List<String> allowedTypes, String excludedToolKind){
        String requested=request.actions()==null||request.actions().isBlank()?request.action():request.actions();
        List<String> requestedActions=Arrays.stream((requested==null||requested.isBlank()?"USE":requested).split(","))
                .map(String::trim).filter(value->!value.isEmpty()).distinct().toList();
        if(requestedActions.isEmpty()||!ACTIONS.containsAll(requestedActions))throw invalid("未知权限动作");
        Map<String,List<String>> scope=new HashMap<>();Set<String> visible=new LinkedHashSet<>();
        for(String action:requestedActions)visible.addAll(scope.computeIfAbsent(action,key->access.accessibleResourceIds(actor,key)));
        boolean useOnly=requestedActions.equals(List.of("USE"));
        // 目录权限与配置权限相互独立；仅VIEW/EDIT可使SQL筛选使用草稿，防止从搜索侧窥探未发布内容。
        Set<String> configuration=new LinkedHashSet<>();
        if(!useOnly)for(String action:List.of("VIEW","EDIT"))configuration.addAll(scope.computeIfAbsent(action,key->access.accessibleResourceIds(actor,key)));
        configuration.retainAll(visible);
        String toolKind=criterion(request.toolKind());
        if (toolKind != null && !Set.of("WEB_SEARCH", "!WEB_SEARCH", "HTTP", "HTTP_REQUEST", "JAVA", "SCRIPT", KnowledgePolicy.RESOURCE_KIND).contains(toolKind))
            throw invalid("未知工具子类型");
        List<String> excludedIds = commaIds(request.excludeIds());
        String excludedPolicyType = null;
        if (request.excludeInternal()) {
            var excluded = new LinkedHashSet<>(List.of(AttachmentModelConnections.EMBEDDING_ID, AttachmentModelConnections.VISION_ID));
            if (excludedIds != null) excluded.addAll(excludedIds);
            excludedIds = List.copyOf(excluded);
            excludedPolicyType = INTERNAL_POLICY_TYPE;
        }
        ResourceCatalogFilter filter=new ResourceCatalogFilter(criterion(request.type()),searchText(request.q()),criterion(request.status()),criterion(request.category()),criterion(request.tag()),
                criterion(request.provider()),criterion(request.protocol()),criterion(request.capability()),criterion(request.agentRole()),
                criterion(request.retrievalMode()),Boolean.TRUE.equals(request.onlyMine()),Boolean.TRUE.equals(request.onlyFavorites()),actor.userId(),
                List.copyOf(visible), List.copyOf(configuration), commaIds(request.ids()), excludedIds, toolKind, allowedTypes,
                excludedToolKind, excludedPolicyType);
        return new CatalogSelection(filter,useOnly);
    }

    /** 详情按直接VIEW决定是否返回配置，不能凭浏览器agentId获得依赖权限。 */
    public Map<String, Object> get(Actor actor, String id) {
        return get(actor, id, false);
    }

    /** 请求内权限范围及展示方式，筛选与渲染使用同一投影边界。 */
    private record CatalogSelection(ResourceCatalogFilter filter,boolean useOnly) {
    }
    private List<String> commaIds(String value){return value==null?null:Arrays.stream(value.split(",")).map(String::trim).filter(id->!id.isEmpty()).distinct().toList();}
    private String criterion(String value){return value==null||value.isBlank()||"ALL".equals(value)?null:value;}
    private String searchText(String value){return value==null||value.isBlank()?null:value.trim();}
    /** 仅对SQL选出的目录页装配动作、作者和收藏，不加载页外资源定义。 */
    private List<Map<String,Object>> listView(Actor actor,List<ResourceListEntry> entries,boolean useOnly){
        if(entries.isEmpty())return List.of();
        List<RecordDocument> resources=entries.stream().map(ResourceListEntry::resource).toList();
        // 所有数据库读取先按本次资源集合完成，逐条渲染只使用请求内投影，避免每个动作重复装配整个资源。
        Map<String,List<String>> actions=access.actionsForResources(actor,resources);
        Map<String,String> authors=identities.userNamesByIds(resources.stream().map(RecordDocument::ownerId).filter(id->id!=null&&!id.isBlank()).distinct().toList());
        Map<String,Boolean> favorites=accessData.favoritesByIds(resources.stream().map(r->actor.userId()+":"+r.id()).toList());
        return entries.stream().map(entry->{RecordDocument r=entry.resource();String author=r.ownerId()==null||r.ownerId().isBlank()?"未登记":authors.getOrDefault(r.ownerId(),r.ownerId());return view(r,useOnly,actions.get(r.id()),entry.published(),author,favorites.getOrDefault(actor.userId()+":"+r.id(),false));}).toList();
    }

    public Map<String, Object> get(Actor actor, String id, boolean excludeInternal) {
        RecordDocument resource = store.getResource(id);
        if (excludeInternal) {
            var config = Values.object(resource.data(), "config");
            if (attachmentModel(id) || ("TOOL".equals(resource.data().get("type"))
                    && KnowledgePolicy.RESOURCE_KIND.equals(config.get("kind"))
                    && INTERNAL_POLICY_TYPE.equals(config.get("policyType"))))
                throw new ApiException(404, "NOT_FOUND", "指定资源不存在或当前身份无权访问");
        }
        if (ACTIONS.stream().noneMatch(action -> access.can(actor, id, action)))
            throw new ApiException(403, "PERMISSION_DENIED", "没有资源访问权限");
        return view(actor, resource);
    }

    /** HTTP目录筛选值，不包含任何由调用方指定的权限ID范围。 */
    public record CatalogRequest(String type,String action,String actions,String q,String status,String category,String tag,
            String provider,String protocol,String capability,Boolean onlyMine,Boolean onlyFavorites,String ids,String agentRole,
                                 String excludeIds, String retrievalMode, String toolKind, boolean excludeInternal) {
        public CatalogRequest(String type, String action, String actions, String q, String status, String category, String tag,
                              String provider, String protocol, String capability, Boolean onlyMine, Boolean onlyFavorites, String ids, String agentRole,
                              String excludeIds, String retrievalMode, String toolKind) {
            this(type, action, actions, q, status, category, tag, provider, protocol, capability, onlyMine, onlyFavorites, ids, agentRole, excludeIds, retrievalMode, toolKind, false);
        }
        /** 保留既有目录调用方的构造签名，未指定工具子类型时行为不变。 */
        public CatalogRequest(String type,String action,String actions,String q,String status,String category,String tag,
                String provider,String protocol,String capability,Boolean onlyMine,Boolean onlyFavorites,String ids,String agentRole,
                String excludeIds,String retrievalMode){this(type,action,actions,q,status,category,tag,provider,protocol,capability,onlyMine,onlyFavorites,ids,agentRole,excludeIds,retrievalMode,null);}
    }
    /** 创建草稿只接收可维护字段；发布状态与版本均由程序生成。 */
    public Map<String,Object> create(Actor actor,Map<String,Object> body){
        return create(actor, body, null);
    }

    /**
     * 附件同步可传入服务端为本轮取得的 GIMS 项目授权。
     */
    public Map<String, Object> create(Actor actor, Map<String, Object> body, ProjectAuthorization projectScope) {
        requireOrdinaryResource(Values.text(body, "id"));
        requireCreatePermission(actor, body);
        String id = Values.id();
        Map<String, Object> data = validated(actor, id, body, null, projectScope);
        data.put("id", id);
        data.put("status", "DRAFT");
        data.put("publishedVersion", 0);
        return avatars.withReference(actor, data, null, () -> store.locked("resource:" + id, () -> {
            var saved = store.createResource(id, actor.userId(), id, data);
            var result = view(actor, saved);
            audit.success(actor, "RESOURCE_CREATED", operation(actor, null, saved));
            return result;
        }));
    }

    public Map<String, Object> previewCreation(Actor actor, Map<String, Object> body) {
        requireCreatePermission(actor, body);
        return validated(actor, "creation-preview", body, null, null);
    }
    public void validateCreationSecrets(Map<String,Object> config){rejectSecrets(config);}
    /** 修改草稿不会覆盖既有发布快照；并发保存可使用recordVersion检测陈旧表单。 */
    public Map<String, Object> update(Actor actor, String id, Map<String, Object> body) {
        return update(actor, id, body, null);
    }

    public Map<String, Object> update(Actor actor, String id, Map<String, Object> body, ProjectAuthorization projectScope) {
        return store.locked("resource:" + id, () -> {
        requireOrdinaryResource(id);
        access.require(actor, id, "EDIT");
        RecordDocument old = store.getResource(id);
        requireKnowledgePolicyAdministrator(actor,old.data());
        if(body.containsKey("recordVersion")&&Values.number(body,"recordVersion",0)!=old.version())throw new ApiException(409,"VERSION_CONFLICT","资源已更新，请刷新后保存");
            var data = validated(actor, id, body, old.data(), projectScope);
        return avatars.withReference(actor, data, old.data(), () -> {
            var saved = store.saveResource(id, old.ownerId(), id, data);
            var result = view(actor, saved);
            audit.success(actor, "RESOURCE_UPDATED", operation(actor, old, saved));
            return result;
        });
    });}
    /** 固定所有依赖版本后发布；使用与分发权限及DAG校验在同一事务内完成。 */
    public Map<String,Object> publish(Actor actor,String id){return publish(actor,id,null);}
    /** 显式传入预期版本时只发布该次保存的草稿，避免多人编辑间隙发布其他人的修改。 */
    public Map<String, Object> publish(Actor actor, String id, Long expectedVersion) {
        return store.locked("resource:" + id, () -> {
            var events = new ArrayList<OperationAuditService.Event>(1);
            var saved = attachmentModel(id) ? restoreAttachmentModel(actor, id, expectedVersion, events)
                    : publishLocked(actor, id, expectedVersion, events);
            var result = view(actor, saved);
            audit.success(actor, events);
            return result;
        });
    }

    private RecordDocument publishLocked(Actor actor, String id, Long expectedVersion, List<OperationAuditService.Event> events) {
        access.require(actor, id, "PUBLISH");
        RecordDocument r = store.getResource(id);
        requireKnowledgePolicyAdministrator(actor, r.data());
        Map<String, Object> data = new LinkedHashMap<>(r.data());
        Map<String, Object> config = Values.object(data, "config");
        String type = Values.text(data,"type");
        if(expectedVersion!=null&&expectedVersion.longValue()!=r.version())throw new ApiException(409,"VERSION_CONFLICT","草稿已被更新，请刷新确认后再发布");
        if(type.equals("WORKFLOW"))workflow.validate(config);
        if(type.equals("AGENT")&&Values.text(config,"modelId").isBlank())throw invalid("Agent必须选择聊天模型");
        if(type.equals("MODEL")&&(Values.text(config,"baseUrl").isBlank()||Values.text(config,"model").isBlank()||Values.strings(config,"capabilities").isEmpty()))throw invalid("模型需要地址、模型名及能力类型");
        if(type.equals("SCRIPT"))ownedVersion(id,config,"scriptVersionId");
        if(type.equals("SKILL"))ownedVersion(id,config,"skillVersionId");
        if(type.equals("TOOL")&&!Values.bool(config,"readOnly",true))throw invalid("当前范围仅支持只读业务工具");
        if(type.equals("HTTP_REQUEST")){
            HttpRequestDefinition.requireSigningAuthority(actor,config);
            HttpRequestDefinition.validate(config);
        }
        if(type.equals("TOOL"))validateHttpRequestTool(config);
        if (type.equals("TOOL") && KnowledgePolicy.RESOURCE_KIND.equals(Values.text(config, "kind")))
            KnowledgePolicy.validateResource(config);
        if(type.equals("TOOL"))CapabilityService.validateOutputSchema(config);
        if(type.equals("TOOL"))ToolInputSchema.configured(config,Map.of());
        if(type.equals("SCRIPT"))ToolInputSchema.validateDefinition(Values.object(config,"argumentsSchema"));
        if(type.equals("TOOL")&&"WEB_SEARCH".equals(config.get("kind")))WebSearchService.validateConfig(config);
        if(type.equals("MCP")&&!Values.bool(config,"readOnly",false))throw invalid("MCP须明确配置readOnly=true");
        List<String> explicit=explicitBindings(data);List<String> bindings=bindings(type,config,explicit);data.put("explicitBindings",explicit);Map<String,Object> versions=new LinkedHashMap<>();
        for(String target:bindings){if(id.equals(target))throw invalid("资源不能依赖自己");var dependency=store.getResource(target);validateHttpRequestBinding(actor,type,config,target,dependency);long v=Values.number(dependency.data(),"publishedVersion",0);if(v<1)throw new ApiException(409,"RESOURCE_NOT_PUBLISHED","依赖尚未发布");versions.put(target,v);}
        if(type.equals("TOOL"))validateFixedInputSchema(config,versions);
        data.put("bindings",bindings);data.put("bindingVersions",versions);data.put("publishedVersion",Values.number(data,"publishedVersion",0)+1);data.put("publishedAt",Instant.now().toString());data.put("status","PUBLISHED");
        access.validatePublicationGraph(actor, id, data);
        store.saveResource(id, r.ownerId(), id, data);
        store.createResourceVersion(id + ":" + data.get("publishedVersion"), r.ownerId(), id, data);
        var saved = store.getResource(id);
        var dependencies = versions.entrySet().stream().map(binding -> {
            var dependency = store.getResourceVersion(binding.getKey() + ":" + binding.getValue());
            return new OperationAudit.Dependency(binding.getKey(), Values.text(dependency.data(), "type"),
                    Values.text(dependency.data(), "name"), ((Number) binding.getValue()).longValue());
        }).toList();
        events.add(new OperationAuditService.Event("RESOURCE_PUBLISHED",
                operation(actor, r, saved).withDependencies(dependencies)));
        return saved;
    }

    /**
     * 附件计划使用真实、可冻结的模型资源；凭证只由运行连接配置提供。
     */
    public String ensureAttachmentModel(Actor actor, String id, Map<String, Object> config) {
        if (!attachmentModel(id)) throw invalid("不是固定附件模型资源");
        if (!actor.admin())
            throw new ApiException(403, "ATTACHMENT_MODEL_ADMIN_ONLY", "附件模型只能由平台管理员初始化");
        rejectSecrets(config);
        Set<String> fields = Set.of("baseUrl", "model", "capabilities", "maxTokens");
        if (!fields.containsAll(config.keySet())) throw invalid("附件模型配置只能包含非秘密的模型协议字段");
        String capability = AttachmentModelConnections.EMBEDDING_ID.equals(id) ? "EMBEDDING" : "VISION";
        if (!Values.strings(config, "capabilities").equals(List.of(capability)))
            throw invalid("固定附件模型能力不匹配");
        Map<String, Object> modelConfig = new LinkedHashMap<>(config);
        // 类型化 MODEL 持久化将 maxTokens 读回 Long，比较前使用相同类型。
        if (modelConfig.get("maxTokens") instanceof Number maxTokens)
            modelConfig.put("maxTokens", maxTokens.longValue());
        return store.locked("resource:" + id, () -> {
            RecordDocument old = store.findResource(id).orElse(null);
            if (old != null) {
                if (!"MODEL".equals(Values.text(old.data(), "type")) || !ATTACHMENT_MODEL_DESCRIPTION.equals(old.data().get("description")))
                    throw new ApiException(409, "ATTACHMENT_MODEL_CONFLICT", "固定附件模型ID已被其他资源占用");
                if ("DISABLED".equals(Values.text(old.data(), "status")))
                    throw new ApiException(409, "RESOURCE_DISABLED", "附件模型资源已停用");
                access.require(actor, id, "USE");
                if ("PUBLISHED".equals(Values.text(old.data(), "status")) && Values.number(old.data(), "publishedVersion", 0) > 0
                        && Objects.equals(modelConfig, Values.object(old.data(), "config"))) return id;
            }
            Map<String, Object> body = Map.of("type", "MODEL", "name", "EMBEDDING".equals(capability) ? "附件自动化嵌入模型" : "附件自动化视觉模型",
                    "description", ATTACHMENT_MODEL_DESCRIPTION, "ownerOrgId", "", "config", modelConfig, "bindings", List.of());
            Map<String, Object> data = validated(actor, id, body, old == null ? null : old.data(), null);
            data.put("id", id);
            var events = new ArrayList<OperationAuditService.Event>(2);
            if (old == null) {
                data.put("status", "DRAFT");
                data.put("publishedVersion", 0);
                var saved = store.createResource(id, actor.userId(), id, data);
                events.add(new OperationAuditService.Event("RESOURCE_CREATED", operation(actor, null, saved)));
            } else {
                RecordDocument saved = store.saveResource(id, old.ownerId(), id, data);
                events.add(new OperationAuditService.Event("RESOURCE_UPDATED", operation(actor, old, saved)));
            }
            publishLocked(actor, id, null, events);
            audit.success(actor, events);
            return id;
        });
    }

    private boolean attachmentModel(String id) {
        return AttachmentModelConnections.EMBEDDING_ID.equals(id) || AttachmentModelConnections.VISION_ID.equals(id);
    }

    /**
     * 文件托管模型只允许显式恢复既有快照，不借发布接口修改配置或制造空版本。
     */
    private RecordDocument restoreAttachmentModel(Actor actor, String id, Long expectedVersion, List<OperationAuditService.Event> events) {
        if (!actor.admin()) throw new ApiException(403, "ATTACHMENT_MODEL_ADMIN_ONLY", "附件模型只能由平台管理员恢复");
        access.require(actor, id, "PUBLISH");
        RecordDocument resource = store.getResource(id);
        if (!"DISABLED".equals(Values.text(resource.data(), "status"))) requireOrdinaryResource(id);
        if (expectedVersion != null && expectedVersion.longValue() != resource.version())
            throw new ApiException(409, "VERSION_CONFLICT", "资源已更新，请刷新后恢复");
        long version = Values.number(resource.data(), "publishedVersion", 0);
        RecordDocument published = store.findResourceVersion(id + ":" + version).orElse(null);
        if (!"MODEL".equals(Values.text(resource.data(), "type")) || !ATTACHMENT_MODEL_DESCRIPTION.equals(resource.data().get("description"))
                || published == null || !sameDraft(resource.data(), published.data()))
            throw new ApiException(409, "ATTACHMENT_MODEL_CONFLICT", "附件模型与既有发布快照不一致，不能恢复");
        Map<String, Object> data = new LinkedHashMap<>(resource.data());
        data.put("status", "PUBLISHED");
        RecordDocument saved = store.saveResource(id, resource.ownerId(), id, data);
        events.add(new OperationAuditService.Event("RESOURCE_ENABLED", operation(actor, resource, saved)));
        return saved;
    }

    private void requireOrdinaryResource(String id) {
        if (attachmentModel(id))
            throw new ApiException(403, "ATTACHMENT_MODEL_MANAGED", "附件模型由服务端YAML维护，不能通过普通资源接口改写");
    }
    /** 停用立即影响后续能力调用，保留版本与审计。 */
    public Map<String, Object> disable(Actor actor, String id) {
        return store.locked("resource:" + id, () -> {
            if (attachmentModel(id) && !actor.admin()) throw new ApiException(403, "ATTACHMENT_MODEL_ADMIN_ONLY","附件模型只能由平台管理员停用");
            access.require(actor, id, "PUBLISH");
            var r = store.getResource(id);
            requireKnowledgePolicyAdministrator(actor, r.data());
            var d = new LinkedHashMap<>(r.data());
            d.put("status", "DISABLED");
            var saved = store.saveResource(id, r.ownerId(), id, d);
            var result = view(actor, saved);
            audit.success(actor, "RESOURCE_DISABLED", operation(actor, r, saved));
            return result;
        });
    }
    /** 逻辑删除资源；引用它的后续执行明确失败，不删除运行与审计。 */
    public void delete(Actor actor, String id) {
        store.locked("resource:" + id, () -> {
            requireOrdinaryResource(id);
            access.require(actor, id, "DELETE");
            var resource = store.getResource(id);
            requireKnowledgePolicyAdministrator(actor, resource.data());
            store.deleteResource(id);
            audit.success(actor, "RESOURCE_DELETED", OperationAudit.success(actor, OperationAudit.Target.resource(resource))
                    .withChanges(List.of(new OperationAudit.Change("status", Values.text(resource.data(), "status"), "DELETED")), List.of()));
            return null;
        });
    }
    /** 版本详情属于独立查看权限，USE不返回提示词和连接配置。 */
    public List<Map<String,Object>> versions(Actor actor,String id){access.require(actor,id,"VIEW");return store.listResourceVersions(id).stream().map(r->{
        // 仅补充历史版本的读取投影，不改写已发布快照，保证新旧版本以同一种绑定来源语义比较。
        Map<String,Object> snapshot=new LinkedHashMap<>(r.data());snapshot.put("explicitBindings",explicitBindings(r.data()));return snapshot;
    }).sorted(Comparator.comparingLong(d->-Values.number(d,"publishedVersion",0))).toList();}
    /** 历史页先沿用VIEW校验，再读取同条件count与数据库页；省略分页时保持旧数组。 */
    public Object versions(Actor actor,String id,PageRequest page){
        if(page==null)return versions(actor,id);
        access.require(actor,id,"VIEW");long total=store.countResourceVersions(id);
        List<Map<String,Object>> items=store.pageResourceVersions(id,page).stream().map(record->{
            Map<String,Object> snapshot=new LinkedHashMap<>(record.data());snapshot.put("explicitBindings",explicitBindings(record.data()));return snapshot;
        }).toList();
        return PageResult.of(page,items,total);
    }
    /** 收藏仅影响本人目录，不改变资源权限。 */
    public Map<String,Object> favorite(Actor actor,String id,boolean enabled){get(actor,id);String key=actor.userId()+":"+id;accessData.saveFavorite(key,actor.userId(),id,Map.of("resourceId",id,"enabled",enabled));return Map.of("resourceId",id,"favorite",enabled);}
    /** 返回当前身份直接权限与各条来源。 */
    public Map<String,Object> permissions(Actor actor,String id){get(actor,id);return Map.of("resourceId",id,"actions",actions(actor,id),"sources",access.sources(actor,id));}

    private Map<String,Object> view(Actor actor,RecordDocument r){return view(actor,r,false);}
    private Map<String,Object> view(Actor actor,RecordDocument r,boolean useOnly){
        List<String> actions=access.actionsForResources(actor,List.of(r)).get(r.id());
        long version=Values.number(r.data(),"publishedVersion",0);var published=store.findResourceVersion(r.id()+":"+version);
        String author=r.ownerId()==null||r.ownerId().isBlank()?"未登记":identities.findUser(r.ownerId()).map(u->Values.text(u.data(),"name",r.ownerId())).orElse(r.ownerId());
        boolean favorite=accessData.findFavorite(actor.userId()+":"+r.id()).map(v->Values.bool(v.data(),"enabled",false)).orElse(false);
        return view(r,useOnly,actions,published,author,favorite);
    }
    /** 列表与详情共享纯展示逻辑，批量入口传入已经核验的动作和版本，不再逐条查询数据库。 */
    private Map<String,Object> view(RecordDocument r,boolean useOnly,List<String> actions,Optional<RecordDocument> published,String author,boolean favorite){
        boolean limited=useOnly||(!actions.contains("VIEW")&&!actions.contains("EDIT"));long version=Values.number(r.data(),"publishedVersion",0);
        // 使用目录只读取已发布参数；草稿中的提示词、绑定与连接配置不会因目录请求而泄漏。
        Map<String,Object> source=limited?published.map(RecordDocument::data).orElse(r.data()):r.data();
        Map<String,Object> d=new LinkedHashMap<>(source);Map<String,Object> config=Values.object(source, "config");
        if ("TOOL".equals(d.get("type"))) {
            String kind = limited && published.isEmpty() ? "" : Values.text(config, "kind");
            d.put("toolKind", kind);
            if (KnowledgePolicy.RESOURCE_KIND.equals(kind)) d.put("policyType", Values.text(config, "policyType"));
        }
        if("AGENT".equals(d.get("type"))){
            d.put("agentRole",Values.text(config,"agentRole","MAIN"));
            // USE目录只指向发布头像，不能让目录可见权读到新上传的未发布草稿。
            d.put("avatarUrl",limited&&published.isEmpty()?"":AgentAvatarService.url(r.id(),config,limited?version:0,r.version()));
        }
        if("MODEL".equals(d.get("type"))){
            d.put("capabilities",Values.strings(config,"capabilities"));
            for(String key:List.of("provider","protocol","model","contextWindow","rerankProtocol","asrProtocol","ttsProtocol"))if(config.containsKey(key))d.put(key,config.get(key));
        }
        if(Set.of("AGENT","WORKFLOW").contains(Values.text(d,"type"))){
            Map<String,Object> publishedConfig=published.map(p->Values.object(p.data(),"config")).orElse(Map.of());
            d.put("invocation",Map.of("inputSchema",Values.object(publishedConfig,"inputSchema"),"publishedVersion",published.isPresent()?version:0));
        }
        if(limited){d.remove("config");d.remove("bindings");d.remove("explicitBindings");d.remove("bindingVersions");}
        else d.put("explicitBindings",explicitBindings(source));
        d.put("status",r.data().get("status"));d.put("actions",actions);d.put("ownerId",r.ownerId());
        d.put("authorName",author);
        d.put("recordVersion",r.version());d.put("createdAt",r.createdAt());d.put("updatedAt",r.updatedAt());
        d.put("favorite",favorite);
        d.put("hasUnpublishedChanges",version<1||published.map(p->!sameDraft(r.data(),p.data())).orElse(true));return d;
    }
    private boolean sameDraft(Map<String,Object>a,Map<String,Object>b){return List.of("name","description","ownerOrgId","category","tags","emoji","versionNotes","config","bindings").stream().allMatch(k->Objects.equals(a.get(k),b.get(k)))&&Objects.equals(explicitBindings(a),explicitBindings(b));}
    private List<String> actions(Actor actor,String id){return ACTIONS.stream().filter(a->access.can(actor,id,a)).toList();
    }

    private Map<String, Object> validated(Actor actor, String id, Map<String, Object> body, Map<String, Object> previous,
                                          ProjectAuthorization projectScope){
        Map<String,Object>d=previous==null?new LinkedHashMap<>():new LinkedHashMap<>(previous);
        for(String key:List.of("type","name","description","ownerOrgId","category","tags","emoji","versionNotes","config","bindings"))if(body.containsKey(key))d.put(key,body.get(key));
        String type=Values.text(d,"type");if(!TYPES.contains(type))throw invalid("资源类型无效");if(previous!=null&&!Objects.equals(previous.get("type"),type))throw invalid("资源类型创建后不能变更");
        String name=Values.text(d,"name").trim();if(name.isEmpty()||name.length()>160)throw invalid("资源名称需为1至160字");d.put("name",name);d.putIfAbsent("description","");
        // 目录元信息与内容一起形成发布快照，标签按用户输入去重且最多五个。
        for(String key:List.of("category","emoji","versionNotes"))d.put(key,Values.text(d,key).trim());
        List<String> tags=Values.strings(d,"tags").stream().map(String::trim).filter(tag->!tag.isBlank()).distinct().toList();if(tags.size()>5)throw invalid("最多设置5个标签");d.put("tags",tags);
        String org = Values.text(d, "ownerOrgId", actor.orgIds().isEmpty() ? "" : actor.orgIds().getFirst());
        if (!org.isBlank() && (body.containsKey("ownerOrgId") || previous == null || !org.equals(Values.text(previous, "ownerOrgId")))) {
            access.requireOrganizationScope(actor, org);
            identities.getOrganization(org);
        }
        d.put("ownerOrgId", org);
        Map<String, Object> config = Values.object(d, "config");
        if (type.equals("KNOWLEDGE") && previous != null) {
            Map<String, Object> oldConfig = Values.object(previous, "config");
            for (String key : List.of("policyType", "policyResourceId", "projectId")) {
                if (config.containsKey(key) && !Objects.equals(config.get(key), oldConfig.get(key)))
                    throw invalid("知识库创建后不能变更策略或项目归属");
                if (oldConfig.containsKey(key)) config.put(key, oldConfig.get(key));
                else config.remove(key);
            }
        }
        rejectSecrets(config);
        if(type.equals("HTTP_REQUEST")){
            HttpRequestDefinition.requireSigningAuthority(actor,config);
            HttpRequestDefinition.validateDraft(config);
        }
        if(type.equals("TOOL"))validateHttpRequestTool(config);
        if (type.equals("TOOL") && previous != null) {
            Map<String, Object> oldToolConfig = Values.object(previous, "config");
            if (KnowledgePolicy.RESOURCE_KIND.equals(Values.text(oldToolConfig, "kind"))
                    && (!KnowledgePolicy.RESOURCE_KIND.equals(Values.text(config, "kind"))
                    || !Objects.equals(Values.text(oldToolConfig, "policyType").trim(), Values.text(config, "policyType").trim())))
                throw invalid("知识策略资源类型和策略代码创建后不能变更");
        }
        if (type.equals("KNOWLEDGE")) {
            KnowledgePolicy.validate(config, previous == null);
            if (KnowledgePolicy.configured(config)) requireKnowledgePolicyResource(actor, config, projectScope);
            DocumentChunker.settings(config);
            KnowledgeVectorSettings.validate(config);
        }
        if (type.equals("TOOL") && KnowledgePolicy.RESOURCE_KIND.equals(Values.text(config, "kind"))) {
            if (!actor.admin()) throw invalid("知识策略资源只能由平台预置，不能由普通用户创建");
            KnowledgePolicy.validateResource(config);
        }
        if(type.equals("AGENT")){avatars.validateConfig(config);for(String key:List.of("inputSchema","outputSchema","promptVariables"))if(config.containsKey(key))Values.object(config,key);}
        if(type.equals("TOOL")&&config.containsKey("outputSchema"))Values.object(config,"outputSchema");
        if(type.equals("TOOL"))ToolInputSchema.configured(config,Map.of());
        if(type.equals("TOOL")&&"WEB_SEARCH".equals(config.get("kind")))WebSearchService.inputSchema(config);
        if(type.equals("SCRIPT"))ToolInputSchema.validateDefinition(Values.object(config,"argumentsSchema"));
        // 绑定表单仅维护明确选择项；省略绑定字段时仍根据本次配置重算自动依赖，避免旧模型/节点残留。
        List<String> explicit=body.containsKey("explicitBindings")?Values.strings(body,"explicitBindings"):body.containsKey("bindings")?Values.strings(body,"bindings"):previous==null?List.of():explicitBindings(previous);
        explicit=explicit.stream().filter(value->!value.isBlank()).distinct().toList();
        // 能力由智能体统一选择；兼容保留原有关系，不允许能力新增反向Agent绑定。
        if(Set.of("KNOWLEDGE","SKILL","TOOL","SCRIPT","MCP","GRAPH","MODEL","HTTP_REQUEST").contains(type)){
            Set<String> oldBindings=previous==null?Set.of():new HashSet<>(explicitBindings(previous));
            for(String target:explicit)if(!oldBindings.contains(target)&&"AGENT".equals(Values.text(store.getResource(target).data(),"type")))throw invalid("请从智能体配置中绑定能力，不支持从能力反向绑定智能体");
        }
        d.put("config", config);
        d.put("explicitBindings", explicit);
        List<String> targets = bindings(type, config, explicit);
        for (String target : targets) {
            if (id.equals(target)) throw invalid("资源不能依赖自己");
            var dependency=store.findResource(target).orElse(null);
            if (isKnowledgePolicyResource(dependency) && (!"KNOWLEDGE".equals(type) || !KnowledgePolicy.configured(config) || !target.equals(Values.text(config, "policyResourceId").trim())))
                throw invalid("知识策略资源只能通过知识库策略字段绑定");
            validateHttpRequestBinding(actor,type,config,target,dependency);
            if (previous == null || !Values.strings(previous, "bindings").contains(target))
                access.require(actor, target, "USE");
        }
        d.put("bindings",targets);
        if(type.equals("TOOL"))validateFixedInputSchema(config,Map.of());
        return d;
    }
    private void validateFixedInputSchema(Map<String,Object> config,Map<String,Object> publishedVersions) {
        if(ToolInputSchema.configured(config,Map.of()).isEmpty())return;
        String kind=Values.text(config,"kind");
        if("JAVA".equals(kind)) {
            var handler=javaTools.get(Values.text(config,"handlerId"));
            if(handler==null)throw invalid("请先选择已注册的Java能力，再配置参数说明");
            ToolInputSchema.documented(handler.inputSchema(),config);
        } else if("SCRIPT".equals(kind)) {
            String scriptId=Values.text(config,"scriptId");
            if(scriptId.isBlank())throw invalid("请先选择固定脚本，再配置参数说明");
            var script=store.getResource(scriptId);Object version=publishedVersions.get(scriptId);
            if(version==null)version=script.data().get("publishedVersion");
            if(version instanceof Number number&&number.longValue()>0)script=store.findResourceVersion(scriptId+":"+number.longValue()).orElseThrow(()->invalid("固定脚本发布版本不存在"));
            ToolInputSchema.documented(Values.object(Values.object(script.data(),"config"),"argumentsSchema"),config);
        }
    }
    private List<String> explicitBindings(Map<String,Object> data){
        if(data.containsKey("explicitBindings"))return Values.strings(data,"explicitBindings");
        // 历史记录未保存来源：仅将旧配置可确定推导的条目视为自动依赖，其余保留为显式绑定。
        // 若维护者明确要同时独立绑定该条目，可在新表单或API显式提交；后续不再依赖这一迁移推断。
        Set<String> inferred=new HashSet<>(bindings(Values.text(data,"type"),Values.object(data,"config"),List.of()));
        return Values.strings(data,"bindings").stream().filter(id->!inferred.contains(id)).distinct().toList();
    }

    private List<String> bindings(String type, Map<String, Object> config, List<String> explicit) {
        Set<String> ids = new LinkedHashSet<>(explicit);
        List<String> keys = switch (type) {
            case "AGENT" -> List.of("modelId");
            case "KNOWLEDGE" ->
                    List.of("embeddingModelId", "rerankModelId", "visionModelId", "ocrModelId", "policyResourceId");
            case "GRAPH" -> List.of("modelId", "extractionModelId", "knowledgeId");
            case "TOOL" -> switch (Values.text(config, "kind")) {
                case "SCRIPT" -> List.of("scriptId");
                case "HTTP_REQUEST" -> List.of("httpRequestId");
                default -> List.of();
            };
            default -> List.of();
        };
        for (String key : keys) add(ids, config, key);
        if (type.equals("MCP") && "STDIO".equals(Values.text(config, "transport"))) {
            String v = Values.text(config, "scriptVersionId");
            if (!v.isBlank()) ids.add(store.getScriptVersion(v).resourceId());
        }
        if (type.equals("WORKFLOW") && config.get("nodes") instanceof List<?> nodes) for (Object node : nodes)
            if (node instanceof Map<?, ?> m) {
                Map<String, Object> c = store.map(m.get("config"));
                for (String key : List.of("resourceId", "agentId", "modelId", "skillId", "toolId", "knowledgeId", "graphId"))
                    add(ids, c, key);
            }
        ids.remove("");
        return List.copyOf(ids);
    }

    /** 引用工具只声明能力身份；参数及输出契约随其冻结版本继承。 */
    private void validateHttpRequestTool(Map<String,Object> config) {
        if(!"HTTP_REQUEST".equals(Values.text(config,"kind")))return;
        if(Values.text(config,"httpRequestId").isBlank())throw invalid("请先选择已发布的HTTP请求能力");
        if(!Set.of("kind","httpRequestId","readOnly").containsAll(config.keySet()))
            throw invalid("HTTP请求工具仅配置能力引用，输入输出及请求配置由所选能力继承");
    }

    /** 独立HTTP请求只能通过引用工具进入发布依赖，保存和发布均刷新其直接USE。 */
    private void validateHttpRequestBinding(Actor actor,String type,Map<String,Object> config,String target,RecordDocument dependency) {
        boolean reference="TOOL".equals(type)&&"HTTP_REQUEST".equals(Values.text(config,"kind"))
                &&target.equals(Values.text(config,"httpRequestId"));
        if(dependency!=null&&"HTTP_REQUEST".equals(Values.text(dependency.data(),"type"))&&!reference)
            throw invalid("HTTP请求能力请通过引用工具绑定，不能作为通用能力直接绑定");
        if(!reference)return;
        access.require(actor,target,"USE");
        if(dependency==null||!"HTTP_REQUEST".equals(Values.text(dependency.data(),"type")))throw invalid("所选资源不是HTTP请求能力");
        long version=Values.number(dependency.data(),"publishedVersion",0);
        if(version<1||!"PUBLISHED".equals(Values.text(dependency.data(),"status")))
            throw new ApiException(409,"RESOURCE_NOT_PUBLISHED","HTTP请求能力尚未发布");
        var published=store.getResourceVersion(dependency.id()+":"+version);
        if(!"HTTP_REQUEST".equals(Values.text(published.data(),"type")))throw invalid("HTTP请求发布版本类型无效");
        HttpRequestDefinition.validate(Values.object(published.data(),"config"));
    }

    private boolean isKnowledgePolicyResource(RecordDocument resource) {
        if (resource == null || !"TOOL".equals(Values.text(resource.data(), "type"))) return false;
        return KnowledgePolicy.RESOURCE_KIND.equals(Values.text(Values.object(resource.data(), "config"), "kind"));
    }

    /**
     * 策略资源由平台固定代码维护；普通资源授权不能转化为策略协议维护权。
     */
    private void requireKnowledgePolicyAdministrator(Actor actor, Map<String, Object> data) {
        if ("TOOL".equals(Values.text(data, "type"))
                && KnowledgePolicy.RESOURCE_KIND.equals(Values.text(Values.object(data, "config"), "kind"))
                && !actor.admin())
            throw new ApiException(403, "POLICY_RESOURCE_ADMIN_ONLY", "知识策略资源只能由平台管理员维护");
    }

    /**
     * 策略选择必须指向当前存在且已发布的固定策略资源，并由当前主体拥有USE。
     */
    private void requireKnowledgePolicyResource(Actor actor, Map<String, Object> config, ProjectAuthorization projectScope) {
        KnowledgePolicy expected;
        try {
            expected = KnowledgePolicy.valueOf(Values.text(config, "policyType"));
        } catch (IllegalArgumentException error) {
            throw invalid("策略类型无效");
        }
        requireKnowledgePolicy(actor, Values.text(config, "policyResourceId").trim(), expected);
        if (expected == KnowledgePolicy.INVESTMENT_PROJECT_V1) {
            String projectId = Values.text(config, "projectId").trim();
            if (projectScope == null && projectAuthorization == null)
                throw new ApiException(503, "PROJECT_AUTH_NOT_CONFIGURED", "投资平台项目权限适配器不可用");
            var authorization = projectScope == null ? projectAuthorization.list(actor) : projectScope;
            if (!authorization.allows(projectId))
                throw new ApiException(403, "PROJECT_PERMISSION_DENIED", "当前用户没有该投资项目权限");
        }
    }

    /**
     * 校验并返回一个可作为知识库策略的资源；调用方可复用同一资源门禁。
     */
    public KnowledgePolicy requireKnowledgePolicy(Actor actor, String id, KnowledgePolicy expected) {
        access.require(actor, id, "USE");
        RecordDocument resource = store.getResource(id);
        if (!"TOOL".equals(Values.text(resource.data(), "type"))) throw invalid("策略资源类型无效");
        long version = Values.number(resource.data(), "publishedVersion", 0);
        if (version < 1 || !"PUBLISHED".equals(Values.text(resource.data(), "status")))
            throw new ApiException(409, "RESOURCE_NOT_PUBLISHED", "策略资源尚未发布");
        Map<String, Object> published = store.getResourceVersion(id + ":" + version).data();
        Map<String, Object> definition = Values.object(published, "config");
        if (!KnowledgePolicy.RESOURCE_KIND.equals(Values.text(definition, "kind")))
            throw invalid("绑定资源不是知识策略资源");
        KnowledgePolicy policy = KnowledgePolicy.validateResource(definition);
        if (expected != null && !policy.equals(expected)) throw invalid("策略资源与知识库策略不匹配");
        return policy;
    }
    private void add(Set<String>ids,Map<String,Object>c,String key){String value=Values.text(c,key);if(!value.isBlank())ids.add(value);}
    private void ownedVersion(String id,Map<String,Object>c,String field){String version=Values.text(c,field);if(version.isBlank())throw invalid("请先上传固定版本："+field);var fixed="scriptVersionId".equals(field)?store.getScriptVersion(version):store.getSkillVersion(version);if(!id.equals(fixed.resourceId()))throw invalid("版本不属于当前资源");}

    private void rejectSecrets(Object value) {
        if (value instanceof Map<?, ?> m) for (var e : m.entrySet()) {
            String key = e.getKey().toString().replace("_", "").toLowerCase(Locale.ROOT);
            if (Set.of("apikey", "vectorapikey", "password", "token", "secret", "authorization", "cookie").contains(key) && e.getValue() != null && !String.valueOf(e.getValue()).isBlank())
                throw invalid("敏感凭证请使用credentialRef引用");
            rejectSecrets(e.getValue());
        }
        else if (value instanceof Collection<?> c) c.forEach(this::rejectSecrets);
    }

    /**
     * 普通登录用户可自助创建普通知识库；其他资源和 API Key 仍需平台创建资格。
     */
    private void requireCreatePermission(Actor actor, Map<String, Object> body) {
        if ("KNOWLEDGE".equals(Values.text(body, "type")) && !actor.apiKey()) return;
        access.requireCapability(actor, "RESOURCE_CREATE");
    }

    private OperationAudit operation(Actor actor, RecordDocument previous, RecordDocument saved) {
        var before = previous == null ? Map.<String, Object>of() : previous.data();
        var after = saved.data();
        var changes = new ArrayList<OperationAudit.Change>();
        for (String field : List.of("name", "status", "ownerOrgId")) {
            String oldValue = previous == null ? null : Values.text(before, field);
            String newValue = Values.text(after, field);
            if (!Objects.equals(oldValue, newValue)) {
                changes.add(new OperationAudit.Change(field, oldValue, newValue));
                if ("ownerOrgId".equals(field))
                    changes.add(new OperationAudit.Change("ownerOrgName", organizationName(oldValue), organizationName(newValue)));
            }
        }
        var fields = new ArrayList<String>();
        if (previous != null) {
            for (String field : List.of("description", "category", "tags", "emoji", "versionNotes", "bindings", "explicitBindings")) {
                if (!Objects.equals(before.get(field), after.get(field))) fields.add(field);
            }
            // 类型化资源持久化只认可已建模的配置键。只保存一级字段名。
            var oldConfig = Values.object(before, "config");
            var newConfig = Values.object(after, "config");
            var keys = new TreeSet<>(oldConfig.keySet());
            keys.addAll(newConfig.keySet());
            for (String key : keys) {
                if (!Objects.equals(oldConfig.get(key), newConfig.get(key))) fields.add("config." + key);
            }
        }
        return OperationAudit.success(actor, OperationAudit.Target.resource(saved)).withChanges(changes, fields);
    }

    private String organizationName(String id) {
        if (id == null || id.isBlank()) return null;
        return identities.findOrganization(id).map(row -> Values.text(row.data(), "name")).orElse(null);
    }
    private ApiException invalid(String message){return new ApiException(400,"VALIDATION_FAILED",message);}
}
