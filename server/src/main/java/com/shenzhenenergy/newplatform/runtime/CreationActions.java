package com.shenzhenenergy.newplatform.runtime;

import com.shenzhenenergy.newplatform.assets.ResourceService;
import com.shenzhenenergy.newplatform.capabilities.CapabilityService;
import com.shenzhenenergy.newplatform.core.ApiException;
import com.shenzhenenergy.newplatform.core.PageRequest;
import com.shenzhenenergy.newplatform.core.PageResult;
import com.shenzhenenergy.newplatform.core.SecretService;
import com.shenzhenenergy.newplatform.identity.AccessService;
import com.shenzhenenergy.newplatform.identity.Actor;
import com.shenzhenenergy.newplatform.persistence.identity.IdentityData;
import com.shenzhenenergy.newplatform.persistence.runtime.CreationRows.StepRow;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

@Service
public final class CreationActions {
    private final CreationResourceActions resourceActions;
    private final CreationSkillActions skillActions;
    private final CreationKnowledgeActions knowledgeActions;
    private final CreationScheduleActions scheduleActions;
    private final ResourceService resources;
    private final AccessService access;
    private final CapabilityService capabilities;
    private final IdentityData identities;
    private final SecretService secrets;

    public CreationActions(CreationResourceActions resourceActions, CreationSkillActions skillActions,
            CreationKnowledgeActions knowledgeActions, CreationScheduleActions scheduleActions,
            ResourceService resources, AccessService access, CapabilityService capabilities,
            IdentityData identities, SecretService secrets) {
        this.resourceActions=resourceActions;this.skillActions=skillActions;this.knowledgeActions=knowledgeActions;
        this.scheduleActions=scheduleActions;this.resources=resources;this.access=access;this.capabilities=capabilities;
        this.identities=identities;this.secrets=secrets;
    }

    public CreationPlan normalize(Actor actor, CreationPlan plan, boolean userUpdate) {
        return normalize(actor,plan,userUpdate,Set.of());
    }
    public CreationPlan normalize(Actor actor, CreationPlan plan, boolean userUpdate, Set<String> succeeded) {
        if(actor.apiKey())throw new ApiException(403,"PERMISSION_DENIED","开放 Key 不支持对话创建");
        var missing=new ArrayList<String>();var steps=new ArrayList<CreationPlan.Step>();var earlier=new LinkedHashMap<String,CreationPlan.Step>();
        for(var step:plan.steps()) {
            if(succeeded.contains(step.stepKey())){steps.add(step);earlier.put(step.stepKey(),step);continue;}
            var payload=new LinkedHashMap<>(step.payload());resources.validateCreationSecrets(payload);
            validateReferences(payload,step.dependsOn());
            var nonReferences=new LinkedHashMap<>(payload);nonReferences.remove("explicitBindings");if(Set.of("IMPORT_SKILL","ATTACH_KNOWLEDGE").contains(step.operationKind()))nonReferences.remove("resourceId");
            if(CreationResourceActions.dataHasStepReference(nonReferences))throw invalid("步骤引用只能用于明确的资源绑定或本提案材料目标");
            if("CREATE_RESOURCE".equals(step.operationKind())) {
                boolean materials=plan.steps().stream().anyMatch(other->"ATTACH_KNOWLEDGE".equals(other.operationKind())&&("step:"+step.stepKey()).equals(other.payload().get("resourceId")));
                var inspected=resourceActions.inspect(actor,step,userUpdate,materials);payload=new LinkedHashMap<>(inspected.payload());missing.addAll(inspected.missing());
                if("SKILL".equals(step.resourceType())&&plan.steps().stream().noneMatch(other->"IMPORT_SKILL".equals(other.operationKind())&&("step:"+step.stepKey()).equals(other.payload().get("resourceId"))))missing.add(step.stepKey()+"：Skill 需要配套原生规则生成或原包导入步骤");
            } else if("SAVE_SCHEDULE".equals(step.operationKind())) {
                try {payload=new LinkedHashMap<>(scheduleActions.inspect(actor,payload));}
                catch(ApiException error){if(error.status()==403)throw error;missing.add(step.stepKey()+"："+error.getMessage());}
            } else {
                Set<String> allowed="IMPORT_SKILL".equals(step.operationKind())?Set.of("resourceId","fileId","skillMarkdown"):Set.of("resourceId","fileId","shareConfirmed");
                if(!allowed.containsAll(payload.keySet()))throw invalid("材料步骤含未声明字段");
                String reference=UsageService.text(payload,"resourceId");
                var target=reference.startsWith("step:")?earlier.get(reference.substring(5)):null;
                if(target==null||!"CREATE_RESOURCE".equals(target.operationKind())||!step.resourceType().equals(target.resourceType()))throw invalid("材料只能加入本提案前置创建的同类资源");
                if("IMPORT_SKILL".equals(step.operationKind())) {
                    if(UsageService.text(payload,"fileId").isBlank()==UsageService.text(payload,"skillMarkdown").isBlank())missing.add(step.stepKey()+"：Skill ZIP 与规则正文须二选一");
                } else {
                    if(!userUpdate)payload.put("shareConfirmed",false);
                    if(UsageService.text(payload,"fileId").isBlank())missing.add(step.stepKey()+"：知识材料文件");
                    if(!Boolean.TRUE.equals(payload.get("shareConfirmed")))missing.add(step.stepKey()+"：个人材料共享至知识库需要明确勾选确认");
                }
            }
            var normalized=new CreationPlan.Step(step.stepKey(),step.operationKind(),step.resourceType(),payload,step.dependsOn());steps.add(normalized);earlier.put(step.stepKey(),normalized);
        }
        if(steps.stream().noneMatch(step->plan.resourceType().equals(step.resourceType())&&Set.of("CREATE_RESOURCE","SAVE_SCHEDULE").contains(step.operationKind())))throw invalid("缺少主资源保存步骤");
        return new CreationPlan(plan.resourceType(),List.copyOf(steps),List.copyOf(missing),plan.sources());
    }

