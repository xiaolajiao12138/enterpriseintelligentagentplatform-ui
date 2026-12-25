package com.shenzhenenergy.newplatform.persistence.runtime;

import com.shenzhenenergy.newplatform.core.ApiException;
import com.shenzhenenergy.newplatform.core.RecordDocument;
import com.shenzhenenergy.newplatform.persistence.assets.AssetData;
import com.shenzhenenergy.newplatform.persistence.runtime.RuntimeRows.AgentStateItemRow;
import com.shenzhenenergy.newplatform.persistence.runtime.RuntimeRows.AgentStateRow;
import com.shenzhenenergy.newplatform.persistence.runtime.RuntimeRows.CallOrgRow;
import com.shenzhenenergy.newplatform.persistence.runtime.RuntimeRows.CallQuotaRow;
import com.shenzhenenergy.newplatform.persistence.runtime.RuntimeRows.ChatAttachmentRow;
import com.shenzhenenergy.newplatform.persistence.runtime.RuntimeRows.ChatRunRow;
import com.shenzhenenergy.newplatform.persistence.runtime.RuntimeRows.EventRow;
import com.shenzhenenergy.newplatform.persistence.runtime.RuntimeRows.InteractionRow;
import com.shenzhenenergy.newplatform.persistence.runtime.RuntimeRows.ListQuery;
import com.shenzhenenergy.newplatform.persistence.runtime.RuntimeRows.MessageRow;
import com.shenzhenenergy.newplatform.persistence.runtime.RuntimeRows.NativeFileRow;
import com.shenzhenenergy.newplatform.persistence.runtime.RuntimeRows.NodeRunRow;
import com.shenzhenenergy.newplatform.persistence.runtime.RuntimeRows.NotificationRow;
import com.shenzhenenergy.newplatform.persistence.runtime.RuntimeRows.QuotaRow;
import com.shenzhenenergy.newplatform.persistence.runtime.RuntimeRows.RunAttachmentRow;
import com.shenzhenenergy.newplatform.persistence.runtime.RuntimeRows.RunResourceRow;
import com.shenzhenenergy.newplatform.persistence.runtime.RuntimeRows.RunRow;
import com.shenzhenenergy.newplatform.persistence.runtime.RuntimeRows.ScheduleResourceRow;
import com.shenzhenenergy.newplatform.persistence.runtime.RuntimeRows.ScheduleRow;
import com.shenzhenenergy.newplatform.persistence.runtime.RuntimeRows.ScheduleSummaryRow;
import com.shenzhenenergy.newplatform.persistence.runtime.RuntimeRows.ScheduleTriggerRow;
import com.shenzhenenergy.newplatform.persistence.runtime.RuntimeRows.SessionRow;
import com.shenzhenenergy.newplatform.persistence.runtime.RuntimeRows.TriggerResourceRow;
import com.shenzhenenergy.newplatform.persistence.runtime.RuntimeRows.UsageRow;
import com.shenzhenenergy.newplatform.persistence.shared.DomainRow;
import com.shenzhenenergy.newplatform.persistence.shared.LegacyImportHandler;
import com.shenzhenenergy.newplatform.persistence.shared.LegacyRecord;
import com.shenzhenenergy.newplatform.persistence.shared.PersistenceSupport;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Timestamp;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Supplier;

/** 会话、运行、自动化、原生框架和逐次计量存储；固定实体及关系装配兼容旧 API。 */
@Component
public final class RuntimeData implements LegacyImportHandler {
    private final RuntimeMapper mapper;
    private final PersistenceSupport support;
    private final AssetData assets;
    /** 注入固定 SQL Mapper、短事务工具和不可变资源版本存储。 */
    public RuntimeData(RuntimeMapper mapper,PersistenceSupport support,AssetData assets){this.mapper=mapper;this.support=support;this.assets=assets;}
    /** 同一运行、会话或配额键串行，远端模型和身份刷新必须在事务外执行。 */
    public <T>T locked(String key,Supplier<T> work){return support.locked(key,work);}

