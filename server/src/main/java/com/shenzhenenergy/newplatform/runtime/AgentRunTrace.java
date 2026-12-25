package com.shenzhenenergy.newplatform.runtime;

import com.shenzhenenergy.newplatform.identity.ExecutionScope;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.event.AgentStartEvent;
import io.agentscope.core.event.ExceedMaxItersEvent;
import io.agentscope.core.event.ThinkingBlockDeltaEvent;
import io.agentscope.core.event.ThinkingBlockEndEvent;
import io.agentscope.core.event.ToolCallDeltaEvent;
import io.agentscope.core.event.ToolCallEndEvent;
import io.agentscope.core.event.ToolCallStartEvent;
import io.agentscope.core.event.ToolResultEndEvent;
import io.agentscope.core.event.ToolResultStartEvent;
import io.agentscope.core.event.ToolResultTextDeltaEvent;
import io.agentscope.core.message.ToolResultState;
import io.agentscope.core.model.ChatUsage;
import io.agentscope.core.tool.AgentTool;
import io.agentscope.core.util.JsonUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiConsumer;
import java.util.regex.Pattern;

/** 将原生 Harness 事件投影成运行轨迹；详情预览受限，旁路保存失败不改变执行结果。 */
final class AgentRunTrace {
    private static final Logger LOG=LoggerFactory.getLogger(AgentRunTrace.class);
    /** 单项展示最多保留 4096 字符，原生增量缓存上限用于防止异常工具结果占满内存。 */
    private static final int PREVIEW_LIMIT=4096,COLLECT_LIMIT=65536;
    private static final Pattern CREDENTIAL_VALUE=Pattern.compile("(?i)(?:sk-[a-z0-9_-]+|bearer\\s+[^\\s\\\"'<>]+)");
    private static final Pattern CREDENTIAL_ASSIGNMENT=Pattern.compile("(?i)((?:password|passwd|token|credential|authorization|cookie|api[_-]?key|secret|signature)\\s*[:=]\\s*)[^\\s,;]+" );
    private final String runId,agentId,agentName,modelId,modelName;
    private final Object publishedVersion;
    private final ExecutionScope scope;
    private final BiConsumer<String,Map<String,Object>> sink;
    private final Map<String,String> toolNames=new HashMap<>();
    private final Set<String> previewTools=new HashSet<>();
    private final Map<String,ToolCall> calls=new LinkedHashMap<>();

    /** 从已授权发布快照冻结展示标识，不读取会话正文或把资源配置放入事件。 */
    AgentRunTrace(ExecutionScope scope,String agentId,String modelId,BiConsumer<String,Map<String,Object>> sink){
        this.scope=scope;this.runId=scope.runId();this.agentId=agentId;this.modelId=modelId;this.sink=sink;
        Map<String,Object> agent=scope.resources().getOrDefault(agentId,Map.of()),model=scope.resources().getOrDefault(modelId,Map.of());
        this.agentName=UsageService.text(agent,"name","Agent");
        this.modelName=UsageService.text(model,"name",UsageService.text(AgentExecution.object(model.get("config")),"model",modelId));
        this.publishedVersion=agent.getOrDefault("publishedVersion",0);
    }

    /** 仅登记本次显式注册的业务工具；Harness 自带的 Skill、文件等工具默认只展示摘要。 */
    synchronized void registerTool(AgentTool tool){
        String name=tool.getName(),display=name;
        for(var entry:scope.resources().entrySet()){
            String suffix=entry.getKey().replace("-","");
            if(name.equals("cap_"+suffix)||name.equals("retrieve_"+suffix)||name.equals("delegate_"+suffix)||name.startsWith("mcp_"+suffix+"_")){
                display=UsageService.text(entry.getValue(),"name",name);break;
            }
        }
        if ("search_knowledge".equals(name)) display = "统一知识检索";
        if("recall_personal_memory".equals(name))display="查询个人记忆";
        if("save_personal_memory".equals(name))display="保存个人记忆";
        if("create_artifact".equals(name))display="生成文件成果";
        toolNames.put(name,shortText(display,160));
        // 委派结果包含子 Agent 的完整回答，不能再作为工具详情复制到轨迹。
        if (!name.startsWith("delegate_") && !DefaultChatResources.INVOKE.equals(name)
                && !CreationPlanningTools.PROPOSE_HTTP.equals(name)) previewTools.add(name);
    }

