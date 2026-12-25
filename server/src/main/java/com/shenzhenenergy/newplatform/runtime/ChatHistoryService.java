package com.shenzhenenergy.newplatform.runtime;

import com.shenzhenenergy.newplatform.core.ApiException;
import com.shenzhenenergy.newplatform.core.RecordDocument;
import com.shenzhenenergy.newplatform.identity.Actor;
import com.shenzhenenergy.newplatform.knowledge.FileService;
import com.shenzhenenergy.newplatform.persistence.runtime.RuntimeData;
import com.shenzhenenergy.newplatform.persistence.runtime.RuntimeRows.ChatAttachmentRow;
import com.shenzhenenergy.newplatform.persistence.runtime.RuntimeRows.ChatRunRow;
import io.agentscope.core.util.JsonUtils;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/** 将既有消息与轻量运行摘要合成历史，不改写旧记录，也不预载轨迹。 */
@Service
public final class ChatHistoryService {
    private final RuntimeData records;
    private final FileService files;

    /** 注入专用历史查询及既有文件授权入口。 */
    public ChatHistoryService(RuntimeData records,FileService files){this.records=records;this.files=files;}

    /** 展示仅暴露运行状态与时间，不返回输入、资源快照或模型配置。 */
    static Map<String,Object> summary(ChatRunRow run){
        Map<String,Object> summary=new LinkedHashMap<>();summary.put("id",run.id);summary.put("sessionId",run.sessionId);
        summary.put("resourceId",run.resourceId);summary.put("status",run.status);summary.put("acceptedAt",instant(run.acceptedAt));
        if(run.executionMode!=null)summary.put("executionMode",run.executionMode);
        if (run.lastSequence != null) summary.put("lastSequence", run.lastSequence);
        if(CreationProtocol.MODE.equals(run.executionMode)&&run.resultData!=null){var result=AgentExecution.object(JsonUtils.getJsonCodec().fromJson(run.resultData,Object.class));if(result.get("creation") instanceof Map<?,?> raw){var creation=new LinkedHashMap<>(AgentExecution.object(raw));if(creation.get("steps") instanceof List<?> steps)creation.put("steps",steps.stream().map(value->{var step=new LinkedHashMap<>(AgentExecution.object(value));step.remove("navigation");step.remove("currentProcessing");return step;}).toList());summary.put("result",Map.of("creation",creation));}}
        if(run.startedAt!=null)summary.put("startedAt",instant(run.startedAt));if(run.finishedAt!=null)summary.put("finishedAt",instant(run.finishedAt));
        if(run.errorCode!=null)summary.put("errorCode",run.errorCode);return summary;
    }

    /** 历史引用不授予文件权限；上传附件与成果共用当次请求的授权缓存，只暴露公开展示字段。 */
    private Map<String,Object> readableReference(Actor actor,String id,Map<String,Map<String,Object>> metadata,Set<String> unavailable){
        if(unavailable.contains(id))return null;
        if(metadata.containsKey(id))return metadata.get(id);
        try{
            Map<String,Object> allowed=files.readableMetadata(actor,id);
            Map<String,Object> reference=Map.of("id",id,"name",UsageService.text(allowed,"name"),
                    "mimeType",UsageService.text(allowed,"mimeType"),"size",allowed.getOrDefault("size",0L));
            metadata.put(id,reference);return reference;
        }catch(ApiException error){if(error.status()==403||error.status()==404){unavailable.add(id);return null;}throw error;}
    }

    /** 兼容既有成果事件的包裹形态；名称、URL等旧元数据不参与历史展示。 */
    private static String artifactFileId(Map<String,Object> payload){
        for(Map<String,Object> reference:List.of(AgentExecution.object(payload.get("file")),AgentExecution.object(payload.get("artifact")),payload)){
            for(String key:List.of("id","fileId"))if(reference.get(key) instanceof String id&&!id.isBlank())return id.trim();
        }
        return "";
    }

