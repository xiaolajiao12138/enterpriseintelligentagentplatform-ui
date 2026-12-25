package com.shenzhenenergy.newplatform.runtime;

import com.shenzhenenergy.newplatform.core.ApiException;
import com.shenzhenenergy.newplatform.core.Values;
import com.shenzhenenergy.newplatform.identity.AccessService;
import com.shenzhenenergy.newplatform.identity.Actor;
import org.springframework.stereotype.Service;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

@Service
public final class CreationScheduleActions {
    private static final Set<String> FIELDS=Set.of("name","resourceId","input","kind","at","intervalSeconds","cron","timeZone","misfirePolicy","overlapPolicy","maxQueued","enabled","publishedVersion");
    private final ScheduleService schedules;
    private final AccessService access;
    public CreationScheduleActions(ScheduleService schedules,AccessService access){this.schedules=schedules;this.access=access;}
    public Map<String,Object> inspect(Actor actor,Map<String,Object> payload) {
        if(!FIELDS.containsAll(payload.keySet())||Boolean.TRUE.equals(payload.get("enabled")))throw new ApiException(422,"VALIDATION_FAILED","对话创建计划不允许启用或注入额外字段");
        var request=new LinkedHashMap<>(payload);request.remove("publishedVersion");request.put("enabled",false);
        String resource = UsageService.text(request, "resourceId");
        if (resource.isBlank())
            throw new ApiException(422, "VALIDATION_FAILED", "请在预览表单选择已发布的智能体或工作流");
        var scope = access.scope(actor, Values.id(), resource);
        var entry = scope.resources().get(resource);
        if(!Set.of("AGENT","WORKFLOW").contains(entry.get("type")))throw new ApiException(422,"VALIDATION_FAILED","计划入口必须为已发布智能体或工作流");
        var config=AgentExecution.object(entry.get("config"));String input=UsageService.text(request,"input");
        Object value=PromptTemplate.input(input,config);RuntimeSchema.validate(value,AgentExecution.object(config.get("inputSchema")),"input");
        if(UsageService.text(request,"name").isBlank())throw new ApiException(422,"VALIDATION_FAILED","请填写计划名称");
        return schedules.previewCreation(actor,request);
    }
    public Map<String,Object> save(Actor actor,Map<String,Object> payload) {
        long expected=UsageService.num(payload,"publishedVersion",0);var request=new LinkedHashMap<>(payload);request.remove("publishedVersion");request.put("enabled",false);
        var saved=schedules.saveCreation(actor,request,expected);var actual=schedules.get(actor,UsageService.text(saved,"id"));
        if(!Boolean.FALSE.equals(actual.get("enabled")))throw new ApiException(500,"CREATION_STATE_INVALID","自动化未按未启用状态保存");
        return Map.of("id",actual.get("id"),"targetId",actual.get("id"),"name",actual.get("name"),"enabled",false,"publishedVersion",actual.get("publishedVersion"),"kind",actual.get("kind"),"timeZone",actual.get("timeZone"),"notice","已保存，当前未启用，不会按计划自动执行；启用须另行确认。");
    }
}