    /** 只接收真实原生事件；思考增量不进入最终回答或 message.delta。 */
    synchronized void onEvent(AgentEvent event){
        try{
            if(event instanceof AgentStartEvent){
                Map<String,Object> payload=base();payload.put("agentName",agentName);payload.put("resourceId",agentId);
                payload.put("modelId",modelId);payload.put("modelName",modelName);payload.put("publishedVersion",publishedVersion);emit("agent.started",payload);
            }else if(event instanceof ThinkingBlockDeltaEvent d){
                Map<String,Object> payload=block(d.getReplyId(),d.getBlockId());payload.put("delta",d.getDelta());emit("reasoning.delta",payload);
            }else if(event instanceof ThinkingBlockEndEvent e)emit("reasoning.completed",block(e.getReplyId(),e.getBlockId()));
            else if(event instanceof ToolCallStartEvent e){
                // 模型仍在生成参数，公开开始事件留到原生工具实际执行时发送。
                call(e.getReplyId(),e.getToolCallId(),e.getToolCallName());
            }else if(event instanceof ToolCallDeltaEvent e){
                ToolCall call=call(e.getReplyId(),e.getToolCallId(),e.getToolCallName());
                if(previewTools.contains(call.name))call.arguments.append(e.getDelta());
            }else if(event instanceof ToolCallEndEvent e){
                // 原生切换 callId 时会提前发送 End；这里只保留边界，继续累计后续交错增量。
                call(e.getReplyId(),e.getToolCallId(),e.getToolCallName());
            }else if(event instanceof ToolResultStartEvent e){
                ToolCall call=call(e.getReplyId(),e.getToolCallId(),e.getToolCallName());
                if(!call.finished&&call.startedAt==null){
                    call.startedAt=e.getCreatedAt();Map<String,Object> payload=toolPayload(call);
                    payload.put("messageId",call.messageId);payload.put("startedAt",call.startedAt);emit("tool.started",payload);
                    sendArguments(call);
                }
            }else if(event instanceof ToolResultTextDeltaEvent e){
                ToolCall call=call(e.getReplyId(),e.getToolCallId(),e.getToolCallName());
                if(previewTools.contains(call.name))call.result.append(e.getDelta());
            }else if(event instanceof ToolResultEndEvent e){
                ToolCall call=call(e.getReplyId(),e.getToolCallId(),e.getToolCallName());
                finishTool(call,e.getState()==null?"UNKNOWN":e.getState().name(),e.getState()==ToolResultState.SUCCESS,e.getCreatedAt());
            }else if(event instanceof ExceedMaxItersEvent){Map<String,Object> payload=base();payload.put("nativeType",event.getType().name());emit("agent.limit",payload);}
        }catch(RuntimeException error){logFailure(event.getType().name(),error);}
    }

    /** 为已真实预留的模型调用记录开始时间，调用标识直接复用计量账本。 */
    ModelCall modelStarted(String callId){
        ModelCall call=new ModelCall(callId);Map<String,Object> payload=modelPayload(call);
        payload.put("startedAt",call.startedAt);emit("model.started",payload);return call;
    }

