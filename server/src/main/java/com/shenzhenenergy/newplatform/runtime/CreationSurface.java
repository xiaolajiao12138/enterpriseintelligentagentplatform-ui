package com.shenzhenenergy.newplatform.runtime;

import com.shenzhenenergy.newplatform.persistence.runtime.CreationRows.ProposalRow;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

final class CreationSurface {
    static List<Map<String,Object>> messages(ProposalRow proposal,CreationPlan plan,String planJson) {
        return messages(proposal,plan,planJson,Map.of());
    }
    static List<Map<String,Object>> messages(ProposalRow proposal,CreationPlan plan,String planJson,Map<String,List<Map<String,Object>>> options) {
        var components=new ArrayList<Map<String,Object>>();var children=new ArrayList<String>();
        var selections=new LinkedHashMap<String,Object>();
        add(components,children,"title",Map.of("Text",Map.of("text",literal("创建预览 · "+plan.resourceType()+" · 修订 "+proposal.revision),"usageHint","h3")));
        add(components,children,"notice",Map.of("Text",Map.of("text",literal("确认仅保存草稿／未启用计划，不发布、不触发。修改后须更新预览，再独立确认。"))));
        add(components,children,"missing",Map.of("Text",Map.of("text",literal(plan.missing().isEmpty()?"配置完整，待本人确认":String.join("；",plan.missing())))));
        add(components,children,"sources",Map.of("Text",Map.of("text",literal("信息来源："+plan.sources()))));
        for(var step:plan.steps()) {
            add(components,children,step.stepKey()+"_summary",Map.of("Text",Map.of("text",literal(step.stepKey()+" · "+step.operationKind()+" · 依赖 "+step.dependsOn()))));
            if(step.payload().containsKey("name"))add(components,children,step.stepKey()+"_name",Map.of("TextField",Map.of("label",literal("名称"),"text",path("/fields/"+step.stepKey()+"_name"))));
            if("CREATE_RESOURCE".equals(step.operationKind()))choice(components,children,selections,step,"ownerOrgId","维护组织",UsageService.text(step.payload(),"ownerOrgId"),options.getOrDefault("organizations",List.of()));
            var config=AgentExecution.object(step.payload().get("config"));
            if ("AGENT".equals(step.resourceType()))
                choice(components, children, selections, step, "modelId", "对话模型", UsageService.text(config, "modelId"), options.getOrDefault("models", List.of()).stream().filter(model -> UsageService.strings(model.get("capabilities")).stream().anyMatch(capability -> Set.of("CHAT", "VISION").contains(capability))).toList());
            if("KNOWLEDGE".equals(step.resourceType())&&"CREATE_RESOURCE".equals(step.operationKind()))choice(components,children,selections,step,"embeddingModelId","嵌入模型（不冒称已索引）",UsageService.text(config,"embeddingModelId"),options.getOrDefault("models",List.of()).stream().filter(model->UsageService.strings(model.get("capabilities")).contains("EMBEDDING")).toList());
            if("TOOL".equals(step.resourceType()))choice(components,children,selections,step,"kind","工具子类型",UsageService.text(config,"kind"),List.of("HTTP","JAVA","SCRIPT","WEB_SEARCH").stream().map(kind->Map.<String,Object>of("id",kind,"name",kind)).toList());
            if("KNOWLEDGE".equals(step.resourceType())&&"CREATE_RESOURCE".equals(step.operationKind()))add(components,children,step.stepKey()+"_empty",Map.of("CheckBox",Map.of("label",literal("明确先建空库（不代表可检索）"),"value",path("/fields/"+step.stepKey()+"_emptyKnowledge"))));
            if(Set.of("IMPORT_SKILL","ATTACH_KNOWLEDGE").contains(step.operationKind())) {
                add(components,children,step.stepKey()+"_files",Map.of("FileReference",Map.of("label",literal("仅选择本人已有上传材料"),"fileIds",path("/files_"+step.stepKey()),"purpose","IMPORT_SKILL".equals(step.operationKind())?"SKILL_PACKAGE":"KNOWLEDGE_MATERIAL")));
                if("ATTACH_KNOWLEDGE".equals(step.operationKind()))add(components,children,step.stepKey()+"_share",Map.of("CheckBox",Map.of("label",literal("明确将此个人文件共享到新知识库"),"value",path("/fields/"+step.stepKey()+"_shareConfirmed"))));
            }
            if("SAVE_SCHEDULE".equals(step.operationKind())) {
                choice(components,children,selections,step,"resourceId","已有发布入口（不得自动发布草稿）",UsageService.text(step.payload(),"resourceId"),options.getOrDefault("entries",List.of()));
                choice(components,children,selections,step,"kind","计划类型",UsageService.text(step.payload(),"kind"),List.of("ONCE","INTERVAL","CRON").stream().map(kind->Map.<String,Object>of("id",kind,"name",kind)).toList());
                add(components,children,step.stepKey()+"_at",Map.of("DateTimeInput",Map.of("value",path("/fields/"+step.stepKey()+"_at"),"enableDate",true,"enableTime",true)));
                add(components,children,step.stepKey()+"_zone",Map.of("TextField",Map.of("label",literal("明确 IANA 时区"),"text",path("/fields/"+step.stepKey()+"_timeZone"))));
            }
        }
        add(components,children,"configuration",Map.of("TextField",Map.of("label",literal("完整结构配置（依赖、字段与来源可修改；不得包含明文凭证）"),"text",path("/planJson"),"textFieldType","longText")));
        add(components,children,"clarification",Map.of("TextField",Map.of("label",literal("补充说明／让助手继续澄清"),"text",path("/text"))));
        for(String action:List.of("update_proposal","clarify","confirm_create","cancel_proposal")) {
            String label=switch(action){case "update_proposal"->"更新预览";case "clarify"->"补充并重新规划";case "confirm_create"->"明确确认：保存草稿／未启用计划";default->"取消本次创建";};
            components.add(Map.of("id",action+"_label","component",Map.of("Text",Map.of("text",literal(label)))));
            var context=new ArrayList<Map<String,Object>>();context.add(Map.of("key","proposalId","value",literal(proposal.id)));context.add(Map.of("key","revision","value",Map.of("literalNumber",proposal.revision)));context.add(Map.of("key","hash","value",literal(proposal.proposalHash)));
            if("update_proposal".equals(action)){context.add(Map.of("key","planJson","value",path("/planJson")));context.add(Map.of("key","fields","value",path("/fields")));for(String key:selections.keySet())context.add(Map.of("key",key,"value",path("/"+key)));for(var step:plan.steps())if(Set.of("IMPORT_SKILL","ATTACH_KNOWLEDGE").contains(step.operationKind()))context.add(Map.of("key","files_"+step.stepKey(),"value",path("/files_"+step.stepKey())));}
            if("clarify".equals(action))context.add(Map.of("key","text","value",path("/text")));
            add(components,children,action,Map.of("Button",Map.of("child",action+"_label","primary","confirm_create".equals(action),"action",Map.of("name",action,"context",context))));
        }
        components.add(Map.of("id","root","component",Map.of("Column",Map.of("children",Map.of("explicitList",children)))));
        var fields=new LinkedHashMap<String,Object>();var model=new LinkedHashMap<String,Object>();model.put("planJson",planJson);model.put("text","");
        model.putAll(selections);
        for(var step:plan.steps()){for(String key:List.of("name","at","timeZone","emptyKnowledge","shareConfirmed"))if(step.payload().containsKey(key))fields.put(step.stepKey()+"_"+key,step.payload().get(key));String file=UsageService.text(step.payload(),"fileId");if(Set.of("IMPORT_SKILL","ATTACH_KNOWLEDGE").contains(step.operationKind()))model.put("files_"+step.stepKey(),file.isBlank()?Map.of():Map.of("0",file));}
        model.put("fields",fields);
        var messages=List.<Map<String,Object>>of(Map.of("surfaceUpdate",Map.of("surfaceId",proposal.surfaceId,"components",components)),Map.of("dataModelUpdate",Map.of("surfaceId",proposal.surfaceId,"contents",entries(model))),Map.of("beginRendering",Map.of("surfaceId",proposal.surfaceId,"root","root","catalogId",CreationProtocol.CATALOG)));
        messages.forEach(CreationProtocol::a2ui);return messages;
    }
    private static List<Map<String,Object>> entries(Map<String,Object> data){return data.entrySet().stream().map(entry->{Object value=entry.getValue();String type=value instanceof Boolean?"valueBoolean":value instanceof Number?"valueNumber":value instanceof Map<?,?>?"valueMap":"valueString";return Map.<String,Object>of("key",entry.getKey(),type,value instanceof Map<?,?> map?entries(AgentExecution.object(map)):value);}).toList();}
    private static void choice(List<Map<String,Object>> components,List<String> children,Map<String,Object> selections,CreationPlan.Step step,String field,String label,String selected,List<Map<String,Object>> candidates){
        String key="select_"+step.stepKey()+"_"+field;var choices=new ArrayList<Map<String,Object>>();choices.add(Map.of("label",literal("未选择"),"value",""));
        candidates.forEach(candidate->choices.add(Map.of("label",literal(UsageService.text(candidate,"name")),"value",UsageService.text(candidate,"id"))));
        if(!selected.isBlank()&&candidates.stream().noneMatch(candidate->selected.equals(candidate.get("id"))))choices.add(Map.of("label",literal("当前选择 · "+selected),"value",selected));
        selections.put(key,selected.isBlank()?Map.of():Map.of("0",selected));add(components,children,key+"_label",Map.of("Text",Map.of("text",literal(label))));
        add(components,children,key,Map.of("MultipleChoice",Map.of("selections",path("/"+key),"options",choices,"maxAllowedSelections",1,"filterable",true)));
    }
    private static Map<String,Object> literal(String text){return Map.of("literalString",text);}
    private static Map<String,Object> path(String text){return Map.of("path",text);}
    private static void add(List<Map<String,Object>> components,List<String> children,String id,Map<String,Object> component){components.add(Map.of("id",id,"component",component));children.add(id);}
}