    /** 只使用调用方指定的本人会话摘要恢复正文；模型迁移可传入已筛选的旧轮次。 */
    public List<Map<String,Object>> messages(String owner,String session,List<ChatRunRow> runs){
        List<Map<String,Object>> source=records.listMessagesBySession(session,owner).stream().map(RecordDocument::data).toList();
        Set<String> answered=new HashSet<>();
        source.stream().filter(message->"assistant".equalsIgnoreCase(UsageService.text(message,"role")))
                .forEach(message->answered.add(UsageService.text(message,"runId")));
        List<String> missing=runs.stream().filter(run->terminal(run.status)&&!answered.contains(run.id)&&resultText(run).isEmpty()).map(run->run.id).toList();
        Map<String,String> partial=partialText(runs,records.chatDeltas(owner,session,missing));
        return project(source,runs,partial);
    }

    /** 已存回答优先，旧失败/取消只拼接主入口回答增量，绝不混入子 Agent 的正文。 */
    static Map<String,String> partialText(List<ChatRunRow> runs,List<Map<String,Object>> events){
        Map<String,String> roots=new HashMap<>();runs.forEach(run->roots.put(run.id,run.resourceId));
        Map<String,StringBuilder> texts=new LinkedHashMap<>();
        for(Map<String,Object> event:events){
            String run=UsageService.text(event,"runId");Map<String,Object> payload=AgentExecution.object(event.get("payload"));
            String agent=UsageService.text(payload,"agentId");
            if(!roots.containsKey(run)||(!agent.isBlank()&&!agent.equals(roots.get(run))))continue;
            Object delta=payload.getOrDefault("delta",payload.getOrDefault("text",payload.get("content")));
            if(delta instanceof String text)texts.computeIfAbsent(run,id->new StringBuilder()).append(text);
        }
        Map<String,String> result=new LinkedHashMap<>();texts.forEach((id,text)->result.put(id,text.toString()));return result;
    }

    /** 按原用户轮位置配对回答，排队受理的后轮输入不会插入前轮回答之前。 */
    static List<Map<String,Object>> project(List<Map<String,Object>> source,List<ChatRunRow> runs,Map<String,String> partial){
        Map<String,ChatRunRow> byId=new LinkedHashMap<>();runs.forEach(run->byId.put(run.id,run));
        Map<String,List<Map<String,Object>>> grouped=new LinkedHashMap<>();
        Map<String,Integer> first=new HashMap<>(),userPosition=new HashMap<>();
        for(int index=0;index<source.size();index++){
            Map<String,Object> message=source.get(index);String id=UsageService.text(message,"runId");
            if(!byId.containsKey(id))continue;
            grouped.computeIfAbsent(id,key->new ArrayList<>()).add(message);first.putIfAbsent(id,index);
            if("user".equalsIgnoreCase(UsageService.text(message,"role")))userPosition.putIfAbsent(id,index);
        }
        List<Map<String,Object>> result=new ArrayList<>();
        for(int index=0;index<source.size();index++){
            Map<String,Object> original=source.get(index);String id=UsageService.text(original,"runId");ChatRunRow run=byId.get(id);
            // 无 Run 或未知 Run 的旧消息按原位置保留，不推断所属轮次。
            if(run==null){result.add(new LinkedHashMap<>(original));continue;}
            if(userPosition.getOrDefault(id,first.get(id))!=index)continue;
            // 原始 sent_at 可能为 u1,u2,a1,a2；只在首条用户消息位置输出本轮完整消息。
            List<Map<String,Object>> turn=grouped.get(id);boolean answered=false;
            for(Map<String,Object> item:turn.stream().sorted(Comparator.comparingInt(message->"user".equalsIgnoreCase(UsageService.text(message,"role"))?0:1)).toList()){
                Map<String,Object> message=new LinkedHashMap<>(item);message.put("run",summary(run));result.add(message);
                if("assistant".equalsIgnoreCase(UsageService.text(message,"role")))answered=true;
            }
            if(!answered){
                Map<String,Object> assistant=new LinkedHashMap<>();assistant.put("id","run-answer:"+id);assistant.put("runId",id);
                assistant.put("sessionId",run.sessionId);assistant.put("role","assistant");assistant.put("content",resultText(run).orElse(partial.getOrDefault(id,"")));
                assistant.put("createdAt",instant(run.finishedAt==null?run.acceptedAt:run.finishedAt));assistant.put("run",summary(run));result.add(assistant);
            }
        }
        return result;
    }