    private static void validateReferences(Object value,List<String> dependencies) {
        if(value instanceof String text&&text.startsWith("step:")&&!dependencies.contains(text.substring(5)))throw invalid("步骤引用必须显式列在前置依赖中");
        if(value instanceof Map<?,?> map)map.values().forEach(item->validateReferences(item,dependencies));
        else if(value instanceof List<?> list)list.forEach(item->validateReferences(item,dependencies));
    }
    public static Object resolve(Object value,Map<String,Map<String,Object>> receipts) {
        if(value instanceof String text&&text.startsWith("step:")) {
            var receipt=receipts.get(text.substring(5));if(receipt==null)throw invalid("前置步骤尚未成功");
            return UsageService.text(receipt,"targetId");
        }
        if(value instanceof Map<?,?> map){var result=new LinkedHashMap<String,Object>();map.forEach((key,item)->result.put(key.toString(),resolve(item,receipts)));return result;}
        if(value instanceof List<?> list)return list.stream().map(item->resolve(item,receipts)).toList();
        return value;
    }
    public Supplier<Map<String,Object>> prepare(Actor actor,CreationPlan.Step step,Map<String,Map<String,Object>> receipts) {
        if(!receipts.keySet().containsAll(step.dependsOn()))throw invalid("前置步骤未完成，不能保存父资源");
        var payload=AgentExecution.object(resolve(step.payload(),receipts));
        return switch(step.operationKind()) {
            case "CREATE_RESOURCE" -> ()->resourceActions.save(actor,step,payload);
            case "IMPORT_SKILL" -> {var prepared=skillActions.prepare(actor,payload);yield ()->skillActions.save(actor,prepared);}
            case "ATTACH_KNOWLEDGE" -> {var prepared=knowledgeActions.prepare(actor,payload);yield ()->knowledgeActions.save(actor,payload,prepared);}
            case "SAVE_SCHEDULE" -> ()->scheduleActions.save(actor,payload);
            default -> throw invalid("不支持的保存操作");
        };
    }
    public Object candidates(Actor actor,Map<String,Object> input) {
        String type=UsageService.text(input,"type"),query=UsageService.text(input,"query");int page=(int)UsageService.num(input,"page",1);
        if("JAVA_HANDLER".equals(type)){access.requireCapability(actor,"RESOURCE_CREATE");return capabilities.javaTools();}
        if("ORGANIZATION".equals(type)){access.requireCapability(actor,"RESOURCE_CREATE");return identities.listOrganizations().stream().filter(row->access.canManageSubject(actor,"ORG",row.id())).map(row->Map.of("id",row.id(),"name",UsageService.text(row.data(),"name"))).toList();}
        if("CREDENTIAL".equals(type)){if(!actor.admin())throw new ApiException(403,"PERMISSION_DENIED","凭证目录仅管理员可用");return secrets.names().stream().map(name->Map.of("credentialRef","DB:"+name)).toList();}
        if(!Set.of("MODEL","AGENT","WORKFLOW","TOOL","SCRIPT","SKILL","KNOWLEDGE","MCP").contains(type))throw invalid("未知候选类型");
        var request=new ResourceService.CatalogRequest(type,"USE",null,query,"PUBLISHED",null,null,null,null,null,null,null,null,null,null,null);
        var result=(PageResult<?>)resources.list(actor,request,new PageRequest(page,20));
        var items=result.items().stream().map(item->{var source=AgentExecution.object(item);var safe=new LinkedHashMap<String,Object>();for(String key:List.of("id","name","description","type","publishedVersion","actions","invocation","capabilities"))if(source.containsKey(key))safe.put(key,source.get(key));return safe;}).toList();
        return Map.of("items",items,"total",result.total(),"page",page,"pageSize",20,"totalPages",result.totalPages());
    }
    public Map<String,List<Map<String,Object>>> formOptions(Actor actor,CreationPlan plan){
        var result=new LinkedHashMap<String,List<Map<String,Object>>>();
        boolean needsChat = plan.steps().stream().anyMatch(step -> "AGENT".equals(step.resourceType()));
        boolean needsEmbedding = plan.steps().stream().anyMatch(step -> "KNOWLEDGE".equals(step.resourceType()));
        if (needsChat || needsEmbedding) {
            String capability = needsChat ? (needsEmbedding ? "CHAT,VISION,EMBEDDING" : "CHAT,VISION") : "EMBEDDING";
            result.put("models", formResources(actor, "MODEL", capability));
        }
        if(actor.capable("RESOURCE_CREATE")&&plan.steps().stream().anyMatch(step->"CREATE_RESOURCE".equals(step.operationKind())))result.put("organizations",entries(candidates(actor,Map.of("type","ORGANIZATION"))));
        if ("SCHEDULE".equals(plan.resourceType())) {
            var options = new ArrayList<>(formResources(actor, "AGENT", null));
            options.addAll(formResources(actor, "WORKFLOW", null));
            result.put("entries", options);
        }
        return result;
    }