    /** 按真实 HTTP 流终态发送一次用量；缺失 ChatUsage 时省略 token 数值。 */
    void modelFinished(ModelCall call,ChatUsage usage,String errorCode){
        if(!call.finished.compareAndSet(false,true))return;
        Map<String,Object> payload=modelPayload(call);payload.put("usageKnown",usage!=null);
        if(usage!=null){payload.put("inputTokens",usage.getInputTokens());payload.put("outputTokens",usage.getOutputTokens());payload.put("totalTokens",usage.getTotalTokens());payload.put("cachedTokens",usage.getCachedTokens());payload.put("reasoningTokens",usage.getReasoningTokens());}
        payload.put("durationMs",elapsed(call.startedNanos));payload.put("startedAt",call.startedAt);payload.put("finishedAt",Instant.now().toString());
        payload.put("state",errorCode==null?"COMPLETED":"CANCELLED".equals(errorCode)?"CANCELLED":"FAILED");
        if(errorCode!=null)payload.put("errorCode",errorCode);
        emit(errorCode==null?"model.completed":"model.failed",payload);
    }

    /** 取消、异常或提前结束时关闭尚无原生结果的工具轨迹，不伪造成功结果。 */
    synchronized void finishTools(String state){
        String finishedAt=Instant.now().toString();
        for(ToolCall call:calls.values())if(!call.finished)finishTool(call,state,false,finishedAt);
        calls.clear();
    }

    private ToolCall call(String messageId,String callId,String name){
        return calls.computeIfAbsent(callId,id->new ToolCall(messageId,id,name));
    }

    /** 实际开始前仅发一次完整参数；未开始即终止的调用由终态补发安全预览。 */
    private void sendArguments(ToolCall call){
        if(call.argumentsSent)return;call.argumentsSent=true;
        Map<String,Object> payload=toolPayload(call);putPreview(payload,"arguments",call,call.arguments);emit("tool.arguments",payload);
    }

    private void finishTool(ToolCall call,String state,boolean success,String finishedAt){
        if(call.finished)return;call.finished=true;
        sendArguments(call);
        Map<String,Object> payload=toolPayload(call);payload.put("state",state);payload.put("finishedAt",finishedAt);
        // 使用原生执行事件的时间，排除模型参数生成和事件持久化排队；无实际 Start 不填耗时。
        if(call.startedAt!=null){
            payload.put("startedAt",call.startedAt);
            try{payload.put("durationMs",Math.max(0,Duration.between(Instant.parse(call.startedAt),Instant.parse(finishedAt)).toMillis()));}
            catch(java.time.DateTimeException error){logFailure("tool.duration",error);}
        }
        if(!previewTools.contains(call.name)||!call.result.text.isEmpty()||call.result.truncated)putPreview(payload,"result",call,call.result);
        if(CreationPlanningTools.isPlanningTool(call.name))emit("tool.ended",toolPayload(call));
        emit(success?"tool.completed":"tool.failed",payload);
        // 已完成详情不再留存原始文本，后续重复原生终态只保留去重标记。
        call.arguments.text.setLength(0);call.result.text.setLength(0);
    }

    private Map<String,Object> block(String messageId,String blockId){Map<String,Object> payload=base();payload.put("messageId",messageId);payload.put("blockId",blockId);return payload;}
    private Map<String,Object> base(){Map<String,Object> payload=new LinkedHashMap<>();payload.put("agentId",agentId);return payload;}
    private Map<String,Object> modelPayload(ModelCall call){Map<String,Object> payload=base();payload.put("callId",call.id);payload.put("modelId",modelId);payload.put("modelName",modelName);return payload;}
    private Map<String,Object> toolPayload(ToolCall call){Map<String,Object> payload=base();payload.put("callId",call.id);payload.put("name",call.name);payload.put("displayName",toolNames.getOrDefault(call.name,call.name));return payload;}