    /** 读取已验证归属的会话，附件仍按当前本人/知识来源权限显示。 */
    public List<Map<String,Object>> messages(Actor actor,String session){
        List<Map<String,Object>> messages=messages(actor.userId(),session,records.chatRuns(actor.userId(),session));
        Map<String,List<Map<String,Object>>> attachments=new LinkedHashMap<>();
        Map<String,Map<String,Object>> metadata=new HashMap<>();Set<String> unavailable=new HashSet<>();
        for(ChatAttachmentRow file:records.chatAttachments(actor.userId(),session)){
            Map<String,Object> allowed=readableReference(actor,file.id,metadata,unavailable);
            if(allowed!=null)attachments.computeIfAbsent(file.runId,id->new ArrayList<>()).add(allowed);
        }
        messages.stream().filter(message->"user".equalsIgnoreCase(UsageService.text(message,"role")))
                .forEach(message->message.put("attachments",attachments.getOrDefault(UsageService.text(message,"runId"),List.of())));
        Map<String,Map<String,Map<String,Object>>> artifacts=new LinkedHashMap<>();
        Map<String,Long> artifactSequences=new HashMap<>();
        Map<String, List<?>> legacyFilesByMessage = new HashMap<>();
        for (Map<String, Object> event : records.chatFileEvents(actor.userId(), session)) {
            Map<String, Object> payload = AgentExecution.object(event.get("payload"));
            if ("legacy.file.references".equals(event.get("type"))) {
                if (payload.get("files") instanceof List<?> references)
                    legacyFilesByMessage.put(UsageService.text(payload, "messageId"), references);
                continue;
            }
            String runId=UsageService.text(event,"runId");
            // 先记录已处理事件水位，权限过滤或无效引用也不能被随后流重放恢复。
            if(event.get("sequence") instanceof Number sequence)artifactSequences.merge(runId,sequence.longValue(),Math::max);
            String id = artifactFileId(payload);
            if (id.isBlank()) continue;
            Map<String,Object> allowed=readableReference(actor,id,metadata,unavailable);if(allowed==null)continue;
            artifacts.computeIfAbsent(runId,run->new LinkedHashMap<>()).putIfAbsent(id,allowed);
        }
        messages.stream().filter(message->"assistant".equalsIgnoreCase(UsageService.text(message,"role"))).forEach(message->{
            Map<String,Map<String,Object>> references=artifacts.get(UsageService.text(message,"runId"));
            message.put("artifacts",references==null?List.of():List.copyOf(references.values()));
            message.put("artifactSequence",artifactSequences.getOrDefault(UsageService.text(message,"runId"),0L));
        });
        messages.forEach(message -> {
            List<?> references = legacyFilesByMessage.get(UsageService.text(message, "id"));
            if (references != null && !references.isEmpty()) message.put("legacyFiles", references);
        });
        return messages;
    }
    static Optional<String> resultText(ChatRunRow run){
        if(run.resultData==null||run.resultData.isBlank())return Optional.empty();
        Object value=JsonUtils.getJsonCodec().fromJson(run.resultData,Object.class);
        Object text=AgentExecution.object(value).get("text");return text instanceof String string?Optional.of(string):Optional.empty();
    }
    private static boolean terminal(String status){return Set.of("COMPLETED","FAILED","CANCELLED","INTERRUPTED").contains(Objects.toString(status,""));}
    private static String instant(java.sql.Timestamp value){return value==null?"":value.toInstant().toString();}
}