    /** 查询有效Session，不将原生删除标记混同业务墓碑。 */
    public Optional<RecordDocument> findSession(String id){return Optional.ofNullable(mapper.findSession(id)).filter(row->"VALID".equals(row.statusCd)).map(this::sessionDocument);}
    /** 获取必需Session，缺失或墓碑保持 NOT_FOUND 语义。 */
    public RecordDocument getSession(String id){return findSession(id).orElseThrow(RuntimeData::missing);}
    /** 列出有效Session；热点业务使用下面的专用条件查询。 */
    public List<RecordDocument> listSessions(){return mapper.listSessions().stream().map(this::sessionDocument).toList();}
    /** 新建Session，重复 ID 或墓碑均保持冲突。 */
    public RecordDocument createSession(String id,String ownerId,String resourceId,Map<String,Object> data){return writeSession(id,ownerId,resourceId,data,true,null);}
    /** 保存Session，在短事务中执行行版本条件更新及所属关系变更。 */
    public RecordDocument saveSession(String id,String ownerId,String resourceId,Map<String,Object> data){return writeSession(id,ownerId,resourceId,data,false,null);}
    /** 逻辑删除Session，不删除历史引用或原生可重建状态。 */
    public void deleteSession(String id){locked("runtime-session:"+id,()->{mapper.deleteSession(id);return null;});}
    private RecordDocument writeSession(String id,String owner,String resource,Map<String,Object> data,boolean create,LegacyRecord source){
        return locked("runtime-session:"+id,()->{
        SessionRow old=mapper.findSession(id),row=new SessionRow();row.id=id;metadata(row,old,create,source);
        row.ownerPrincipalId=owner;
        row.entryResourceId=blank(resource);
        row.title=text(data,"title");
        // 旧会话或不含置顶字段的既有保存路径保持原值，新会话默认不置顶。
        row.pinned=data.containsKey("pinned")?bool(data,"pinned",false):old!=null&&Boolean.TRUE.equals(old.pinned);
        row.openedAt=support.timestamp(text(data,"createdAt"));
        if(row.openedAt==null)row.openedAt=row.createdAt;
        if(old==null)mapper.insertSession(row);else support.changed(mapper.updateSession(row,old.version));
        return sessionDocument(row);
        });
    }
    private RecordDocument sessionDocument(SessionRow row){
        Map<String,Object> data=new LinkedHashMap<>();
        data.put("id",row.id);
        data.put("title",row.title);
        data.put("pinned",Boolean.TRUE.equals(row.pinned));
        if(row.openedAt!=null)data.put("createdAt",support.instant(row.openedAt));
        data.put("agentId",Objects.toString(row.entryResourceId,""));
        if(row.lastActivityAt!=null){data.put("lastActivityAt",support.instant(row.lastActivityAt));data.put("resourceId",Objects.toString(row.latestResourceId,""));}
        return support.document("runtime-session",row,row.ownerPrincipalId,row.entryResourceId,data);
    }
    /** 查询有效Run，不将原生删除标记混同业务墓碑。 */
    public Optional<RecordDocument> findRun(String id){return Optional.ofNullable(mapper.findRun(id)).filter(row->"VALID".equals(row.statusCd)).map(this::runDocument);}
    /** 获取必需Run，缺失或墓碑保持 NOT_FOUND 语义。 */
    public RecordDocument getRun(String id){return findRun(id).orElseThrow(RuntimeData::missing);}
    /** 列出有效Run；热点业务使用下面的专用条件查询。 */
    public List<RecordDocument> listRuns(){return mapper.listRuns().stream().map(this::runDocument).toList();}
    /** 新建Run，重复 ID 或墓碑均保持冲突。 */
    public RecordDocument createRun(String id,String ownerId,String resourceId,Map<String,Object> data){return writeRun(id,ownerId,resourceId,data,true,null);}
    /** 保存Run，在短事务中执行行版本条件更新及所属关系变更。 */
    public RecordDocument saveRun(String id,String ownerId,String resourceId,Map<String,Object> data){return writeRun(id,ownerId,resourceId,data,false,null);}
    /** 逻辑删除Run，不删除历史引用或原生可重建状态。 */
    public void deleteRun(String id){locked("runtime-run:"+id,()->{mapper.deleteRun(id);return null;});}
    private RecordDocument writeRun(String id,String owner,String resource,Map<String,Object> data,boolean create,LegacyRecord source){
        return locked("runtime-run:"+id,()->{
        RunRow old=mapper.findRun(id),row=new RunRow();row.id=id;metadata(row,old,create,source);
        row.sessionId=blank(text(data,"sessionId"));
        row.ownerPrincipalId=owner;
        row.entryResourceId=blank(resource);
        row.apiKeyId=blank(text(data,"apiKeyId"));
        row.requestId=blank(text(data,"requestId"));
        row.clientRequestId=data.get("clientRequestId")==null?null:text(data,"clientRequestId");
        row.executionMode=text(data,"executionMode","STANDARD");
        row.runStatus=text(data,"status","QUEUED");
        row.lastSequence=zero(number(data.get("sequence")));
        row.cancelRequested=bool(data,"cancelRequested",false);
        row.inputText=text(data,"input");
        row.resultData=data.containsKey("result")?support.json(data.get("result")):support.json(Map.of());
        row.acceptedAt=support.timestamp(text(data,"acceptedAt"));
        row.startedAt=support.timestamp(text(data,"startedAt"));
        row.finishedAt=support.timestamp(text(data,"finishedAt"));
        row.errorCode=data.get("errorCode")==null?null:text(data,"errorCode");
        row.businessUpdatedAt=support.timestamp(text(data,"updatedAt"));
        Map<String,String> revisions=assets.resolveSnapshots(snapshots(data.get("resources")));
        if(old==null)mapper.insertRun(row);else support.changed(mapper.updateRun(row,old.version));
        saveRunRelations(row,data,revisions);
        return runDocument(row);
        });
    }
    private RecordDocument runDocument(RunRow row){
        Map<String,Object> data=new LinkedHashMap<>();
        data.put("id",row.id);
        data.put("sessionId",row.sessionId);
        data.put("apiKeyId",Objects.toString(row.apiKeyId,""));
        data.put("requestId",Objects.toString(row.requestId,""));
        if(row.clientRequestId!=null)data.put("clientRequestId",row.clientRequestId);
        data.put("executionMode",row.executionMode);
        data.put("status",row.runStatus);
        data.put("sequence",row.lastSequence);
        data.put("cancelRequested",row.cancelRequested);
        data.put("input",row.inputText);
        data.put("result",support.value(row.resultData));
        data.put("acceptedAt",support.instant(row.acceptedAt));
        if(row.startedAt!=null)data.put("startedAt",support.instant(row.startedAt));
        if(row.finishedAt!=null)data.put("finishedAt",support.instant(row.finishedAt));
        if(row.errorCode!=null)data.put("errorCode",row.errorCode);
        if(row.businessUpdatedAt!=null)data.put("updatedAt",support.instant(row.businessUpdatedAt));
        data.put("runId",row.id);data.put("resourceId",row.entryResourceId);data.put("userId",row.ownerPrincipalId);
        data.put("resources",runResources(row.id));data.put("attachmentIds",mapper.listRunAttachments(row.id).stream().map(r->r.fileId).toList());
        data.put("nodes",nodeStates(row.id));data.put("waitingInteractions",terminal(row.runStatus)?List.of():mapper.listInteractionsByRun(row.id).stream().filter(r->"WAITING".equals(r.interactionStatus)).map(r->r.id).toList());
        return support.document("runtime-run",row,row.ownerPrincipalId,row.entryResourceId,data);
    }
    /** 查询有效Message，不将原生删除标记混同业务墓碑。 */
    public Optional<RecordDocument> findMessage(String id){return Optional.ofNullable(mapper.findMessage(id)).filter(row->"VALID".equals(row.statusCd)).map(this::messageDocument);}
    /** 获取必需Message，缺失或墓碑保持 NOT_FOUND 语义。 */
    public RecordDocument getMessage(String id){return findMessage(id).orElseThrow(RuntimeData::missing);}
    /** 列出有效Message；热点业务使用下面的专用条件查询。 */
    public List<RecordDocument> listMessages(){return mapper.listMessages().stream().map(this::messageDocument).toList();}
    /** 新建Message，重复 ID 或墓碑均保持冲突。 */
    public RecordDocument createMessage(String id,String ownerId,String resourceId,Map<String,Object> data){return writeMessage(id,ownerId,resourceId,data,true,null);}
    /** 保存Message，在短事务中执行行版本条件更新及所属关系变更。 */
    public RecordDocument saveMessage(String id,String ownerId,String resourceId,Map<String,Object> data){return writeMessage(id,ownerId,resourceId,data,false,null);}
    /** 逻辑删除Message，不删除历史引用或原生可重建状态。 */
    public void deleteMessage(String id){locked("runtime-message:"+id,()->{mapper.deleteMessage(id);return null;});}
    private RecordDocument writeMessage(String id,String owner,String resource,Map<String,Object> data,boolean create,LegacyRecord source){
        return locked("runtime-message:"+id,()->{
        MessageRow old=mapper.findMessage(id),row=new MessageRow();row.id=id;metadata(row,old,create,source);
        row.ownerPrincipalId=owner;
        row.sessionId=blank(text(data,"sessionId"));
        row.runId=blank(text(data,"runId"));
        row.role=text(data,"role");
        row.content=text(data,"content");
        row.sentAt=support.timestamp(text(data,"createdAt"));
        if(row.sentAt==null)row.sentAt=row.createdAt;
        if(old==null)mapper.insertMessage(row);else support.changed(mapper.updateMessage(row,old.version));
        return messageDocument(row);
        });
    }
    private RecordDocument messageDocument(MessageRow row){
        Map<String,Object> data=new LinkedHashMap<>();
        data.put("id",row.id);
        data.put("sessionId",row.sessionId);
        if(row.runId!=null)data.put("runId",row.runId);
        data.put("role",row.role);
        data.put("content",row.content);
        data.put("createdAt",support.instant(row.sentAt));
        return support.document("runtime-message",row,row.ownerPrincipalId,row.sessionId,data);
    }
    /** 查询有效Event，不将原生删除标记混同业务墓碑。 */
    public Optional<RecordDocument> findEvent(String id){return Optional.ofNullable(mapper.findEvent(id)).filter(row->"VALID".equals(row.statusCd)).map(this::eventDocument);}
    /** 获取必需Event，缺失或墓碑保持 NOT_FOUND 语义。 */
    public RecordDocument getEvent(String id){return findEvent(id).orElseThrow(RuntimeData::missing);}
    /** 列出有效Event；热点业务使用下面的专用条件查询。 */
    public List<RecordDocument> listEvents(){return mapper.listEvents().stream().map(this::eventDocument).toList();}
    /** 新建Event，重复 ID 或墓碑均保持冲突。 */
    public RecordDocument createEvent(String id,String ownerId,String resourceId,Map<String,Object> data){return writeEvent(id,ownerId,resourceId,data,true,null);}
    /** 保存Event，在短事务中执行行版本条件更新及所属关系变更。 */
    public RecordDocument saveEvent(String id,String ownerId,String resourceId,Map<String,Object> data){return writeEvent(id,ownerId,resourceId,data,false,null);}
    /** 逻辑删除Event，不删除历史引用或原生可重建状态。 */
    public void deleteEvent(String id){locked("runtime-event:"+id,()->{mapper.deleteEvent(id);return null;});}
    private RecordDocument writeEvent(String id,String owner,String resource,Map<String,Object> data,boolean create,LegacyRecord source){
        return locked("runtime-event:"+id,()->{
        EventRow old=mapper.findEvent(id),row=new EventRow();row.id=id;metadata(row,old,create,source);
        row.ownerPrincipalId=owner;
        row.runId=blank(text(data,"runId"));
        row.sessionId=blank(text(data,"sessionId"));
        row.sequence=zero(number(data.get("sequence")));
        row.eventType=text(data,"type");
        row.nodeId=blank(text(object(data.get("payload")),"nodeId"));
        row.resourceId=blank(text(object(data.get("payload")),"resourceId"));
        row.occurredAt=support.timestamp(text(data,"timestamp"));
        row.eventData=data.containsKey("payload")?support.json(data.get("payload")):support.json(Map.of());
        if(old==null)mapper.insertEvent(row);else support.changed(mapper.updateEvent(row,old.version));
        return eventDocument(row);
        });
    }
    private RecordDocument eventDocument(EventRow row){
        Map<String,Object> data=new LinkedHashMap<>();
        data.put("id",row.id);
        data.put("runId",row.runId);
        data.put("sessionId",row.sessionId);
        data.put("sequence",row.sequence);
        data.put("type",row.eventType);
        data.put("timestamp",support.instant(row.occurredAt));
        data.put("payload",support.value(row.eventData));
        data.put("eventId",row.id);
        return support.document("runtime-event",row,row.ownerPrincipalId,row.runId,data);
    }
    /** 查询有效Interaction，不将原生删除标记混同业务墓碑。 */
    public Optional<RecordDocument> findInteraction(String id){return Optional.ofNullable(mapper.findInteraction(id)).filter(row->"VALID".equals(row.statusCd)).map(this::interactionDocument);}
    /** 获取必需Interaction，缺失或墓碑保持 NOT_FOUND 语义。 */
    public RecordDocument getInteraction(String id){return findInteraction(id).orElseThrow(RuntimeData::missing);}
    /** 列出有效Interaction；热点业务使用下面的专用条件查询。 */
    public List<RecordDocument> listInteractions(){return mapper.listInteractions().stream().map(this::interactionDocument).toList();}
    /** 新建Interaction，重复 ID 或墓碑均保持冲突。 */
    public RecordDocument createInteraction(String id,String ownerId,String resourceId,Map<String,Object> data){return writeInteraction(id,ownerId,resourceId,data,true,null);}
    /** 保存Interaction，在短事务中执行行版本条件更新及所属关系变更。 */
    public RecordDocument saveInteraction(String id,String ownerId,String resourceId,Map<String,Object> data){return writeInteraction(id,ownerId,resourceId,data,false,null);}
    /** 逻辑删除Interaction，不删除历史引用或原生可重建状态。 */
    public void deleteInteraction(String id){locked("runtime-interaction:"+id,()->{mapper.deleteInteraction(id);return null;});}
    private RecordDocument writeInteraction(String id,String owner,String resource,Map<String,Object> data,boolean create,LegacyRecord source){
        return locked("runtime-interaction:"+id,()->{
        InteractionRow old=mapper.findInteraction(id),row=new InteractionRow();row.id=id;metadata(row,old,create,source);
        row.ownerPrincipalId=owner;
        row.runId=blank(text(data,"runId"));
        row.creationProposalId=old==null?blank(text(data,"creationProposalId")):old.creationProposalId;
        row.creationRevision=old==null?number(data.get("creationRevision")):old.creationRevision;
        row.interactionKind=old==null?(row.creationProposalId==null?"WORKFLOW":"CREATION"):old.interactionKind;
        row.nodeId="CREATION".equals(row.interactionKind)?null:blank(text(data,"nodeId"));
        row.interactionStatus=text(data,"status","WAITING");
        row.promptText=data.get("prompt")==null?null:text(data,"prompt");
        // 人工节点的输入字段独立保存，缺失与显式 null、空数组保持区别。
        row.inputFields=data.containsKey("fields")?support.json(data.get("fields")):null;
        row.inputSchema=data.containsKey("inputSchema")?support.json(data.get("inputSchema")):null;
        row.formSchema=data.containsKey("formSchema")?support.json(data.get("formSchema")):null;
        row.resultSchema=data.containsKey("resultSchema")?support.json(data.get("resultSchema")):null;
        row.timeoutSeconds=number(data.get("timeoutSeconds"));
        row.expiresAt=support.timestamp(text(data,"expiresAt"));
        row.responseData=data.containsKey("response")?support.json(data.get("response")):null;
        row.responseRequestId=data.get("clientRequestId")==null?null:text(data,"clientRequestId");
        row.respondedAt=support.timestamp(text(data,"respondedAt"));
        row.requestedAt=support.timestamp(text(data,"createdAt"));
        if(old==null)mapper.insertInteraction(row);else support.changed(mapper.updateInteraction(row,old.version));
        return interactionDocument(row);
        });
    }
    private RecordDocument interactionDocument(InteractionRow row){
        Map<String,Object> data=new LinkedHashMap<>();
        data.put("id",row.id);
        data.put("runId",row.runId);
        data.put("nodeId","CREATION".equals(row.interactionKind)?"creation:"+row.creationProposalId+":r"+row.creationRevision:row.nodeId);
        data.put("status",row.interactionStatus);
        if(row.promptText!=null)data.put("prompt",row.promptText);
        if(row.inputFields!=null)data.put("fields",support.value(row.inputFields));
        if(row.inputSchema!=null)data.put("inputSchema",support.value(row.inputSchema));
        if(row.formSchema!=null)data.put("formSchema",support.value(row.formSchema));
        if(row.resultSchema!=null)data.put("resultSchema",support.value(row.resultSchema));
        if(row.timeoutSeconds!=null)data.put("timeoutSeconds",row.timeoutSeconds);
        if(row.expiresAt!=null)data.put("expiresAt",support.instant(row.expiresAt));
        if(row.responseData!=null)data.put("response",support.value(row.responseData));
        if(row.responseRequestId!=null)data.put("clientRequestId",row.responseRequestId);
        if(row.respondedAt!=null)data.put("respondedAt",support.instant(row.respondedAt));
        if(row.requestedAt!=null)data.put("createdAt",support.instant(row.requestedAt));
        data.put("interactionId",row.id);
        return support.document("runtime-interaction",row,row.ownerPrincipalId,row.runId,data);
    }
    /** 查询有效AgentState，不将原生删除标记混同业务墓碑。 */
    public Optional<RecordDocument> findAgentState(String id){return Optional.ofNullable(mapper.findAgentState(id)).filter(row->"VALID".equals(row.statusCd)).map(this::agentStateDocument);}
    /** 获取必需AgentState，缺失或墓碑保持 NOT_FOUND 语义。 */
    public RecordDocument getAgentState(String id){return findAgentState(id).orElseThrow(RuntimeData::missing);}
    /** 列出有效AgentState；热点业务使用下面的专用条件查询。 */
    public List<RecordDocument> listAgentStates(){return mapper.listAgentStates().stream().map(this::agentStateDocument).toList();}
    /** 新建AgentState，重复 ID 或墓碑均保持冲突。 */
    public RecordDocument createAgentState(String id,String ownerId,String resourceId,Map<String,Object> data){return writeAgentState(id,ownerId,resourceId,data,true,null);}
    /** 保存AgentState，在短事务中执行行版本条件更新及所属关系变更。 */
    public RecordDocument saveAgentState(String id,String ownerId,String resourceId,Map<String,Object> data){return writeAgentState(id,ownerId,resourceId,data,false,null);}
    /** 逻辑删除AgentState，不删除历史引用或原生可重建状态。 */
    public void deleteAgentState(String id){locked("runtime-agent-state:"+id,()->{mapper.deleteAgentState(id);return null;});}
    private RecordDocument writeAgentState(String id,String owner,String resource,Map<String,Object> data,boolean create,LegacyRecord source){
        return locked("runtime-agent-state:"+id,()->{
        AgentStateRow old=mapper.findAgentState(id),row=new AgentStateRow();row.id=id;metadata(row,old,create,source);
        // 匿名 userId 的显式 null 与字段缺失分别保存，不能借空串表示匿名。
        row.principalRefPresent=data.containsKey("userId");
        row.principalRef=data.get("userId")==null?null:text(data,"userId");
        row.sessionNamespace=text(data,"sessionId");
        row.stateKey=text(data,"key");
        row.stateVersion=number(data.get("stateVersion"));
        row.serializationVersion=integer(data.get("serializationVersion"));
        row.valueKind=Boolean.TRUE.equals(data.get("list"))?"LIST":"VALUE";
        row.stateJson=data.get("json")==null?null:text(data,"json");
        row.nativeDeleted=bool(data,"deleted",false);
        if(old==null)mapper.insertAgentState(row);else support.changed(mapper.updateAgentState(row,old.version));
        saveAgentStateRelations(row,data);
        return agentStateDocument(row);
        });
    }
    private RecordDocument agentStateDocument(AgentStateRow row){
        Map<String,Object> data=new LinkedHashMap<>();
        if(Boolean.TRUE.equals(row.principalRefPresent))data.put("userId",row.principalRef);
        data.put("sessionId",row.sessionNamespace);
        data.put("key",row.stateKey);
        if(row.stateVersion!=null)data.put("stateVersion",row.stateVersion);
        if(row.serializationVersion!=null)data.put("serializationVersion",row.serializationVersion);
        if(row.stateJson!=null)data.put("json",row.stateJson);
        data.put("deleted",row.nativeDeleted);
        data.put("list","LIST".equals(row.valueKind));if("LIST".equals(row.valueKind))data.put("items",mapper.listAgentStateItems(row.id).stream().map(r->r.itemJson).toList());
        return support.document("runtime-agent-state",row,row.principalRef,row.sessionNamespace,data);
    }
    /** 查询有效NativeFile，不将原生删除标记混同业务墓碑。 */
    public Optional<RecordDocument> findNativeFile(String id){return Optional.ofNullable(mapper.findNativeFile(id)).filter(row->"VALID".equals(row.statusCd)).map(this::nativeFileDocument);}
    /** 获取必需NativeFile，缺失或墓碑保持 NOT_FOUND 语义。 */
    public RecordDocument getNativeFile(String id){return findNativeFile(id).orElseThrow(RuntimeData::missing);}
    /** 列出有效NativeFile；热点业务使用下面的专用条件查询。 */
    public List<RecordDocument> listNativeFiles(){return mapper.listNativeFiles().stream().map(this::nativeFileDocument).toList();}
    /** 新建NativeFile，重复 ID 或墓碑均保持冲突。 */
    public RecordDocument createNativeFile(String id,String ownerId,String resourceId,Map<String,Object> data){return writeNativeFile(id,ownerId,resourceId,data,true,null);}
    /** 保存NativeFile，在短事务中执行行版本条件更新及所属关系变更。 */
    public RecordDocument saveNativeFile(String id,String ownerId,String resourceId,Map<String,Object> data){return writeNativeFile(id,ownerId,resourceId,data,false,null);}
    /** 逻辑删除NativeFile，不删除历史引用或原生可重建状态。 */
    public void deleteNativeFile(String id){locked("runtime-native-file:"+id,()->{mapper.deleteNativeFile(id);return null;});}
    private RecordDocument writeNativeFile(String id,String owner,String resource,Map<String,Object> data,boolean create,LegacyRecord source){
        return locked("runtime-native-file:"+id,()->{
        NativeFileRow old=mapper.findNativeFile(id),row=new NativeFileRow();row.id=id;metadata(row,old,create,source);
        row.namespaceJson=data.containsKey("namespace")?support.json(data.get("namespace")):support.json(List.of());
        row.namespaceHash=namespaceHash(data.get("namespace"));
        row.itemKey=text(data,"key");
        row.storeVersion=number(data.get("storeVersion"));
        row.serializationVersion=integer(data.get("serializationVersion"));
        row.valueJson=data.containsKey("value")?support.json(data.get("value")):null;
        row.nativeDeleted=bool(data,"deleted",false);
        if(old==null)mapper.insertNativeFile(row);else support.changed(mapper.updateNativeFile(row,old.version));
        return nativeFileDocument(row);
        });
    }
    private RecordDocument nativeFileDocument(NativeFileRow row){
        Map<String,Object> data=new LinkedHashMap<>();
        data.put("namespace",support.value(row.namespaceJson));
        data.put("key",row.itemKey);
        if(row.storeVersion!=null)data.put("storeVersion",row.storeVersion);
        if(row.serializationVersion!=null)data.put("serializationVersion",row.serializationVersion);
        if(row.valueJson!=null)data.put("value",support.value(row.valueJson));
        data.put("deleted",row.nativeDeleted);
        return support.document("runtime-native-file",row,null,null,data);
    }
    /** 查询有效Schedule，不将原生删除标记混同业务墓碑。 */
    public Optional<RecordDocument> findSchedule(String id){return Optional.ofNullable(mapper.findSchedule(id)).filter(row->"VALID".equals(row.statusCd)).map(this::scheduleDocument);}
    /** 获取必需Schedule，缺失或墓碑保持 NOT_FOUND 语义。 */
    public RecordDocument getSchedule(String id){return findSchedule(id).orElseThrow(RuntimeData::missing);}
    /** 列出有效Schedule；热点业务使用下面的专用条件查询。 */
    public List<RecordDocument> listSchedules(){return mapper.listSchedules().stream().map(this::scheduleDocument).toList();}
    /** 新建Schedule，重复 ID 或墓碑均保持冲突。 */
    public RecordDocument createSchedule(String id,String ownerId,String resourceId,Map<String,Object> data){return writeSchedule(id,ownerId,resourceId,data,true,null);}
    /** 保存Schedule，在短事务中执行行版本条件更新及所属关系变更。 */
    public RecordDocument saveSchedule(String id,String ownerId,String resourceId,Map<String,Object> data){return writeSchedule(id,ownerId,resourceId,data,false,null);}
    /** 逻辑删除Schedule，不删除历史引用或原生可重建状态。 */
    public void deleteSchedule(String id){locked("runtime-schedule:"+id,()->{mapper.deleteSchedule(id);return null;});}
    private RecordDocument writeSchedule(String id,String owner,String resource,Map<String,Object> data,boolean create,LegacyRecord source){
        return locked("runtime-schedule:"+id,()->{
        ScheduleRow old=mapper.findSchedule(id),row=new ScheduleRow();row.id=id;metadata(row,old,create,source);
        row.ownerPrincipalId=owner;
        row.entryResourceId=blank(resource);
            row.targetType = text(data, "targetType", "RUN");
            row.systemManaged = bool(data, "systemManaged", false);
        row.name=data.get("name")==null?null:text(data,"name");
        row.triggerKind=text(data,"kind","ONCE");
        row.atTime=scheduleAt(data);
        row.atInput=data.get("at")==null?null:text(data,"at");
        row.intervalSeconds=number(data.get("intervalSeconds"));
        row.cronExpression=data.get("cron")==null?null:text(data,"cron");
        row.timeZone=text(data,"timeZone","Asia/Shanghai");
        row.parameters=data.containsKey("parameters")?support.json(data.get("parameters")):support.json(Map.of());
        row.misfirePolicy=text(data,"misfirePolicy","SKIP");
        row.overlapPolicy=text(data,"overlapPolicy","SKIP");
        row.maxQueued=integer(data.get("maxQueued"));
        row.enabled=bool(data,"enabled",true);
        row.nextAt=support.timestamp(text(data,"nextAt"));
        row.lastScheduledAt=support.timestamp(text(data,"lastScheduledAt"));
        row.publishedVersion=number(data.get("publishedVersion"));
        row.scheduledCreatedAt=support.timestamp(text(data,"createdAt"));
        row.businessUpdatedAt=support.timestamp(text(data,"updatedAt"));
        if(old==null)mapper.insertSchedule(row);else support.changed(mapper.updateSchedule(row,old.version));
        saveScheduleRelations(row,data);
        return scheduleDocument(row);
        });
    }
    private RecordDocument scheduleDocument(ScheduleRow row){
        Map<String,Object> data=new LinkedHashMap<>();
        data.put("id",row.id);
        data.put("targetType", row.targetType);
        data.put("systemManaged", Boolean.TRUE.equals(row.systemManaged));
        if(row.name!=null)data.put("name",row.name);
        data.put("kind",row.triggerKind);
        if(row.atInput!=null)data.put("at",row.atInput);
        if(row.intervalSeconds!=null)data.put("intervalSeconds",row.intervalSeconds);
        if(row.cronExpression!=null)data.put("cron",row.cronExpression);
        data.put("timeZone",row.timeZone);
        data.put("parameters",support.value(row.parameters));
        data.put("misfirePolicy",row.misfirePolicy);
        data.put("overlapPolicy",row.overlapPolicy);
        if(row.maxQueued!=null)data.put("maxQueued",row.maxQueued);
        data.put("enabled",row.enabled);
        data.put("nextAt",support.instant(row.nextAt));
        if(row.lastScheduledAt!=null)data.put("lastScheduledAt",support.instant(row.lastScheduledAt));
        if(row.publishedVersion!=null)data.put("publishedVersion",row.publishedVersion);
        if(row.scheduledCreatedAt!=null)data.put("createdAt",support.instant(row.scheduledCreatedAt));
        if(row.businessUpdatedAt!=null)data.put("updatedAt",support.instant(row.businessUpdatedAt));
        data.put("resourceId",row.entryResourceId);data.put("resources",scheduleResources(row.id));
        return support.document("runtime-schedule",row,row.ownerPrincipalId,row.entryResourceId,data);
    }
    /** 查询有效ScheduleTrigger，不将原生删除标记混同业务墓碑。 */
    public Optional<RecordDocument> findScheduleTrigger(String id){return Optional.ofNullable(mapper.findScheduleTrigger(id)).filter(row->"VALID".equals(row.statusCd)).map(this::scheduleTriggerDocument);}
    /** 获取必需ScheduleTrigger，缺失或墓碑保持 NOT_FOUND 语义。 */
    public RecordDocument getScheduleTrigger(String id){return findScheduleTrigger(id).orElseThrow(RuntimeData::missing);}
    /** 列出有效ScheduleTrigger；热点业务使用下面的专用条件查询。 */
    public List<RecordDocument> listScheduleTriggers(){return mapper.listScheduleTriggers().stream().map(this::scheduleTriggerDocument).toList();}
    /** 新建ScheduleTrigger，重复 ID 或墓碑均保持冲突。 */
    public RecordDocument createScheduleTrigger(String id,String ownerId,String resourceId,Map<String,Object> data){return writeScheduleTrigger(id,ownerId,resourceId,data,true,null);}
    /** 保存ScheduleTrigger，在短事务中执行行版本条件更新及所属关系变更。 */
    public RecordDocument saveScheduleTrigger(String id,String ownerId,String resourceId,Map<String,Object> data){return writeScheduleTrigger(id,ownerId,resourceId,data,false,null);}
    /** 逻辑删除ScheduleTrigger，不删除历史引用或原生可重建状态。 */
    public void deleteScheduleTrigger(String id){locked("runtime-schedule-trigger:"+id,()->{mapper.deleteScheduleTrigger(id);return null;});}
    private RecordDocument writeScheduleTrigger(String id,String owner,String resource,Map<String,Object> data,boolean create,LegacyRecord source){
        return locked("runtime-schedule-trigger:"+id,()->{
        ScheduleTriggerRow old=mapper.findScheduleTrigger(id),row=new ScheduleTriggerRow();row.id=id;metadata(row,old,create,source);
        row.ownerPrincipalId=owner;
        row.scheduleId=blank(resource);
        row.entryResourceId=blank(text(data,"resourceId"));
            row.targetType = text(data, "targetType", "RUN");
        row.scheduledAt=support.timestamp(text(data,"scheduledAt"));
        row.manual=bool(data,"manual",false);
        row.triggerStatus=text(data,"status");
        row.reason=data.get("reason")==null?null:text(data,"reason");
        row.parameters=data.containsKey("parameters")?support.json(data.get("parameters")):support.json(Map.of());
        row.runId=blank(text(data,"runId"));
            row.summary = data.get("summary") == null ? null : text(data, "summary");
            row.startedAt = support.timestamp(text(data, "startedAt"));
            row.finishedAt = support.timestamp(text(data, "finishedAt"));
        row.triggeredCreatedAt=support.timestamp(text(data,"createdAt"));
        row.businessUpdatedAt=support.timestamp(text(data,"updatedAt"));
        if(old==null)mapper.insertScheduleTrigger(row);else support.changed(mapper.updateScheduleTrigger(row,old.version));
        saveScheduleTriggerRelations(row,data);
        return scheduleTriggerDocument(row);
        });
    }
    private RecordDocument scheduleTriggerDocument(ScheduleTriggerRow row){
        Map<String,Object> data=new LinkedHashMap<>();
        data.put("id",row.id);
        data.put("scheduleId",row.scheduleId);
        data.put("resourceId",row.entryResourceId);
        data.put("targetType", row.targetType);
        data.put("scheduledAt",support.instant(row.scheduledAt));
        data.put("manual",row.manual);
        data.put("status",row.triggerStatus);
        if(row.reason!=null)data.put("reason",row.reason);
        data.put("parameters",support.value(row.parameters));
        if(row.runId!=null)data.put("runId",row.runId);
        if (row.summary != null) data.put("summary", row.summary);
        if (row.startedAt != null) data.put("startedAt", support.instant(row.startedAt));
        if (row.finishedAt != null) data.put("finishedAt", support.instant(row.finishedAt));
        if(row.triggeredCreatedAt!=null)data.put("createdAt",support.instant(row.triggeredCreatedAt));
        if(row.businessUpdatedAt!=null)data.put("updatedAt",support.instant(row.businessUpdatedAt));
        data.put("resources",triggerResources(row.id));
        return support.document("runtime-schedule-trigger",row,row.ownerPrincipalId,row.scheduleId,data);
    }
    /** 查询有效Notification，不将原生删除标记混同业务墓碑。 */
    public Optional<RecordDocument> findNotification(String id){return Optional.ofNullable(mapper.findNotification(id)).filter(row->"VALID".equals(row.statusCd)).map(this::notificationDocument);}
    /** 获取必需Notification，缺失或墓碑保持 NOT_FOUND 语义。 */
    public RecordDocument getNotification(String id){return findNotification(id).orElseThrow(RuntimeData::missing);}
    /** 列出有效Notification；热点业务使用下面的专用条件查询。 */
    public List<RecordDocument> listNotifications(){return mapper.listNotifications().stream().map(this::notificationDocument).toList();}
    /** 新建Notification，重复 ID 或墓碑均保持冲突。 */
    public RecordDocument createNotification(String id,String ownerId,String resourceId,Map<String,Object> data){return writeNotification(id,ownerId,resourceId,data,true,null);}
    /** 保存Notification，在短事务中执行行版本条件更新及所属关系变更。 */
    public RecordDocument saveNotification(String id,String ownerId,String resourceId,Map<String,Object> data){return writeNotification(id,ownerId,resourceId,data,false,null);}
    /** 逻辑删除Notification，不删除历史引用或原生可重建状态。 */
    public void deleteNotification(String id){locked("runtime-notification:"+id,()->{mapper.deleteNotification(id);return null;});}
    private RecordDocument writeNotification(String id,String owner,String resource,Map<String,Object> data,boolean create,LegacyRecord source){
        return locked("runtime-notification:"+id,()->{
        NotificationRow old=mapper.findNotification(id),row=new NotificationRow();row.id=id;metadata(row,old,create,source);
        row.recipientPrincipalId=owner;
        row.runId=actualRun(text(data,"runId"));
        row.executionRef=actualRun(text(data,"runId"))==null?blank(text(data,"runId")):null;
        row.title=text(data,"title");
        row.content=text(data,"content");
        row.isRead=bool(data,"read",false);
        row.quotaId=blank(text(data,"quotaId"));
        row.periodKey=data.get("period")==null?null:text(data,"period");
        row.notifiedAt=support.timestamp(text(data,"createdAt"));
        if(old==null)mapper.insertNotification(row);else support.changed(mapper.updateNotification(row,old.version));
        return notificationDocument(row);
        });
    }
    private RecordDocument notificationDocument(NotificationRow row){
        Map<String,Object> data=new LinkedHashMap<>();
        data.put("id",row.id);
        data.put("title",row.title);
        data.put("content",row.content);
        data.put("read",row.isRead);
        if(row.quotaId!=null)data.put("quotaId",row.quotaId);
        if(row.periodKey!=null)data.put("period",row.periodKey);
        if(row.notifiedAt!=null)data.put("createdAt",support.instant(row.notifiedAt));
        data.put("runId",execution(row.runId,row.executionRef));
        return support.document("runtime-notification",row,row.recipientPrincipalId,execution(row.runId,row.executionRef),data);
    }
    /** 查询有效Usage，不将原生删除标记混同业务墓碑。 */
    public Optional<RecordDocument> findUsage(String id){return Optional.ofNullable(mapper.findUsage(id)).filter(row->"VALID".equals(row.statusCd)).map(this::usageDocument);}
    /** 获取必需Usage，缺失或墓碑保持 NOT_FOUND 语义。 */
    public RecordDocument getUsage(String id){return findUsage(id).orElseThrow(RuntimeData::missing);}
    /** 列出有效Usage；热点业务使用下面的专用条件查询。 */
    public List<RecordDocument> listUsages(){return mapper.listUsages().stream().map(this::usageDocument).toList();}
    /** 新建Usage，重复 ID 或墓碑均保持冲突。 */
    public RecordDocument createUsage(String id,String ownerId,String resourceId,Map<String,Object> data){return writeUsage(id,ownerId,resourceId,data,true,null);}
    /** 保存Usage，在短事务中执行行版本条件更新及所属关系变更。 */
    public RecordDocument saveUsage(String id,String ownerId,String resourceId,Map<String,Object> data){return writeUsage(id,ownerId,resourceId,data,false,null);}
    /** 逻辑删除Usage，不删除历史引用或原生可重建状态。 */
    public void deleteUsage(String id){locked("runtime-usage:"+id,()->{mapper.deleteUsage(id);return null;});}
    private RecordDocument writeUsage(String id,String owner,String resource,Map<String,Object> data,boolean create,LegacyRecord source){
        return locked("runtime-usage:"+id,()->{
        UsageRow old=mapper.findUsage(id),row=new UsageRow();row.id=id;metadata(row,old,create,source);
        row.callId=text(data,"callId",id);
        row.principalId=owner;
        row.runId=actualRun(text(data,"runId"));
        row.executionRef=actualRun(text(data,"runId"))==null?blank(text(data,"runId")):null;
        row.apiKeyId=blank(text(data,"apiKeyId"));
        row.requestId=blank(text(data,"requestId"));
        row.modelResourceId=blank(resource);
        row.modelRevisionId=blank(text(data,"modelRevisionId"));
        row.modelVersion=number(data.get("modelVersion"));
        row.modelName=text(data,"modelName");
        row.providerModel=text(data,"model");
        row.capability=text(data,"capability");
        row.priceVersion=data.get("priceVersion")==null?null:text(data,"priceVersion");
        row.accountingStatus=text(data,"status");
        row.outcome=data.get("outcome")==null?null:text(data,"outcome");
        row.startedAt=support.timestamp(text(data,"startedAt"));
        row.finishedAt=support.timestamp(text(data,"finishedAt"));
        row.durationMs=number(data.get("durationMs"));
        row.inputTokens=nonnegative(data.get("inputTokens"));
        row.outputTokens=nonnegative(data.get("outputTokens"));
        row.totalTokens=nonnegative(data.get("totalTokens"));
        row.reservedTokens=zero(number(data.get("reservedTokens")));
        row.inputUpperBound=number(data.get("inputUpperBound"));
        row.outputUpperBound=number(data.get("outputUpperBound"));
        row.tokenBoundVerified=bool(data,"tokenBoundVerified",false);
        row.tokenEnforcement=text(data,"tokenEnforcement","ESTIMATED");
        row.rawUsage=data.containsKey("rawUsage")?support.json(data.get("rawUsage")):null;
        row.errorCode=data.get("errorCode")==null?null:text(data,"errorCode");
        if(old==null)mapper.insertUsage(row);else support.changed(mapper.updateUsage(row,old.version));
        saveUsageRelations(row,data);
        return usageDocument(row);
        });
    }
    private RecordDocument usageDocument(UsageRow row){
        Map<String,Object> data=new LinkedHashMap<>();
        data.put("id",row.id);
        data.put("callId",row.callId);
        data.put("apiKeyId",Objects.toString(row.apiKeyId,""));
        data.put("requestId",Objects.toString(row.requestId,""));
        if(row.modelRevisionId!=null)data.put("modelRevisionId",row.modelRevisionId);
        if(row.modelVersion!=null)data.put("modelVersion",row.modelVersion);
        data.put("modelName",row.modelName);
        data.put("model",row.providerModel);
        data.put("capability",row.capability);
        if(row.priceVersion!=null)data.put("priceVersion",row.priceVersion);
        data.put("status",row.accountingStatus);
        if(row.outcome!=null)data.put("outcome",row.outcome);
        data.put("startedAt",support.instant(row.startedAt));
        if(row.finishedAt!=null)data.put("finishedAt",support.instant(row.finishedAt));
        if(row.durationMs!=null)data.put("durationMs",row.durationMs);
        data.put("inputTokens",row.inputTokens==null?-1L:row.inputTokens);
        data.put("outputTokens",row.outputTokens==null?-1L:row.outputTokens);
        data.put("totalTokens",row.totalTokens==null?-1L:row.totalTokens);
        data.put("reservedTokens",row.reservedTokens);
        if(row.inputUpperBound!=null)data.put("inputUpperBound",row.inputUpperBound);
        if(row.outputUpperBound!=null)data.put("outputUpperBound",row.outputUpperBound);
        data.put("tokenBoundVerified",row.tokenBoundVerified);
        data.put("tokenEnforcement",row.tokenEnforcement);
        if(row.rawUsage!=null)data.put("rawUsage",support.value(row.rawUsage));
        if(row.errorCode!=null)data.put("errorCode",row.errorCode);
        data.put("runId",execution(row.runId,row.executionRef));data.put("modelId",row.modelResourceId);data.put("userId",row.principalId);
        data.put("orgIds",mapper.listCallOrgs(row.id).stream().map(r->r.orgId).toList());data.put("quotaIds",mapper.listCallQuotas(row.id).stream().map(r->r.quotaId).toList());
        return support.document("runtime-usage",row,row.principalId,row.modelResourceId,data);
    }
    /** 查询有效Quota，不将原生删除标记混同业务墓碑。 */
    public Optional<RecordDocument> findQuota(String id){return Optional.ofNullable(mapper.findQuota(id)).filter(row->"VALID".equals(row.statusCd)).map(this::quotaDocument);}
    /** 获取必需Quota，缺失或墓碑保持 NOT_FOUND 语义。 */
    public RecordDocument getQuota(String id){return findQuota(id).orElseThrow(RuntimeData::missing);}
    /** 列出有效Quota；热点业务使用下面的专用条件查询。 */
    public List<RecordDocument> listQuotas(){return mapper.listQuotas().stream().map(this::quotaDocument).toList();}
    /** 新建Quota，重复 ID 或墓碑均保持冲突。 */
    public RecordDocument createQuota(String id,String ownerId,String resourceId,Map<String,Object> data){return writeQuota(id,ownerId,resourceId,data,true,null);}
    /** 保存Quota，在短事务中执行行版本条件更新及所属关系变更。 */
    public RecordDocument saveQuota(String id,String ownerId,String resourceId,Map<String,Object> data){return writeQuota(id,ownerId,resourceId,data,false,null);}
    /** 逻辑删除Quota，不删除历史引用或原生可重建状态。 */
    public void deleteQuota(String id){locked("runtime-quota:"+id,()->{mapper.deleteQuota(id);return null;});}
    private RecordDocument writeQuota(String id,String owner,String resource,Map<String,Object> data,boolean create,LegacyRecord source){
        return locked("runtime-quota:"+id,()->{
        QuotaRow old=mapper.findQuota(id),row=new QuotaRow();row.id=id;metadata(row,old,create,source);
        row.createdBy=owner;
        row.subjectType=text(data,"subjectType","USER");
        row.subjectPrincipalId="USER".equals(text(data,"subjectType","USER"))?blank(text(data,"subjectId")):null;
        row.subjectOrgId="ORG".equals(text(data,"subjectType"))?blank(text(data,"subjectId")):null;
        row.orgScope=text(data,"orgScope","SELF");
        row.periodCode=text(data,"period","DAY");
        // 空模型和能力沿用“不限”语义，统一存为 SQL NULL 参与配额匹配。
        row.modelResourceId=blank(text(data,"modelId"));
        row.capability=blank(text(data,"capability"));
        row.maxCalls=number(data.get("maxCalls"));
        row.maxConcurrent=number(data.get("maxConcurrent"));
        row.maxTokens=number(data.get("maxTokens"));
        row.enabled=bool(data,"enabled",true);
        row.enforcement=text(data,"enforcement","BLOCK");
        if(old==null)mapper.insertQuota(row);else support.changed(mapper.updateQuota(row,old.version));
        return quotaDocument(row);
        });
    }
    private RecordDocument quotaDocument(QuotaRow row){
        Map<String,Object> data=new LinkedHashMap<>();
        data.put("id",row.id);
        data.put("subjectType",row.subjectType);
        data.put("orgScope",row.orgScope);
        data.put("period",row.periodCode);
        if(row.modelResourceId!=null)data.put("modelId",row.modelResourceId);
        if(row.capability!=null)data.put("capability",row.capability);
        if(row.maxCalls!=null)data.put("maxCalls",row.maxCalls);
        if(row.maxConcurrent!=null)data.put("maxConcurrent",row.maxConcurrent);
        if(row.maxTokens!=null)data.put("maxTokens",row.maxTokens);
        data.put("enabled",row.enabled);
        data.put("enforcement",row.enforcement);
        data.put("subjectId",Objects.toString("ORG".equals(row.subjectType)?row.subjectOrgId:row.subjectPrincipalId,""));
        return support.document("runtime-quota",row,row.createdBy,null,data);
    }
    /** 返回所有旧 runtime 类别；审计由 OperationsData 独立承接。 */
    @Override public Set<String> kinds(){return Set.of("runtime-session","runtime-run","runtime-message","runtime-event","runtime-interaction","runtime-agent-state","runtime-native-file","runtime-schedule","runtime-schedule-trigger","runtime-notification","runtime-usage","runtime-quota");}
    /** 按已知源类别迁移，保持 ID、版本、时间、墓碑、快照及节点状态。 */
    @Override public void importRecord(LegacyRecord source){verifyImportFields(source);switch(source.kind()){
        case "runtime-session" -> writeSession(source.id(),source.ownerId(),source.resourceId(),source.data(),false,source);
        case "runtime-run" -> writeRun(source.id(),source.ownerId(),source.resourceId(),source.data(),false,source);
        case "runtime-message" -> writeMessage(source.id(),source.ownerId(),source.resourceId(),source.data(),false,source);
        case "runtime-event" -> writeEvent(source.id(),source.ownerId(),source.resourceId(),source.data(),false,source);
        case "runtime-interaction" -> writeInteraction(source.id(),source.ownerId(),source.resourceId(),source.data(),false,source);
        case "runtime-agent-state" -> writeAgentState(source.id(),source.ownerId(),source.resourceId(),source.data(),false,source);
        case "runtime-native-file" -> writeNativeFile(source.id(),source.ownerId(),source.resourceId(),source.data(),false,source);
        case "runtime-schedule" -> writeSchedule(source.id(),source.ownerId(),source.resourceId(),source.data(),false,source);
        case "runtime-schedule-trigger" -> writeScheduleTrigger(source.id(),source.ownerId(),source.resourceId(),source.data(),false,source);
        case "runtime-notification" -> writeNotification(source.id(),source.ownerId(),source.resourceId(),source.data(),false,source);
        case "runtime-usage" -> writeUsage(source.id(),source.ownerId(),source.resourceId(),source.data(),false,source);
        case "runtime-quota" -> writeQuota(source.id(),source.ownerId(),source.resourceId(),source.data(),false,source);
        default -> throw new IllegalArgumentException("不是运行领域源类别："+source.kind());
    }}
    /** 通过 SQL 条件读取 SessionsByOwner，不扫描其他主体数据。 */
    public List<RecordDocument> listSessionsByOwner(String owner){return mapper.listSessionsByOwner(owner).stream().map(this::sessionDocument).toList();}
    /** 通过 SQL 条件读取 RunsByOwner，不扫描其他主体数据。 */
    public List<RecordDocument> listRunsByOwner(String owner){return mapper.listRunsByOwner(owner).stream().map(this::runDocument).toList();}
    /** 通过 SQL 条件读取 RunsBySession，不扫描其他主体数据。 */
    public List<RecordDocument> listRunsBySession(String session){return mapper.listRunsBySession(session).stream().map(this::runDocument).toList();}
    /** 通过 SQL 条件读取 NonterminalRuns，不扫描其他主体数据。 */
    public List<RecordDocument> listNonterminalRuns(){return mapper.listNonterminalRuns().stream().map(this::runDocument).toList();}
    /** 通过 SQL 条件读取 ReservedUsages，不扫描其他主体数据。 */
    public List<RecordDocument> listReservedUsages(){return mapper.listReservedUsages().stream().map(this::usageDocument).toList();}
    /** 通过 SQL 条件读取 MessagesBySession，不扫描其他主体数据。 */
    public List<RecordDocument> listMessagesBySession(String session,String owner){return mapper.listMessagesBySession(session,owner).stream().map(this::messageDocument).toList();}
    /** 通过 SQL 条件读取 EventsAfter，不扫描其他主体数据。 */
    public List<RecordDocument> listEventsAfter(String run,long after,int limit){return mapper.listEventsAfter(run,after,limit).stream().map(this::eventDocument).toList();}
    /** 通过 SQL 条件读取 InteractionsByRun，不扫描其他主体数据。 */
    public List<RecordDocument> listInteractionsByRun(String run){return mapper.listInteractionsByRun(run).stream().map(this::interactionDocument).toList();}
    /** 通过 SQL 条件读取 ExpiredInteractions，不扫描其他主体数据。 */
    public List<RecordDocument> listExpiredInteractions(Instant now){return mapper.listExpiredInteractions(Timestamp.from(now)).stream().map(this::interactionDocument).toList();}
    /** 通过 SQL 条件读取 AgentStatesByNamespace，不扫描其他主体数据。 */
    public List<RecordDocument> listAgentStatesByNamespace(String owner,String session){return mapper.listAgentStatesByNamespace(owner,session).stream().map(this::agentStateDocument).toList();}
    /** 通过 SQL 条件读取 AgentStatesByOwner，不扫描其他主体数据。 */
    public List<RecordDocument> listAgentStatesByOwner(String owner){return mapper.listAgentStatesByOwner(owner).stream().map(this::agentStateDocument).toList();}
    /** 通过 SQL 条件读取 NativeFilesByNamespace，不扫描其他主体数据。 */
    public List<RecordDocument> listNativeFilesByNamespace(List<String> namespace,int limit,int offset){return mapper.listNativeFilesByNamespace(namespaceHash(namespace),support.json(namespace),limit,offset).stream().map(this::nativeFileDocument).toList();}
    /** 通过 SQL 条件读取 SchedulesByOwner，不扫描其他主体数据。 */
    public List<RecordDocument> listSchedulesByOwner(String owner){return mapper.listSchedulesByOwner(owner).stream().map(this::scheduleDocument).toList();}
    /** 通过 SQL 条件读取 SchedulesForTick，不扫描其他主体数据。 */
    public List<RecordDocument> listSchedulesForTick(Instant now){return mapper.listSchedulesForTick(Timestamp.from(now)).stream().map(this::scheduleDocument).toList();}
    /** 通过 SQL 条件读取 TriggersBySchedule，不扫描其他主体数据。 */
    public List<RecordDocument> listTriggersBySchedule(String schedule){return mapper.listTriggersBySchedule(schedule).stream().map(this::scheduleTriggerDocument).toList();}
    /** 通过 SQL 条件读取 ActiveTriggers，不扫描其他主体数据。 */
    public List<RecordDocument> listActiveTriggers(){return mapper.listActiveTriggers().stream().map(this::scheduleTriggerDocument).toList();}
    /** 通过 SQL 条件读取 NotificationsByOwner，不扫描其他主体数据。 */
    public List<RecordDocument> listNotificationsByOwner(String owner){return mapper.listNotificationsByOwner(owner).stream().map(this::notificationDocument).toList();}
    /** 通过 SQL 条件读取 UsagesByOwner，不扫描其他主体数据。 */
    public List<RecordDocument> listUsagesByOwner(String owner){return mapper.listUsagesByOwner(owner).stream().map(this::usageDocument).toList();}
    /** 受理事务使用数据库幂等键，保留原终态 Run。 */
    public Optional<RecordDocument> findRunByClientRequest(String session,String request){return Optional.ofNullable(mapper.findRunByClientRequest(session,request)).map(this::runDocument);}
    /** 参数化分页检索模型账本，时间区间为左闭右开。 */
    public List<RecordDocument> queryUsages(String owner,String model,String capability,Instant from,Instant to,int limit,int offset){return mapper.queryUsages(owner,model,capability,from==null?null:Timestamp.from(from),to==null?null:Timestamp.from(to),limit,offset).stream().map(this::usageDocument).toList();}
    /** 当前规则的组织集合由 IAM 层给出，SQL EXISTS 确保一次调用仅统计一次。 */
    public Map<String,Object> aggregateQuota(String principal,List<String> orgs,boolean subtree,String model,String capability,Instant from,Instant to){if(orgs!=null&&orgs.isEmpty())return Map.of("calls",0L,"concurrent",0L,"tokens",0L,"unknownCalls",0L);return mapper.aggregateQuota(principal,orgs,subtree,blank(model),blank(capability),from==null?null:Timestamp.from(from),to==null?null:Timestamp.from(to));}
    /** 判断有效运行是否仍引用指定附件，供个人文件删除沿用现有引用规则。 */
    public boolean hasFileAttachment(String fileId){return mapper.hasFileAttachment(fileId);}
    /** 按当前主体与组织树查询规则；仅 begin 时过滤模型/能力和启用状态。 */
    public List<RecordDocument> listApplicableQuotas(String principal,List<String> orgs,String model,String capability,boolean enabledOnly){return mapper.listApplicableQuotas(principal,orgs,blank(model),blank(capability),enabledOnly).stream().map(this::quotaDocument).toList();}
    /** 按主体、会话和时间参数化分页读取运行。 */
    public List<RecordDocument> queryRuns(String owner,String session,Instant from,Instant to,int limit,int offset){return mapper.queryRuns(owner,session,from==null?null:Timestamp.from(from),to==null?null:Timestamp.from(to),limit,offset).stream().map(this::runDocument).toList();}
    /** 按时间和ID稳定游标读取会话消息。 */
    public List<RecordDocument> queryMessages(String owner,String session,Instant before,String beforeId,int limit){return mapper.queryMessages(owner,session,before==null?null:Timestamp.from(before),beforeId,limit).stream().map(this::messageDocument).toList();}
    /** 本人会话的运行摘要不触发资源快照、节点和交互查询。 */
    public List<ChatRunRow> chatRuns(String owner,String session){return mapper.chatRuns(owner,session);}
    /** 附件只读元数据；调用方沿用文件来源权限检查。 */
    public List<ChatAttachmentRow> chatAttachments(String owner,String session){return mapper.chatAttachments(owner,session);}
    /** 只恢复成果事件的轻量引用；event_data 为 payload，轮次归属始终取数据库行。 */
    public List<Map<String, Object>> chatFileEvents(String owner, String session) {
        return mapper.chatFileEvents(owner, session).stream().map(row -> Map.<String, Object>of(
                "runId", row.runId, "sequence", row.sequence, "type", row.eventType, "payload", object(support.value(row.eventData)))).toList();
    }
    /** 仅恢复指定运行增量；event_data 只存 payload，补回 runId 供正文归属过滤，空集合直接返回。 */
    public List<Map<String,Object>> chatDeltas(String owner,String session,List<String> runs){return runs.isEmpty()?List.of():mapper.chatDeltas(owner,session,runs).stream().map(row->Map.<String,Object>of("runId",row.runId,"payload",object(support.value(row.eventData)))).toList();}
    /** 启动只恢复人工等待占位；由用户响应继续已保存节点状态。 */
    public List<RecordDocument> listWaitingRuns(){return mapper.listWaitingRuns().stream().map(this::runDocument).toList();}
    /** 按所有者与稳定时间/ID游标读取会话。 */
    public List<RecordDocument> querySessions(String owner,Instant before,String beforeId,int limit){return mapper.querySessions(owner,before==null?null:Timestamp.from(before),beforeId,limit).stream().map(this::sessionDocument).toList();}
    /** 会话目录在SQL内按最近入口、文本及主体筛选，只装配本页投影。 */
    public List<RecordDocument> pageSessions(ListQuery query){return mapper.pageSessions(query).stream().map(this::sessionDocument).toList();}
    /** 会话总数与本页共用权限及最近入口条件，不受偏移影响。 */
    public long countSessions(ListQuery query){return mapper.countSessions(query);}
    /** 运行列表在SQL内应用会话、资源、状态及文本筛选。 */
    public List<RecordDocument> pageRuns(ListQuery query){return mapper.pageRuns(query).stream().map(this::runDocument).toList();}
    /** 统计相同运行条件，不读取事件或正文。 */
    public long countRuns(ListQuery query){return mapper.countRuns(query);}
    /** 只读取本人计划的一页，调度唤醒仍走原独立查询。 */
    public List<RecordDocument> pageSchedules(ListQuery query){return mapper.pageSchedules(query).stream().map(this::scheduleDocument).toList();}
    /** 统计本人计划的筛选结果。 */
    public long countSchedules(ListQuery query){return mapper.countSchedules(query);}
    /** 统计只读取聚合投影，不装配全部计划或触发快照。 */
    public ScheduleSummaryRow scheduleSummary(ListQuery query){return mapper.scheduleSummary(query);}
    /** 仅查询已校验归属计划的一页触发记录，不改变领取流程。 */
    public List<RecordDocument> pageTriggers(ListQuery query){return mapper.pageTriggers(query).stream().map(this::scheduleTriggerDocument).toList();}
    /** 统计同计划及文本条件的触发记录。 */
    public long countTriggers(ListQuery query){return mapper.countTriggers(query);}
    /** 按收件人及文本条件读取一页通知。 */
    public List<RecordDocument> pageNotifications(ListQuery query){return mapper.pageNotifications(query).stream().map(this::notificationDocument).toList();}
    /** 统计当前收件人的通知筛选结果。 */
    public long countNotifications(ListQuery query){return mapper.countNotifications(query);}
    /** 仅页面读取使用分页账本，计量写入及配额统计保持独立。 */
    public List<RecordDocument> pageUsages(ListQuery query){return mapper.pageUsages(query).stream().map(this::usageDocument).toList();}
    /** 统计当前主体范围内匹配文本的计量记录。 */
    public long countUsages(ListQuery query){return mapper.countUsages(query);}
    /** 配额可见性在SQL中按原主体和组织祖先规则匹配，再进行分页。 */
    public List<RecordDocument> pageQuotas(ListQuery query){return mapper.pageQuotas(query).stream().map(this::quotaDocument).toList();}
    /** 配额数量使用与页面相同的适用范围，不统计其他用户专属规则。 */
    public long countQuotas(ListQuery query){return mapper.countQuotas(query);}
    private void verifyImportFields(LegacyRecord source){
        if(source.data().containsKey("id")&&!source.id().equals(text(source.data(),"id")))throw new ApiException(409,"LEGACY_ID_MISMATCH","源投影ID与记录ID不一致："+source.kind()+"/"+source.id());
        Map<String,Object> sourceData=source.data();
        if("runtime-usage".equals(source.kind()))for(String field:List.of("inputTokens","outputTokens","totalTokens")){
            Object value=sourceData.get(field);if(value==null)continue;
            try{if(!(value instanceof Number))throw new ArithmeticException();long count=new java.math.BigDecimal(value.toString()).longValueExact();if(count< -1)throw new ArithmeticException();}
            catch(ArithmeticException error){throw new ApiException(409,"INVALID_LEGACY_TOKEN","旧token不是-1或非负整数："+source.id()+"/"+field);}
        }
        if("runtime-run".equals(source.kind())){
            Map<String,Object> snapshot=object(object(sourceData.get("resources")).get(source.resourceId()));Set<String> defined=new HashSet<>();Object rawNodes=object(snapshot.get("config")).get("nodes");
            if(rawNodes instanceof Collection<?> nodes)for(Object node:nodes)defined.add(text(object(node),"id"));
            for(var entry:object(sourceData.get("nodes")).entrySet()){
                if(!defined.contains(entry.getKey()))throw new ApiException(409,"MISSING_LEGACY_NODE_DEFINITION","旧运行节点缺少固定流程定义："+source.id()+"/"+entry.getKey());
                Set<String> unknownState=new TreeSet<>(object(entry.getValue()).keySet());unknownState.removeAll(Set.of("status","input","output","startedAt","finishedAt","errorCode","errorType"));
                if(!unknownState.isEmpty())throw new ApiException(409,"UNMAPPED_LEGACY_NODE_FIELDS","未映射旧节点字段："+source.id()+"/"+entry.getKey()+" "+unknownState);
            }
        }
        Set<String> known=switch(source.kind()){
        case "runtime-session" -> Set.of("id","title","agentId","createdAt");
        case "runtime-run" -> Set.of("id","runId","sessionId","resourceId","apiKeyId","requestId","clientRequestId","executionMode","status","sequence","cancelRequested","input","result","acceptedAt","startedAt","finishedAt","errorCode","updatedAt","userId","resources","attachmentIds","nodes","waitingInteractions");
        case "runtime-message" -> Set.of("id","userId","sessionId","runId","role","content","createdAt");
        case "runtime-event" -> Set.of("id","eventId","userId","runId","sessionId","sequence","type","timestamp","payload");
        case "runtime-interaction" -> Set.of("id","interactionId","userId","runId","nodeId","status","prompt","fields","inputSchema","formSchema","timeoutSeconds","expiresAt","response","clientRequestId","respondedAt","createdAt","resultSchema");
        case "runtime-agent-state" -> Set.of("serializationVersion","userId","sessionId","key","stateVersion","list","json","items","deleted");
        case "runtime-native-file" -> Set.of("serializationVersion","namespace","key","storeVersion","value","deleted");
        case "runtime-schedule" -> Set.of("id","name","resourceId","targetType","systemManaged","kind","at","intervalSeconds","cron","timeZone","parameters","misfirePolicy","overlapPolicy","maxQueued","enabled","nextAt","lastScheduledAt","publishedVersion","createdAt","updatedAt","resources");
        case "runtime-schedule-trigger" -> Set.of("id","scheduleId","resourceId","targetType","scheduledAt","manual","status","reason","parameters","runId","summary","startedAt","finishedAt","createdAt","updatedAt","resources");
        case "runtime-notification" -> Set.of("id","runId","title","content","read","quotaId","period","createdAt");
        case "runtime-usage" -> Set.of("id","callId","runId","userId","apiKeyId","requestId","modelId","modelRevisionId","modelVersion","modelName","model","capability","priceVersion","status","outcome","startedAt","finishedAt","durationMs","inputTokens","outputTokens","totalTokens","reservedTokens","inputUpperBound","outputUpperBound","tokenBoundVerified","tokenEnforcement","rawUsage","errorCode","orgIds","quotaIds");
        case "runtime-quota" -> Set.of("id","subjectType","subjectId","orgScope","period","modelId","capability","maxCalls","maxConcurrent","maxTokens","enabled","enforcement");
        default -> Set.of();
    };Set<String> unknown=new TreeSet<>(source.data().keySet());unknown.removeAll(known);if(!unknown.isEmpty())throw new ApiException(409,"UNMAPPED_LEGACY_FIELDS","未映射旧字段："+source.kind()+"/"+source.id()+" "+unknown);
    }
    private void metadata(DomainRow row,DomainRow old,boolean create,LegacyRecord source){
        if(source!=null){support.initialize(row,source);return;}
        if(create&&old!=null)throw new ApiException(409,"CONFLICT","记录已存在");
        if(old!=null&&!"VALID".equals(old.statusCd))throw new ApiException(409,"DELETED_RECORD","已删除记录不可隐式恢复");
        if(old==null)support.initialize(row);else support.updated(row,old);
    }
    private void relation(DomainRow row,DomainRow parent){row.version=parent.version;row.statusCd=parent.statusCd;row.createdAt=parent.createdAt;row.updatedAt=parent.updatedAt;}
    private static ApiException missing(){return new ApiException(404,"NOT_FOUND","记录不存在或已删除");}
    private static String text(Map<String,Object> data,String key){return text(data,key,"");}
    private static String text(Map<String,Object> data,String key,String fallback){return data.get(key)==null?fallback:data.get(key).toString();}
    private static String blank(String value){return value==null||value.isBlank()?null:value;}
    private static Long number(Object value){return value instanceof Number n?n.longValue():null;}
    private static Long nonnegative(Object value){Long n=number(value);return n==null||n<0?null:n;}
    private static Integer integer(Object value){return value instanceof Number n?n.intValue():null;}
    private static Long zero(Long value){return value==null?0L:value;}
    private static boolean bool(Map<String,Object> data,String key,boolean fallback){return data.get(key) instanceof Boolean b?b:fallback;}
    @SuppressWarnings("unchecked") private static Map<String,Object> object(Object value){return value instanceof Map<?,?>?(Map<String,Object>)value:Map.of();}
    private static List<String> strings(Object value){return value instanceof Collection<?> c?c.stream().map(Object::toString).toList():List.of();}
    private static String execution(String run,String ref){return run==null?Objects.toString(ref,""):run;}
    private String actualRun(String ref){return blank(ref)!=null&&mapper.findRun(ref)!=null?ref:null;}
    private static boolean terminal(String status){return Set.of("COMPLETED","FAILED","CANCELLED","INTERRUPTED").contains(status);}
    private Timestamp scheduleAt(Map<String,Object> data){String at=text(data,"at");if(at.isBlank())return null;try{return Timestamp.from(Instant.parse(at));}catch(DateTimeException ignored){return Timestamp.from(LocalDateTime.parse(at).atZone(ZoneId.of(text(data,"timeZone","Asia/Shanghai"))).toInstant());}}
    private String namespaceHash(Object namespace){try{return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(support.json(namespace).getBytes(StandardCharsets.UTF_8)));}catch(Exception error){throw new IllegalStateException("无法计算原生命名空间摘要",error);}}

    private void saveRunRelations(RunRow row,Map<String,Object> data,Map<String,String> revisions){
        mapper.clearRunAttachments(row.id);int ordinal=0;
        for(String file:new LinkedHashSet<>(strings(data.get("attachmentIds")))){RunAttachmentRow link=new RunAttachmentRow();relation(link,row);link.runId=row.id;link.fileId=file;link.ordinal=ordinal++;mapper.insertRunAttachment(link);mapper.updateRunAttachment(link);}
        mapper.clearRunResources(row.id);String workflowRevision=null;
        for(var entry:object(data.get("resources")).entrySet()){RunResourceRow link=new RunResourceRow();relation(link,row);link.runId=row.id;link.resourceId=entry.getKey();link.revisionId=revisions.get(entry.getKey());link.isEntry=row.entryResourceId.equals(link.resourceId);if(link.isEntry)workflowRevision=link.revisionId;mapper.insertRunResource(link);mapper.updateRunResource(link);}
        mapper.clearNodeRuns(row.id);
        Map<String,Object> snapshot=object(object(data.get("resources")).get(row.entryResourceId));
        Map<String,String> nodeTypes=new HashMap<>();Object definition=object(snapshot.get("config")).get("nodes");
        if(definition instanceof Collection<?> nodes)for(Object item:nodes){Map<String,Object> node=object(item);nodeTypes.put(text(node,"id"),text(node,"type"));}
        for(var entry:object(data.get("nodes")).entrySet()){
            Map<String,Object> state=object(entry.getValue());NodeRunRow node=new NodeRunRow();relation(node,row);node.runId=row.id;node.nodeId=entry.getKey();node.workflowRevisionId=workflowRevision;node.nodeType=nodeTypes.get(entry.getKey());node.nodeStatus=text(state,"status","PENDING");
            node.inputData=state.containsKey("input")?support.json(state.get("input")):null;node.outputData=state.containsKey("output")?support.json(state.get("output")):null;node.startedAt=support.timestamp(text(state,"startedAt"));node.finishedAt=support.timestamp(text(state,"finishedAt"));node.errorCode=blank(text(state,"errorCode"));node.errorType=blank(text(state,"errorType"));mapper.insertNodeRun(node);mapper.updateNodeRun(node);
        }
    }
    private Map<String,Map<String,Object>> snapshots(Object value){Map<String,Map<String,Object>> snapshots=new LinkedHashMap<>();object(value).forEach((id,data)->snapshots.put(id,object(data)));return snapshots;}
    private Map<String,Object> nodeStates(String runId){Map<String,Object> states=new LinkedHashMap<>();for(NodeRunRow row:mapper.listNodeRuns(runId)){Map<String,Object> state=new LinkedHashMap<>();state.put("status",row.nodeStatus);if(row.inputData!=null)state.put("input",support.value(row.inputData));if(row.outputData!=null)state.put("output",support.value(row.outputData));if(row.startedAt!=null)state.put("startedAt",support.instant(row.startedAt));if(row.finishedAt!=null)state.put("finishedAt",support.instant(row.finishedAt));if(row.errorCode!=null)state.put("errorCode",row.errorCode);if(row.errorType!=null)state.put("errorType",row.errorType);states.put(row.nodeId,state);}return states;}
    private Map<String,Object> runResources(String runId){Map<String,Object> result=new LinkedHashMap<>();for(RunResourceRow row:mapper.listRunResources(runId))result.put(row.resourceId,assets.getResourceVersion(row.revisionId).data());return result;}
    private void saveScheduleRelations(ScheduleRow row,Map<String,Object> data){
        Map<String,String> revisions=assets.resolveSnapshots(snapshots(data.get("resources")));
        mapper.clearScheduleResources(row.id);
        for(var entry:object(data.get("resources")).entrySet()){
            ScheduleResourceRow link=new ScheduleResourceRow();relation(link,row);
            // VALID 表示当前快照成员；父计划墓碑控制在线可见，不能让历史快照随父墓碑隐藏。
            // clear 后只恢复本次仍存在的成员，已移除的旧快照不会因父计划删除而复活。
            link.statusCd="VALID";
            link.scheduleId=row.id;link.resourceId=entry.getKey();link.revisionId=revisions.get(entry.getKey());
            mapper.insertScheduleResource(link);mapper.updateScheduleResource(link);
        }
    }
    private Map<String,Object> scheduleResources(String scheduleId){Map<String,Object> result=new LinkedHashMap<>();for(ScheduleResourceRow row:mapper.listScheduleResources(scheduleId))result.put(row.resourceId,assets.getResourceVersion(row.revisionId).data());return result;}
    private void saveScheduleTriggerRelations(ScheduleTriggerRow row,Map<String,Object> data){Map<String,String> revisions=assets.resolveSnapshots(snapshots(data.get("resources")));mapper.clearTriggerResources(row.id);for(var entry:object(data.get("resources")).entrySet()){TriggerResourceRow link=new TriggerResourceRow();relation(link,row);link.triggerId=row.id;link.resourceId=entry.getKey();link.revisionId=revisions.get(entry.getKey());mapper.insertTriggerResource(link);mapper.updateTriggerResource(link);}}
    private Map<String,Object> triggerResources(String triggerId){Map<String,Object> result=new LinkedHashMap<>();for(TriggerResourceRow row:mapper.listTriggerResources(triggerId))result.put(row.resourceId,assets.getResourceVersion(row.revisionId).data());return result;}
    private void saveAgentStateRelations(AgentStateRow row,Map<String,Object> data){mapper.clearAgentStateItems(row.id);int ordinal=0;for(String item:strings(data.get("items"))){AgentStateItemRow link=new AgentStateItemRow();relation(link,row);link.stateId=row.id;link.ordinal=ordinal++;link.itemJson=item;mapper.insertAgentStateItem(link);mapper.updateAgentStateItem(link);}}
    private void saveUsageRelations(UsageRow row,Map<String,Object> data){mapper.clearCallOrgs(row.id);int ordinal=0;for(String org:new LinkedHashSet<>(strings(data.get("orgIds")))){CallOrgRow link=new CallOrgRow();relation(link,row);link.callId=row.id;link.orgId=org;link.ordinal=ordinal++;mapper.insertCallOrg(link);mapper.updateCallOrg(link);}mapper.clearCallQuotas(row.id);for(String quota:new LinkedHashSet<>(strings(data.get("quotaIds")))){CallQuotaRow link=new CallQuotaRow();relation(link,row);link.callId=row.id;link.quotaId=quota;mapper.insertCallQuota(link);mapper.updateCallQuota(link);}}
}
