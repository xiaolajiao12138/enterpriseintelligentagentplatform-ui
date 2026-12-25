package com.shenzhenenergy.newplatform.runtime;

import com.shenzhenenergy.newplatform.assets.ResourceService;
import com.shenzhenenergy.newplatform.capabilities.CapabilityService;
import com.shenzhenenergy.newplatform.capabilities.HttpRequestDefinition;
import com.shenzhenenergy.newplatform.core.ApiException;
import com.shenzhenenergy.newplatform.core.SecretService;
import com.shenzhenenergy.newplatform.identity.AccessService;
import com.shenzhenenergy.newplatform.identity.Actor;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

@Service
public final class CreationResourceActions {
    private static final Set<String> FIELDS=Set.of("type","name","description","ownerOrgId","config","explicitBindings","category","tags","emoji","versionNotes","emptyKnowledge","dependencyVersions");
    private final ResourceService resources;
    private final CapabilityService capabilities;
    private final AccessService access;
    private final SecretService secrets;
    public CreationResourceActions(ResourceService resources,CapabilityService capabilities,AccessService access,SecretService secrets){this.resources=resources;this.capabilities=capabilities;this.access=access;this.secrets=secrets;}
    public record Inspection(Map<String,Object> payload,List<String> missing){}

    public Inspection inspect(Actor actor,CreationPlan.Step step,boolean userUpdate,boolean hasMaterials) {
        // 普通知识库允许登录用户自助创建；其他资源及 API Key 仍走平台创建资格。
        if (!"KNOWLEDGE".equals(step.resourceType()) || actor.apiKey())
            access.requireCapability(actor, "RESOURCE_CREATE");
        var payload=new LinkedHashMap<>(step.payload());
        if(!FIELDS.containsAll(payload.keySet())||(payload.containsKey("type")&&!step.resourceType().equals(payload.get("type"))))throw invalid("资源提案含未授权字段");
        payload.remove("type");var config=new LinkedHashMap<>(AgentExecution.object(payload.get("config")));resources.validateCreationSecrets(payload);
        var missing=new ArrayList<String>();
        if(UsageService.text(payload,"name").isBlank())missing.add(step.stepKey()+"：名称");
        if(!payload.containsKey("ownerOrgId"))payload.put("ownerOrgId",actor.orgIds().isEmpty()?"":actor.orgIds().getFirst());
        if("AGENT".equals(step.resourceType())) {
            if(UsageService.text(config,"systemPrompt").isBlank())missing.add(step.stepKey()+"：用途与系统提示词");
            String model=UsageService.text(config,"modelId");
            if(model.isBlank())missing.add(step.stepKey()+"：真实可用聊天模型");else published(actor,model,"MODEL");
        } else if("TOOL".equals(step.resourceType())) {
            String kind=UsageService.text(config,"kind");
            if(!Set.of("HTTP","JAVA","SCRIPT","WEB_SEARCH").contains(kind))missing.add(step.stepKey()+"：合法工具类型");
            else {
                if("SCRIPT".equals(kind)) {String script=UsageService.text(config,"scriptId");if(script.isBlank())missing.add(step.stepKey()+"：真实已发布固定脚本");else published(actor,script,"SCRIPT");}
                try{capabilities.validateCreationConfig(config);}catch(ApiException error){if(error.status()==403)throw error;missing.add(step.stepKey()+"："+error.getMessage());}
            }
        } else if ("HTTP_REQUEST".equals(step.resourceType())) {
            HttpRequestDefinition.requireSigningAuthority(actor, config);
            HttpRequestDefinition.validate(config);
        } else if("KNOWLEDGE".equals(step.resourceType())) {
            if(!userUpdate)payload.put("emptyKnowledge",false);
            if(!hasMaterials&&!Boolean.TRUE.equals(payload.get("emptyKnowledge")))missing.add(step.stepKey()+"：请提供材料或明确勾选先建空库");
        }
        String credential=UsageService.text(config,"credentialRef");
        if(!credential.isBlank()&&(!credential.matches("DB:[A-Za-z0-9_.-]{1,120}")||!secrets.names().contains(credential.substring(3))))missing.add(step.stepKey()+"：凭证引用未配置，请通过既有安全入口补录");
        payload.put("config",config);
        if(missing.isEmpty()) {
            var body=new LinkedHashMap<>(payload);body.remove("emptyKnowledge");body.remove("dependencyVersions");body.put("type",step.resourceType());
            var explicit=UsageService.strings(payload.get("explicitBindings"));body.put("explicitBindings",explicit.stream().filter(id->!id.startsWith("step:")).toList());
            var normalized=resources.previewCreation(actor,body);
            for(String field:FIELDS)if(!Set.of("type","emptyKnowledge","explicitBindings","dependencyVersions").contains(field)&&normalized.containsKey(field))payload.put(field,normalized.get(field));
            payload.put("explicitBindings",explicit);var versions=new LinkedHashMap<String,Object>();
            for(String dependency:UsageService.strings(normalized.get("bindings")))versions.put(dependency,UsageService.num(resources.get(actor,dependency),"publishedVersion",0));
            payload.put("dependencyVersions",versions);
        }
        return new Inspection(payload,missing);
    }
    private void published(Actor actor,String id,String type) {
        if(id.isBlank())throw invalid("请选择真实已发布的"+type+"资源");
        access.require(actor,id,"USE");var resource=resources.get(actor,id);
        if(!type.equals(resource.get("type"))||UsageService.num(resource,"publishedVersion",0)<1||!"PUBLISHED".equals(resource.get("status")))throw new ApiException(409,"RESOURCE_NOT_PUBLISHED","依赖类型不符或尚未发布");
    }
    static boolean dataHasStepReference(Object value) {
        if(value instanceof String text)return text.startsWith("step:");
        if(value instanceof Map<?,?> object)return object.values().stream().anyMatch(CreationResourceActions::dataHasStepReference);
        return value instanceof List<?> list&&list.stream().anyMatch(CreationResourceActions::dataHasStepReference);
    }
    public Map<String,Object> save(Actor actor,CreationPlan.Step step,Map<String,Object> payload) {
        var checked=inspect(actor,new CreationPlan.Step(step.stepKey(),step.operationKind(),step.resourceType(),payload,step.dependsOn()),true,true);
        if(!checked.missing().isEmpty())throw invalid(String.join("；",checked.missing()));
        var expected=AgentExecution.object(payload.get("dependencyVersions"));var actualVersions=AgentExecution.object(checked.payload().get("dependencyVersions"));
        for(var entry:expected.entrySet())if(UsageService.num(actualVersions,entry.getKey(),-1)!=((Number)entry.getValue()).longValue())throw new ApiException(409,"RESOURCE_VERSION_CHANGED","依赖发布版本已变化，请重新预览");
        var request=new LinkedHashMap<>(checked.payload());request.remove("emptyKnowledge");request.remove("dependencyVersions");request.put("type",step.resourceType());
        var created=resources.create(actor,request);var actual=resources.get(actor,UsageService.text(created,"id"));
        if(!"DRAFT".equals(actual.get("status"))||UsageService.num(actual,"publishedVersion",-1)!=0)throw new ApiException(500,"CREATION_STATE_INVALID","领域保存未返回草稿状态");
        return Map.of("id",actual.get("id"),"targetId",actual.get("id"),"resourceType",step.resourceType(),"name",actual.get("name"),"actualStatus","DRAFT","publishedVersion",0,
                "bindings",actual.getOrDefault("bindings",List.of()),"notice","KNOWLEDGE".equals(step.resourceType())&&Boolean.TRUE.equals(payload.get("emptyKnowledge"))?"已保存草稿，尚未发布；空库待材料，不代表可检索。":"已保存草稿，尚未发布。");
    }
    private static ApiException invalid(String message){return new ApiException(422,"VALIDATION_FAILED",message);}
}
