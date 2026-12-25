package com.shenzhenenergy.newplatform.runtime;

import com.shenzhenenergy.newplatform.core.RecordDocument;
import io.agentscope.core.util.JsonUtils;
import java.time.Instant;
import java.util.*;

final class AgUiEventAdapter {
    static Map<String,Object> project(RecordDocument run,Map<String,Object> source) {
        String type=UsageService.text(source,"type"),thread=UsageService.text(run.data(),"sessionId"),request=UsageService.text(run.data(),"clientRequestId");
        var payload=AgentExecution.object(source.get("payload"));var event=new LinkedHashMap<String,Object>();
        var metadata=new LinkedHashMap<String,Object>();metadata.put("businessRunId",run.id());metadata.put("sequence",UsageService.num(source,"sequence",0));metadata.put("sourceType",type);metadata.put("sessionId",thread);metadata.put("resourceId",run.resourceId());
        switch(type) {
            case "run.accepted" -> {event.put("type","RUN_STARTED");event.put("protocolVersion","1.0");event.put("threadId",thread);event.put("runId",request);}
            case "message.started" -> {event.put("type","TEXT_MESSAGE_START");event.put("messageId",UsageService.text(payload,"messageId"));event.put("role","assistant");}
            case "message.delta" -> {event.put("type","TEXT_MESSAGE_CONTENT");event.put("messageId",UsageService.text(payload,"messageId"));event.put("delta",UsageService.text(payload,"delta"));}
            case "message.completed" -> {event.put("type","TEXT_MESSAGE_END");event.put("messageId",UsageService.text(payload,"messageId"));}
            case "creation.state" -> {event.put("type","STATE_SNAPSHOT");event.put("snapshot",Map.of("creation",payload));}
            case "run.completed","run.cancelled" -> {event.put("type","RUN_FINISHED");event.put("threadId",thread);event.put("runId",request);event.put("outcome",Map.of("type","run.cancelled".equals(type)?"cancelled":"success"));event.put("result",payload.getOrDefault("result",Map.of()));}
            case "run.failed","run.interrupted" -> {event.put("type","RUN_ERROR");event.put("code",UsageService.text(payload,"code","RUN_FAILED"));event.put("message","运行未成功结束，请核对持久回执；可明确选择当前模型仅问答或重新预览剩余项。");metadata.put("result",payload.getOrDefault("result",Map.of()));}
            default -> {
                String tool=UsageService.text(payload,"name");boolean planning=CreationPlanningTools.isPlanningTool(tool);
                if(planning&&"tool.started".equals(type)){event.put("type","TOOL_CALL_START");event.put("toolCallId",payload.get("callId"));event.put("toolCallName",tool);}
                else if(planning&&"tool.arguments".equals(type)){event.put("type","TOOL_CALL_ARGS");event.put("toolCallId",payload.get("callId"));event.put("delta",JsonUtils.getJsonCodec().toJson(payload.getOrDefault("arguments",Map.of())));}
                else if(planning&&"tool.ended".equals(type)){event.put("type","TOOL_CALL_END");event.put("toolCallId",payload.get("callId"));}
                else if(planning&&Set.of("tool.completed","tool.failed").contains(type)){event.put("type","TOOL_CALL_RESULT");event.put("messageId","tool-result-"+payload.get("callId"));event.put("toolCallId",payload.get("callId"));event.put("content",JsonUtils.getJsonCodec().toJson(payload.getOrDefault("result",Map.of("state",payload.getOrDefault("state","FAILED")))));}
                else {event.put("type","CUSTOM");event.put("name","creation.a2ui".equals(type)?"platform.a2ui.v0_8":"interaction.required".equals(type)?"platform.interaction":"platform."+type);event.put("value",payload);}
            }
        }
        event.put("metadata",metadata);String timestamp=UsageService.text(source,"timestamp");if(!timestamp.isBlank())event.put("timestamp",Instant.parse(timestamp).toEpochMilli());
        CreationProtocol.event(event);return event;
    }
}