    /** 先对完整 JSON 递归脱敏再截取；超长或无效 JSON 不回退输出可能含凭证的原文。 */
    private void putPreview(Map<String,Object> payload,String key,ToolCall call,Buffer buffer){
        if(!previewTools.contains(call.name)){payload.put(key,Map.of("summary","已执行该操作，详情不在运行轨迹中展示"));return;}
        if(buffer.truncated){payload.put(key,Map.of("summary","原生详情超过预览上限，已省略"));payload.put("truncated",true);return;}
        if(buffer.text.isEmpty()){payload.put(key,Map.of("summary","原生事件未提供文本详情"));return;}
        Object sanitized;
        try{sanitized=sanitize(JsonUtils.getJsonCodec().fromJson(buffer.text.toString(),Object.class),0);}
        catch(RuntimeException error){payload.put(key,Map.of("summary","原生详情不是 JSON，已省略正文"));return;}
        String encoded=JsonUtils.getJsonCodec().toJson(sanitized);
        if(encoded.length()>PREVIEW_LIMIT){payload.put(key,encoded.substring(0,PREVIEW_LIMIT));payload.put("truncated",true);}
        else payload.put(key,sanitized);
    }

    private Object sanitize(Object value,int depth){
        if(depth>24)return "[详情层级超限]";
        if(value instanceof Map<?,?> map){
            Map<String,Object> safe=new LinkedHashMap<>();
            for(var entry:map.entrySet()){
                String key=String.valueOf(entry.getKey()),normalized=key.replaceAll("[^A-Za-z0-9]","").toLowerCase(Locale.ROOT);
                // sk 必须精确匹配，既保护无前缀密钥，也不误删 task 等正常业务字段。
                if("sk".equals(normalized)||normalized.matches(".*(password|passwd|token|credential|authorization|cookie|apikey|secret|signature|systemprompt|prompt).*"))continue;
                safe.put(redact(key),sanitize(entry.getValue(),depth+1));
            }return safe;
        }
        if(value instanceof Collection<?> values){List<Object> safe=new ArrayList<>();for(Object item:values)safe.add(sanitize(item,depth+1));return safe;}
        if(value instanceof String text){
            String trimmed=text.trim();
            if(trimmed.startsWith("{")||trimmed.startsWith("[")){
                try{return sanitize(JsonUtils.getJsonCodec().fromJson(trimmed,Object.class),depth+1);}
                catch(RuntimeException ignored){return "[无法解析的嵌套 JSON 已省略]";}
            }
            return redact(text);
        }
        return value;
    }

    private static String redact(String value){return CREDENTIAL_ASSIGNMENT.matcher(CREDENTIAL_VALUE.matcher(value).replaceAll("[REDACTED]")).replaceAll("$1[REDACTED]");}
    private static String shortText(String value,int limit){String safe=redact(value);return safe.length()>limit?safe.substring(0,limit):safe;}
    private static long elapsed(long started){return Math.max(0,(System.nanoTime()-started)/1_000_000);}
    private void emit(String type,Map<String,Object> payload){try{sink.accept(type,payload);}catch(RuntimeException error){logFailure(type,error);}}
    private void logFailure(String type,RuntimeException error){LOG.warn("运行轨迹旁路失败 runId={} agentId={} eventType={} errorType={}",runId,agentId,type,error.getClass().getSimpleName(),error);}

    /** 每个真实模型调用的单次终态和单调计时，不缓存提示或响应正文。 */
    static final class ModelCall {
        private final String id,startedAt=Instant.now().toString();
        private final long startedNanos=System.nanoTime();
        private final AtomicBoolean finished=new AtomicBoolean();
        private ModelCall(String id){this.id=id;}
    }

    /** 原生工具 callId 对应的有界增量和终态，不执行工具或参与业务判断。 */
    private static final class ToolCall {
        private final String messageId,id,name;
        private String startedAt;
        private final Buffer arguments=new Buffer(),result=new Buffer();
        private boolean argumentsSent,finished;
        private ToolCall(String messageId,String id,String name){this.messageId=messageId;this.id=id;this.name=name;}
    }

    /** 超过缓存上限后放弃详情，防止以截断 JSON 绕过字段脱敏。 */
    private static final class Buffer {
        private final StringBuilder text=new StringBuilder();
        private boolean truncated;
        private void append(String delta){if(delta==null||truncated)return;if(text.length()+delta.length()>COLLECT_LIMIT){truncated=true;text.setLength(0);}else text.append(delta);}
    }
}