    /**
     * 预览下拉由用户使用，按发布态和用途取完整选项，只传名称、ID 和模型能力。
     */
    private List<Map<String, Object>> formResources(Actor actor, String type, String capability) {
        var request = new ResourceService.CatalogRequest(type, "USE", null, null, "PUBLISHED",
                null, null, null, null, capability, null, null, null, null, null, null);
        return entries(resources.list(actor, request, null)).stream()
                .filter(item -> UsageService.strings(item.get("actions")).contains("USE"))
                .map(item -> Map.<String, Object>of("id", item.get("id"), "name", item.get("name"),
                        "capabilities", UsageService.strings(item.get("capabilities")))).toList();
    }

    private static List<Map<String,Object>> entries(Object value){return value instanceof List<?> list?list.stream().map(AgentExecution::object).toList():List.of();}
    public Map<String,Object> navigation(Actor actor,StepRow step) {
        if(!"SUCCEEDED".equals(step.stepStatus)||step.targetId==null||step.targetId.isBlank())return Map.of();
        if("SCHEDULE".equals(step.resourceType))return Map.of("path","/schedules?schedule="+step.targetId,"label","查看未启用计划");
        if(!access.can(actor,step.targetId,"VIEW")&&!access.can(actor,step.targetId,"EDIT"))return Map.of("notice","当前无配置查看权限，仅保留安全回执");
        String path=switch(step.resourceType){case "AGENT"->"/agents?resource="+step.targetId;case "KNOWLEDGE"->"/knowledge/"+step.targetId;default->"/resources/"+step.resourceType+"?resource="+step.targetId;};
        return Map.of("path",path,"label","查看草稿（尚未发布）");
    }
    public Map<String,Object> processing(Actor actor,StepRow step){if(step.documentId==null||step.documentId.isBlank())return Map.of();return knowledgeActions.status(actor,step.targetId,step.documentId);}
    private static ApiException invalid(String message){return new ApiException(422,"CREATION_PLAN_INVALID",message);}
}
