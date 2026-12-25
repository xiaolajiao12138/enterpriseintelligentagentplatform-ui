package com.shenzhenenergy.newplatform.runtime;

import com.shenzhenenergy.newplatform.core.ApiException;
import com.shenzhenenergy.newplatform.core.PageRequest;
import com.shenzhenenergy.newplatform.core.PageResult;
import com.shenzhenenergy.newplatform.core.RecordDocument;
import com.shenzhenenergy.newplatform.core.Values;
import com.shenzhenenergy.newplatform.identity.AccessService;
import com.shenzhenenergy.newplatform.identity.Actor;
import com.shenzhenenergy.newplatform.identity.ExecutionScope;
import com.shenzhenenergy.newplatform.identity.IdentityService;
import com.shenzhenenergy.newplatform.identity.KnowledgeAuthorization;
import com.shenzhenenergy.newplatform.knowledge.FileService;
import com.shenzhenenergy.newplatform.knowledge.KnowledgePolicy;
import com.shenzhenenergy.newplatform.knowledge.KnowledgePolicyService;
import com.shenzhenenergy.newplatform.persistence.runtime.RuntimeData;
import io.agentscope.core.util.JsonUtils;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.core.annotation.Order;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import reactor.core.scheduler.Scheduler;
import reactor.core.scheduler.Schedulers;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/** 持久 Run 协调器：执行订阅由服务持有，浏览器只读取有序事件；同会话串行且等待不占线程。 */
@Service
public final class RunService {
    static final String RUN="runtime-run", SESSION="runtime-session", EVENT="runtime-event", MESSAGE="runtime-message", INTERACTION="runtime-interaction";
    private static final Set<String> TERMINAL=Set.of("COMPLETED","FAILED","CANCELLED","INTERRUPTED");
    private static final String THINKING_ENABLED = "_thinkingEnabled";
    /** 空闲SSE连接每15秒发送无业务序号的注释，避免人工等待期间连接被代理回收。 */
    private static final long HEARTBEAT_NANOS=Duration.ofSeconds(15).toNanos();
    private static final Logger LOG=LoggerFactory.getLogger(RunService.class);
    private final RuntimeData records;private final AccessService access;private final IdentityService identity;
    private final AgentExecution agents;private final WorkflowEngine workflows;private final UsageService usage;private final FileService files;
    private final Scheduler workers;private final ConcurrentHashMap<String,SessionQueue> queues=new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String,Handle> active=new ConcurrentHashMap<>();
    private volatile boolean closing;
    private org.springframework.beans.factory.ObjectProvider<CreationService> creation;
    private KnowledgePolicyService knowledgePolicies;

    @org.springframework.beans.factory.annotation.Autowired
    void creationServices(org.springframework.beans.factory.ObjectProvider<CreationService> creation) { this.creation=creation; }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void knowledgePolicyService(KnowledgePolicyService knowledgePolicies) {
        this.knowledgePolicies = knowledgePolicies;
    }

    /** 配置有界工作池；阻塞持久化与模型回调均不占 WebFlux 事件循环。 */
    public RunService(RuntimeData records,AccessService access,IdentityService identity,AgentExecution agents,
            WorkflowEngine workflows,UsageService usage,FileService files,@Value("${platform.runtime.max-concurrent-runs:8}")int parallel,
            @Value("${platform.runtime.queue-capacity:256}")int capacity) {
        this.records=records;this.access=access;this.identity=identity;this.agents=agents;this.workflows=workflows;this.usage=usage;this.files=files;
        this.workers=Schedulers.newBoundedElastic(Math.max(1,parallel),Math.max(1,capacity),"platform-run");
    }

    /** 受理并持久化执行请求，相同会话 clientRequestId 始终返回同一 Run。 */
    public Map<String,Object> start(Actor actor,String sessionId,String resourceId,String input,List<String> attachmentIds,String clientRequestId) {
        return accept(actor,sessionId,resourceId,input,attachmentIds,clientRequestId,null);
    }

    /** 发布前调试冻结当前草稿，仍要求入口编辑权限并沿用同一执行/计量链路。 */
    public Map<String,Object> start(Actor actor,String sessionId,String resourceId,String input,List<String> attachments,String requestId,boolean debug) {
        return start(actor, sessionId, resourceId, input, attachments, requestId, debug, null);
    }

    private static boolean thinkingEnabled(Object result) {
        return !Boolean.FALSE.equals(AgentExecution.object(result).get(THINKING_ENABLED));
    }

    private static Map<String, Object> publicResult(Object result) {
        Map<String, Object> visible = RunKnowledgeContext.publicResult(result);
        visible.remove(THINKING_ENABLED);
        return visible;
    }

    /** 调度按保存的发布快照启动，身份仍在触发时重新读取，不保存浏览器凭证。 */
    public Map<String,Object> startScheduled(Actor actor,String scheduleId,String resourceId,String input,String triggerId,
            Map<String,Map<String,Object>> frozenResources) {
        String sessionId="schedule-"+triggerId;
        records.locked("runtime:session:"+sessionId,()-> {
            if(records.findSession(sessionId).isEmpty())records.createSession(sessionId,actor.userId(),resourceId,
                    Map.of("id",sessionId,"title","计划执行 "+scheduleId,"agentId",resourceId,"createdAt",Instant.now().toString()));
            return null;
        });
        return accept(actor,sessionId,resourceId,input,List.of(),triggerId,frozenResources);
    }

    private Map<String,Object> accept(Actor actor,String sessionId,String requested,String input,List<String> attachments,String requestId,
            Map<String,Map<String,Object>> frozen) {
        return accept(actor,sessionId,requested,input,attachments,requestId,frozen,frozen==null?"STANDARD":"FROZEN",Map.of());
    }

    public Map<String,Object> startCreation(Actor actor,String sessionId,String resourceId,String input,List<String> attachments,String requestId,Map<String,Object> context) {
        if(actor.apiKey())throw new ApiException(403,"PERMISSION_DENIED","开放 Key 不支持资源创建");
        if(!Set.of("resourceType").containsAll(context.keySet())||(!context.isEmpty()&&!CreationPlan.TYPES.contains(UsageService.text(context,"resourceType"))))throw new ApiException(422,"VALIDATION_FAILED","创建上下文无效");
        return accept(actor,sessionId,resourceId,input,attachments,requestId,null,CreationProtocol.MODE,context);
    }

    /**
     * 项目编码是显式检索选择，服务端仍按当前授权和冻结依赖解析唯一目标库。
     */
    public Map<String, Object> start(Actor actor, String sessionId, String resourceId, String input, List<String> attachments, String requestId, boolean debug, String projectId) {
        return start(actor, sessionId, resourceId, input, attachments, requestId, debug, projectId, true);
    }

    /**
     * 同一 Run 的模型调用沿用受理时选定的深度思考模式。
     */
    public Map<String, Object> start(Actor actor, String sessionId, String resourceId, String input, List<String> attachments,
                                     String requestId, boolean debug, String projectId, boolean thinkingEnabled) {
        Map<String, Map<String, Object>> frozen = debug ? access.diagnosticScope(actor, Values.id(), resourceId).resources() : null;
        return accept(actor, sessionId, resourceId, input, attachments, requestId, frozen,
                debug ? "FROZEN" : "STANDARD", Map.of(), projectId, thinkingEnabled);
    }

    private Map<String,Object> accept(Actor actor,String sessionId,String requested,String input,List<String> attachments,String requestId,
            Map<String,Map<String,Object>> frozen,String mode,Map<String,Object> context) {
        return accept(actor, sessionId, requested, input, attachments, requestId, frozen, mode, context, null, true);
    }

    /** 新建本人会话，Agent 为空时允许用户随后选择入口资源。 */
    public Map<String,Object> createSession(Actor actor,String title,String agentId) {
        // 维护者可为草稿创建调试会话，实际Run仍分别验证EDIT或USE。
        if(agentId!=null&&!agentId.isBlank()&&!access.can(actor,agentId,"USE"))access.require(actor,agentId,"EDIT");
        String id=Values.id();return records.createSession(id,actor.userId(),agentId,
                Map.of("id",id,"title",title==null||title.isBlank()?"新会话":title,"agentId",agentId==null?"":agentId,"createdAt",Instant.now().toString())).data();
    }

    /** 列出本人会话，管理员也不自动读取其他用户对话。 */
    public List<Map<String,Object>> sessions(Actor actor) {
        List<Map<String,Object>> rows=new ArrayList<>();Instant before=null;String beforeId=null;
        for(;;){List<RecordDocument> page=records.querySessions(actor.userId(),before,beforeId,500);page.forEach(row->rows.add(row.data()));if(page.size()<500)return rows;RecordDocument last=page.get(page.size()-1);before=Instant.parse(last.updatedAt());beforeId=last.id();}
    }

    /** 按本人、文本及最近实际入口分页查询目录；无参数调用保留旧数组与排序。 */
    public Object sessions(Actor actor,PageRequest page,String q,String kind,String resourceId,boolean pinnedFirst){
        if(page==null&&(q==null||q.isBlank())&&(kind==null||kind.isBlank())&&(resourceId==null||resourceId.isBlank()))return sessions(actor);
        var query=new com.shenzhenenergy.newplatform.persistence.runtime.RuntimeRows.ListQuery(actor.userId(),q,page);
        query.kind=kind;query.resourceId=resourceId;query.pinnedFirst=pinnedFirst;
        List<Map<String,Object>> items=records.pageSessions(query).stream().map(RecordDocument::data).toList();
        return page==null?items:PageResult.of(page,items,records.countSessions(query));
    }

    /** 精确读取本人会话目录，最近入口与活动时间和分页目录保持同一口径。 */
    public Map<String,Object> session(Actor actor,String id){
        owned(records.getSession(id),actor);
        var query=new com.shenzhenenergy.newplatform.persistence.runtime.RuntimeRows.ListQuery(actor.userId(),null,new PageRequest(1,1));
        query.sessionId=id;
        // 直接复用轻量目录投影，不为会话标题和活动时间装配资源快照、附件或节点正文。
        return records.pageSessions(query).stream().findFirst().map(RecordDocument::data)
                .orElseThrow(()->new ApiException(404,"NOT_FOUND","会话不存在或已删除"));
    }

    /** 按时间及稳定ID读取本人会话消息。 */
    public List<Map<String,Object>> messages(Actor actor,String sessionId) {
        owned(records.getSession(sessionId),actor);
        return new ChatHistoryService(records,files).messages(actor,sessionId);
    }

    /** 删除会话只影响历史可见性，保留独立计量与审计；进行中的执行先显式取消。 */
    public void deleteSession(Actor actor,String sessionId) {
        owned(records.getSession(sessionId),actor);
        records.listRunsBySession(sessionId).stream().filter(d->!terminal(d.data())).forEach(d->cancel(actor,d.id()));
        records.deleteSession(sessionId);
    }

    /** 列出当前用户的 Run 快照。 */
    public List<Map<String,Object>> runs(Actor actor) {
        List<Map<String,Object>> rows=new ArrayList<>();for(int offset=0;;offset+=500){List<RecordDocument> page=records.queryRuns(actor.userId(),null,null,null,500,offset);page.forEach(row->rows.add(publicRun(row)));if(page.size()<500)return rows;}
    }

    /** 页面运行按会话、资源、状态和文本在SQL筛选后读取一页，不影响Run生命周期。 */
    public Object runs(Actor actor,PageRequest page,String q,String resourceId,String sessionId,String status,String kind){
        if(page==null&&(q==null||q.isBlank())&&(resourceId==null||resourceId.isBlank())&&(sessionId==null||sessionId.isBlank())&&(status==null||status.isBlank())&&(kind==null||kind.isBlank()))return runs(actor);
        var query=new com.shenzhenenergy.newplatform.persistence.runtime.RuntimeRows.ListQuery(actor.userId(),q,page);
        query.resourceId=resourceId;query.sessionId=sessionId;query.status=status;query.kind=kind;
        List<Map<String,Object>> items=records.pageRuns(query).stream().map(this::publicRun).toList();
        return page==null?items:PageResult.of(page,items,records.countRuns(query));
    }

    /** 读取一致快照与序号；内部依赖配置快照不通过此接口泄露。 */
    public Map<String,Object> run(Actor actor,String id) {return publicRun(owned(records.getRun(id),actor));}
    RecordDocument agUiRun(Actor actor,String id){var run=owned(records.getRun(id),actor);if(actor.apiKey())throw new ApiException(403,"PERMISSION_DENIED","开放 Key 不支持创建协议");if(!CreationProtocol.MODE.equals(run.data().get("executionMode")))throw new ApiException(409,"TRANSPORT_MISMATCH","该运行使用原平台事件流");return run;}

    public Map<String,Object> request(Actor actor,String sessionId,String key) {
        owned(records.getSession(sessionId),actor);
        return records.findRunByClientRequest(sessionId,key).map(record->Map.<String,Object>of("accepted",true,"businessRunId",record.id(),"executionMode",record.data().get("executionMode"),"status",record.data().get("status"),"transport",CreationProtocol.MODE.equals(record.data().get("executionMode"))?"AG_UI":"PLATFORM")).orElse(Map.of("accepted",false));
    }

    Map<String,Object> createContinuation(Actor actor,RecordDocument source,String key,Map<String,Object> link) {
        String id=Values.id(),session=UsageService.text(source.data(),"sessionId");
        var initial = access.scope(actor, id, source.resourceId());
        var authorization = knowledgeAuthorization(actor, initial.resources());
        var scope = new ExecutionScope(actor, id, source.resourceId(), initial.resources(), authorization);
        access.requireUse(scope, source.resourceId());
        var data=new LinkedHashMap<String,Object>();
        data.put("id",id);data.put("runId",id);data.put("sessionId",session);data.put("resourceId",source.resourceId());
        data.put("userId",actor.userId());data.put("requestId",actor.requestId());data.put("apiKeyId","");data.put("clientRequestId",key);
        data.put("input","重新预览未完成项（尚未确认保存）");data.put("attachmentIds",List.of());data.put("executionMode",CreationProtocol.MODE);
        data.put("status", "QUEUED");
        data.put("sequence", 0L);
        data.put("acceptedAt", Instant.now().toString());
        data.put("resources", scope.resources());
        data.put("nodes", Map.of());
        data.put("waitingInteractions", List.of());
        data.put("result", Map.of("creationLink", link, RunKnowledgeContext.KEY, new RunKnowledgeContext(authorization, "", "").data()));
        records.createRun(id,actor.userId(),source.resourceId(),data);
        saveMessage(actor.userId(),session,id,"user",UsageService.text(data,"input"));
        emit(id,"run.accepted",Map.of("status","QUEUED","resourceId",source.resourceId(),"creationLink",link));
        return publicRun(records.getRun(id));
    }

    void enqueueCreation(String id) {
        String session=UsageService.text(records.getRun(id).data(),"sessionId");
        SessionQueue queue=queues.computeIfAbsent(session,key->new SessionQueue());
        synchronized(queue){if(!id.equals(queue.current)&&!queue.pending.contains(id))queue.pending.add(id);dispatch(session,queue);}
    }

    void resumeCreation(String id) { workers.schedule(()->execute(id)); }

    /** 增量观察持久事件，关闭观察连接不会取消执行；终态且已追平游标后结束连接。 */
    public Flux<ServerSentEvent<Map<String,Object>>> events(Actor actor,String runId,long after) {
        return Flux.defer(()-> {
            owned(records.getRun(runId),actor);AtomicLong cursor=new AtomicLong(Math.max(0,after)),lastFrame=new AtomicLong(System.nanoTime());
            return Flux.interval(Duration.ZERO,Duration.ofMillis(250)).concatMap(tick->Mono.fromCallable(()-> {
                Map<String,Object> snapshot=owned(records.getRun(runId),actor).data();
                List<Map<String,Object>> events=records.listEventsAfter(runId,cursor.get(),500).stream()
                        .map(RecordDocument::data).sorted(Comparator.comparingLong(d->UsageService.num(d,"sequence",0))).toList();
                if(!events.isEmpty())cursor.set(UsageService.num(events.get(events.size()-1),"sequence",cursor.get()));
                return new Batch(events,terminal(snapshot)&&cursor.get()>=UsageService.num(snapshot,"sequence",0));
            }).subscribeOn(workers)).takeUntil(Batch::done).concatMapIterable(batch->{
                List<ServerSentEvent<Map<String,Object>>> frames=new ArrayList<>();
                batch.items().forEach(d->frames.add(ServerSentEvent.<Map<String,Object>>builder(d).id(d.get("eventId").toString()).event(d.get("type").toString()).build()));
                long now=System.nanoTime();
                // 复用观察轮询，心跳不写数据库、不推进sequence，也不持有后台执行订阅。
                if(frames.isEmpty()&&!batch.done()&&now-lastFrame.get()>=HEARTBEAT_NANOS)frames.add(ServerSentEvent.<Map<String,Object>>builder().comment("keepalive").build());
                if(!frames.isEmpty())lastFrame.set(now);
                return frames;
            });
        }).subscribeOn(workers);
    }

    /** 显式取消传递到原生模型订阅，真实释放后才记录终态；已终结操作幂等。 */
    public void cancel(Actor actor,String id) {
        owned(records.getRun(id),actor);AtomicBoolean terminalNow=new AtomicBoolean();
        records.locked("runtime:run:"+id,()-> {
            RecordDocument r=records.getRun(id);if(terminal(r.data()))return null;
            Map<String,Object> d=new LinkedHashMap<>(r.data());d.put("cancelRequested",true);records.saveRun(id,r.ownerId(),r.resourceId(),d);
            terminalNow.set(!active.containsKey(id));return null;
        });
        Handle h=active.get(id);
        if(h!=null){h.cancelled.set(true);h.stop.tryEmitValue(true);}else if(terminalNow.get()){finish(id,"CANCELLED",Map.of(),null);release(id);}
    }

    /** 幂等提交人工响应；同一个交互只接受第一次响应，随后恢复已保存的固定流程。 */
    public Map<String,Object> respond(Actor actor,String interactionId,Object response,String clientRequestId) {
        if(clientRequestId==null||clientRequestId.isBlank())throw new ApiException(400,"VALIDATION_FAILED","clientRequestId不能为空");
        RecordDocument interaction=owned(records.getInteraction(interactionId),actor);String runId=UsageService.text(interaction.data(),"runId");
        if(CreationProtocol.MODE.equals(records.getRun(runId).data().get("executionMode"))&&UsageService.text(interaction.data(),"nodeId").startsWith("creation:"))return creation.getObject().respond(actor,interactionId,response,clientRequestId);
        AtomicBoolean resume=new AtomicBoolean();
        Map<String,Object> result=records.locked("runtime:run:"+runId,()-> {
            RecordDocument i=records.getInteraction(interactionId);if("RESPONDED".equals(i.data().get("status")))return Map.<String,Object>of("interactionId",interactionId,"runId",runId,"status","ALREADY_ACCEPTED");
            RecordDocument r=records.getRun(runId);if(terminal(r.data()))throw new ApiException(409,"RUN_TERMINATED","运行已经终结，不能继续");
            Map<String,Object> data=new LinkedHashMap<>(i.data());data.put("response",response==null?"":response);data.put("clientRequestId",clientRequestId);data.put("status","RESPONDED");data.put("respondedAt",Instant.now().toString());
            records.saveInteraction(interactionId,actor.userId(),runId,data);
            Map<String,Object> run=new LinkedHashMap<>(r.data()),nodes=new LinkedHashMap<>(AgentExecution.object(run.get("nodes")));
            String nodeId=UsageService.text(data,"nodeId");Map<String,Object> node=new LinkedHashMap<>(AgentExecution.object(nodes.get(nodeId)));node.put("status","PENDING");nodes.put(nodeId,node);run.put("nodes",nodes);
            List<String> waiting=new ArrayList<>(UsageService.strings(run.get("waitingInteractions")));waiting.remove(interactionId);run.put("waitingInteractions",waiting);
            // 只有当前执行已退出并且没有其他待填节点时，才新建推进订阅，避免双推进。
            if("WAITING_INPUT".equals(run.get("status"))){run.put("status","QUEUED");resume.set(true);}
            records.saveRun(runId,r.ownerId(),r.resourceId(),run);emit(runId,"interaction.responded",Map.of("interactionId",interactionId,"nodeId",nodeId));
            return Map.<String,Object>of("interactionId",interactionId,"runId",runId,"status","ACCEPTED");
        });
        if(resume.get())workers.schedule(()->execute(runId));
        return result;
    }

    /** 服务启动时仅中断旧的活动任务；保留 WAITING_INPUT 供用户响应恢复，绝不自动重放副作用。 */
    @EventListener(ApplicationReadyEvent.class)
    @Order(0)
    public void interruptPreviousProcess() {
        records.listNonterminalRuns().stream().forEach(d->{finish(d.id(),"INTERRUPTED",Map.of(),"SERVICE_RESTART");cleanup(d.id());});
        // 保留等待Run的单会话占位；用户响应后复用原节点和快照继续推进。
        records.listWaitingRuns().forEach(run->{String session=UsageService.text(run.data(),"sessionId");SessionQueue queue=queues.computeIfAbsent(session,key->new SessionQueue());synchronized(queue){queue.current=run.id();}});
        records.listReservedUsages().stream().forEach(d->usage.failed(d.id(),"SERVICE_RESTART"));
    }

    /** 可配置的人工作业超时由持久时间扫描推进，默认没有超时，不为等待保留执行线程。 */
    @Scheduled(fixedDelayString="${platform.interactions.poll-ms:1000}")
    public void expireInteractions(){
        if(closing)return;
        for(RecordDocument candidate:records.listExpiredInteractions(Instant.now())){
            if(!"WAITING".equals(candidate.data().get("status"))||UsageService.text(candidate.data(),"expiresAt").isBlank())continue;
            if(Instant.parse(UsageService.text(candidate.data(),"expiresAt")).isAfter(Instant.now()))continue;
            String runId=candidate.resourceId();AtomicBoolean expired=new AtomicBoolean();
            records.locked("runtime:run:"+runId,()->{RecordDocument current=records.getInteraction(candidate.id());if(!"WAITING".equals(current.data().get("status")))return null;Map<String,Object> d=new LinkedHashMap<>(current.data());d.put("status","TIMEOUT");records.saveInteraction(current.id(),current.ownerId(),runId,d);finish(runId,"FAILED",Map.of(),"INTERACTION_TIMEOUT");expired.set(true);return null;});
            if(expired.get()){Handle handle=active.get(runId);if(handle!=null)handle.stop.tryEmitValue(true);else release(runId);}
        }
    }

    /** 停机取消当前进程持有的订阅并保存中断，保留已生成文件、事件及独立账本。 */
    @PreDestroy public void shutdown() {
        closing=true;active.forEach((id,h)->{h.stop.tryEmitValue(true);if(h.subscription.get()!=null)h.subscription.get().dispose();});
        records.listNonterminalRuns().stream().forEach(d->{finish(d.id(),"INTERRUPTED",Map.of(),"SERVICE_SHUTDOWN");cleanup(d.id());});
        workers.dispose();
    }

    private Map<String, Object> accept(Actor actor, String sessionId, String requested, String input, List<String> attachments, String requestId,
                                       Map<String, Map<String, Object>> frozen, String mode, Map<String, Object> context,
                                       String projectId, boolean thinkingEnabled) {
        if(closing)throw new ApiException(503,"SERVICE_STOPPING","服务正在退出");
        if(requestId==null||requestId.isBlank())throw new ApiException(400,"VALIDATION_FAILED","clientRequestId不能为空");
        String selectedProject = projectId == null ? "" : projectId.trim();
        RecordDocument session=owned(records.getSession(sessionId),actor);
        String resourceId=requested==null||requested.isBlank()?UsageService.text(session.data(),"agentId"):requested;
        SessionQueue queue=queues.computeIfAbsent(sessionId,k->new SessionQueue());
        synchronized(queue) {
            AtomicBoolean created=new AtomicBoolean();
            Map<String,Object> accepted=records.locked("runtime:session:"+sessionId,()-> {
                Optional<RecordDocument> existing=records.findRunByClientRequest(sessionId,requestId);
                if(existing.isPresent()) {
                    var previous=existing.get().data();
                    var oldContext=AgentExecution.object(AgentExecution.object(previous.get("result")).get("creationRequest"));
                    if(!Objects.equals(previous.get("resourceId"),resourceId)||!Objects.equals(previous.get("input"),input==null?"":input)
                            ||!UsageService.strings(previous.get("attachmentIds")).equals(attachments==null?List.of():attachments)
                            || !mode.equals(previous.get("executionMode")) || !context.equals(AgentExecution.object(oldContext.get("context")))
                            || !selectedProject.equals(RunKnowledgeContext.fromResult(previous.get("result")).projectId())
                            || thinkingEnabled != thinkingEnabled(previous.get("result")))
                        throw new ApiException(409, "ACTION_CONFLICT", "请求键已用于不同内容或模式");
                    return publicRun(existing.get());
                }
                String id = Values.id();
                ExecutionScope initial = frozen == null ? access.scope(actor, id, resourceId) : new ExecutionScope(actor, id, resourceId, frozen);
                KnowledgeAuthorization authorization = knowledgeAuthorization(actor, initial.resources());
                RunKnowledgeContext knowledgeContext = RunKnowledgeContext.select(authorization, initial.resources(), selectedProject);
                ExecutionScope scope = new ExecutionScope(actor, id, resourceId, initial.resources(), authorization,
                        knowledgeContext.resourceId(), thinkingEnabled);
                access.requireUse(scope,resourceId);Map<String,Object> entry=scope.resources().get(resourceId);
                if (!knowledgeContext.resourceId().isBlank()) access.requireUse(scope, knowledgeContext.resourceId());
                if(CreationProtocol.MODE.equals(mode)&&!"MODEL".equals(entry.get("type")))throw new ApiException(422,"VALIDATION_FAILED","问答与创建必须选择已发布模型");
                if(!Set.of("AGENT","WORKFLOW","MODEL","SKILL").contains(UsageService.text(entry,"type")))throw new ApiException(400,"VALIDATION_FAILED","运行入口必须为Agent、流程、模型或Skill");
                if("WORKFLOW".equals(entry.get("type")))workflows.validate(AgentExecution.object(entry.get("config")));
                // 受理与执行均校验同一冻结版本，错误输入不会进入排队或产生模型费用。
                if("AGENT".equals(entry.get("type")))PromptTemplate.input(input==null?"":input,AgentExecution.object(entry.get("config")));
                Map<String,Object> d=new LinkedHashMap<>();d.put("id",id);d.put("runId",id);d.put("sessionId",sessionId);d.put("resourceId",resourceId);
                // HTTP关联与客户端幂等键分开存储，后台执行始终恢复Key独立身份。
                d.put("apiKeyId",actor.apiKeyId());d.put("requestId",actor.requestId());
                d.put("input",input==null?"":input);d.put("attachmentIds",attachments==null?List.of():List.copyOf(attachments));d.put("clientRequestId",requestId);
                d.put("executionMode",mode);d.put("status","QUEUED");d.put("sequence",0L);d.put("acceptedAt",Instant.now().toString());d.put("userId",actor.userId());
                d.put("resources", scope.resources());
                d.put("nodes", new LinkedHashMap<>());
                d.put("waitingInteractions", List.of());
                Map<String, Object> initialResult = new LinkedHashMap<>();
                initialResult.put(RunKnowledgeContext.KEY, knowledgeContext.data());
                initialResult.put(THINKING_ENABLED, thinkingEnabled);
                if (CreationProtocol.MODE.equals(mode))
                    initialResult.put("creationRequest", Map.of("context", context));
                d.put("result", initialResult);
                // 幂等命中已提前返回；新引用与个人文件删除共用目录锁，并随当前会话事务一同提交。
                // 版本快照及输入准备在加附件锁前完成，锁内只写Run、消息和受理事件，不执行存储或模型IO。
                return files.withAttachmentReferences(actor,UsageService.strings(d.get("attachmentIds")),()-> {
                    records.createRun(id,actor.userId(),resourceId,d);
                    saveMessage(actor.userId(),sessionId,id,"user",input==null ? "" : input);
                    Map<String, Object> acceptedPayload = new LinkedHashMap<>(Map.of("status", "QUEUED", "resourceId", resourceId));
                    if (!knowledgeContext.projectId().isBlank()) {
                        acceptedPayload.put("projectId", knowledgeContext.projectId());
                        acceptedPayload.put("projectKnowledgeResourceId", knowledgeContext.resourceId());
                    }
                    emit(id, "run.accepted", acceptedPayload);
                    created.set(true);
                    return publicRun(records.getRun(id));
                });
            });
            if (created.get()) {
                String id = accepted.get("id").toString();
                LOG.info("run_accepted runId={} requestId={} resourceId={} thinkingEnabled={}",
                        id, actor.requestId(), resourceId, thinkingEnabled);
                queue.pending.add(id);
                dispatch(sessionId, queue);
            }
            return accepted;
        }
    }

    private Optional<Object> interaction(RecordDocument run,ExecutionScope scope,String node,Map<String,Object> cfg) {
        String id=PgAgentStateStore.key(scope.runId(),node);
        return records.locked("runtime:run:"+scope.runId(),()-> {
            Optional<RecordDocument> existing=records.findInteraction(id);
            if(existing.isPresent()) {
                if("RESPONDED".equals(existing.get().data().get("status")))return Optional.ofNullable(existing.get().data().get("response"));
                return Optional.empty();
            }
            Map<String,Object> d=new LinkedHashMap<>(cfg);d.put("id",id);d.put("interactionId",id);d.put("runId",scope.runId());d.put("nodeId",node);d.put("status","WAITING");d.put("createdAt",Instant.now().toString());
            if(UsageService.num(cfg,"timeoutSeconds",0)>0)d.put("expiresAt",Instant.now().plusSeconds(UsageService.num(cfg,"timeoutSeconds",0)).toString());
            records.createInteraction(id,scope.actor().userId(),scope.runId(),d);
            mutate(scope.runId(),r->{List<String> ids=new ArrayList<>(UsageService.strings(r.get("waitingInteractions")));ids.add(id);r.put("waitingInteractions",ids);});
            Map<String,Object> payload=new LinkedHashMap<>(d);payload.putIfAbsent("prompt","请补充流程所需输入");emit(scope.runId(),"interaction.required",payload);
            notification(scope.actor().userId(),scope.runId(),"需要人工输入",UsageService.text(payload,"prompt"));return Optional.empty();
        });
    }

    void emit(String id,String type,Map<String,Object> payload) {
        records.locked("runtime:run:"+id,()-> {
            RecordDocument r=records.getRun(id);Map<String,Object> d=new LinkedHashMap<>(r.data());
            if(terminal(d)&&!Set.of("run.completed","run.cancelled","run.interrupted","run.failed").contains(type))return null;
            long seq=UsageService.num(d,"sequence",0)+1;String eventId=id+":"+seq;
            Map<String,Object> e=new LinkedHashMap<>();e.put("eventId",eventId);e.put("runId",id);e.put("sessionId",d.get("sessionId"));e.put("sequence",seq);e.put("type",type);e.put("timestamp",Instant.now().toString());e.put("payload",payload);
            records.createEvent(eventId,r.ownerId(),id,e);d.put("sequence",seq);d.put("updatedAt",e.get("timestamp"));records.saveRun(id,r.ownerId(),r.resourceId(),d);return null;
        });
    }

    void notification(String owner,String runId,String title,String content) {
        if(closing)return;
        // 通知使用独立短事务，旁路失败不能回滚已经完成的Run或人工等待对象。
        try{workers.schedule(()->{try{String id=Values.id();records.createNotification(id,owner,runId,Map.of("id",id,"runId",runId,"title",title,"content",content,"read",false,"createdAt",Instant.now().toString()));}catch(RuntimeException error){LOG.warn("站内通知保存失败 runId={} errorType={} reason={}",runId,error.getClass().getSimpleName(),error.getMessage(),error);}});}
        catch(RejectedExecutionException error){LOG.warn("站内通知队列已满 runId={} errorType={} reason={}",runId,error.getClass().getSimpleName(),error.getMessage(),error);}
    }

    private void finish(String id,String desired,Map<String,Object> result,String error) {
        if(CreationProtocol.MODE.equals(records.getRun(id).data().get("executionMode"))) {
            creation.getObject().finishLocked(id,()->{finishStored(id,desired,result,error);return null;});
        } else finishStored(id,desired,result,error);
    }

    private void execute(String id) {
        if(closing)return;
        Handle handle=new Handle();if(active.putIfAbsent(id,handle)!=null)return;
        Mono<WorkflowEngine.Outcome> work=Mono.defer(()-> {
            RecordDocument run=records.getRun(id);if(terminal(run.data()))return Mono.error(new CancellationException());
            if(Boolean.TRUE.equals(run.data().get("cancelRequested")))return Mono.error(new CancellationException());
            Actor actor=identity.actor(run.ownerId()).withRequest(UsageService.text(run.data(),"requestId"));String resource=run.resourceId();
            identity.requireApiKeyEndpoint(actor,"POST","/api/sessions/_/runs");
                    Object storedResult = run.data().get("result");
                    RunKnowledgeContext knowledgeContext = RunKnowledgeContext.fromResult(storedResult);
                    ExecutionScope scope = new ExecutionScope(actor, id, resource, resources(run.data().get("resources")),
                            knowledgeContext.authorization(), knowledgeContext.resourceId(), thinkingEnabled(storedResult));
                    access.requireUse(scope, resource);
            mutate(id,d->{d.put("status","RUNNING");d.putIfAbsent("startedAt",Instant.now().toString());});emit(id,"run.started",Map.of("status","RUNNING"));
            Map<String,Object> entry=scope.resources().get(resource);String input=UsageService.text(run.data(),"input");
            if(CreationProtocol.MODE.equals(run.data().get("executionMode")))return creation.getObject().execute(run,scope);
            if("WORKFLOW".equals(entry.get("type"))) {
                Map<String,Object> state=new LinkedHashMap<>(AgentExecution.object(run.data().get("nodes")));
                return workflows.execute(scope,AgentExecution.object(entry.get("config")),input,state,
                        nodes->mutate(id,d->d.put("nodes",copy(nodes))),(type,payload)->emit(id,type,payload),
                        (node,cfg)->interaction(run,scope,node,cfg));
            }
            // 普通模型由 AgentExecution 固定状态命名空间，专属入口仍沿用原资源隔离。
            return agents.execute(scope,resource,"MODEL".equals(entry.get("type"))?UsageService.text(run.data(),"sessionId"):UsageService.text(run.data(),"sessionId")+":"+resource,input,
                    UsageService.strings(run.data().get("attachmentIds")),"MODEL".equals(entry.get("type")),(type,payload)->emit(id,type,payload))
                    .map(result->new WorkflowEngine.Outcome(result,false));
        }).subscribeOn(workers).takeUntilOther(handle.stop.asMono().publishOn(workers))
                .switchIfEmpty(Mono.error(new CancellationException()))
                .publishOn(workers).doFinally(signal-> {
                    active.remove(id,handle);RecordDocument r=records.getRun(id);
                    if(terminal(r.data()))release(id);
                    else if("QUEUED".equals(r.data().get("status"))&&!closing)workers.schedule(()->execute(id));
                });
        handle.subscription.set(work.subscribe(outcome-> {
            if(outcome.waiting())prepareWait(id);
            else finish(id,"COMPLETED",outcome.result(),null);
        },error->{
            String status=closing?"INTERRUPTED":error instanceof CancellationException?"CANCELLED":"FAILED";
            String code=error instanceof ApiException api?api.code():error instanceof CancellationException?"CANCELLED":error.getClass().getSimpleName();
            // 仅记录运行标识和异常诊断，不记录用户输入、完整prompt或模型正文。
            if(!(error instanceof CancellationException))LOG.warn("运行执行失败 runId={} stage=EXECUTE errorCode={} errorType={} reason={} traceId={}",id,code,error.getClass().getSimpleName(),error.getMessage(),id,error);
            finish(id,status,Map.of(),code);
        }));
    }

    private void mutate(String id,java.util.function.Consumer<Map<String,Object>> action) {
        records.locked("runtime:run:"+id,()-> {RecordDocument r=records.getRun(id);if(terminal(r.data()))return null;Map<String,Object> d=new LinkedHashMap<>(r.data());action.accept(d);records.saveRun(id,r.ownerId(),r.resourceId(),d);return null;});
    }
    private void prepareWait(String id){
        mutate(id,d->{
            if(CreationProtocol.MODE.equals(d.get("executionMode"))){d.put("status",creation.getObject().readyToResume(id)?"QUEUED":"WAITING_INPUT");return;}
            Map<String,Object> nodes=new LinkedHashMap<>(AgentExecution.object(d.get("nodes")));boolean received=false;
            for(RecordDocument i:records.listInteractionsByRun(id))if("RESPONDED".equals(i.data().get("status"))){
                String nodeId=UsageService.text(i.data(),"nodeId");Map<String,Object> node=new LinkedHashMap<>(AgentExecution.object(nodes.get(nodeId)));
                if(Set.of("WAITING_INPUT","PENDING").contains(UsageService.text(node,"status"))){node.put("status","PENDING");nodes.put(nodeId,node);received=true;}
            }
            // 响应可能先于等待订阅退出；在同一运行键锁内检查，避免响应已经落盘却永远等待。
            d.put("nodes",nodes);d.put("status",received?"QUEUED":"WAITING_INPUT");
        });
    }
    private void saveMessage(String owner,String session,String run,String role,String content){String id=Values.id();records.createMessage(id,owner,session,Map.of("id",id,"runId",run,"sessionId",session,"role",role,"content",content,"createdAt",Instant.now().toString()));}
    private RecordDocument owned(RecordDocument d,Actor actor){access.requireOwner(actor,d.ownerId());
        return d;
    }

    private void finishStored(String id,String desired,Map<String,Object> result,String error) {
        records.locked("runtime:run:"+id,()-> {
            RecordDocument record=records.getRun(id);if(terminal(record.data()))return null;
            Map<String,Object> d=new LinkedHashMap<>(record.data());String status=Boolean.TRUE.equals(d.get("cancelRequested"))?"CANCELLED":desired;
            Map<String,Object> savedResult=new LinkedHashMap<>(CreationProtocol.MODE.equals(d.get("executionMode"))?AgentExecution.object(d.get("result")):Map.of());savedResult.putAll(result);
            if(CreationProtocol.MODE.equals(d.get("executionMode")))savedResult=creation.getObject().freeze(record,status,savedResult, error);
            // 授权与选择由受理端生成，终态和模型结果不能覆盖；旧Run缺省保持无项目上下文。
            Object knowledgeContext = AgentExecution.object(d.get("result")).get(RunKnowledgeContext.KEY);
            savedResult.remove(RunKnowledgeContext.KEY);
            if (knowledgeContext != null) savedResult.put(RunKnowledgeContext.KEY, knowledgeContext);
            savedResult.put(THINKING_ENABLED, thinkingEnabled(d.get("result")));
            // 失败、停止和中断保留已持久化的主入口增量；不读取完整轨迹，也不把部分回答当成功。
            if(!savedResult.containsKey("text")&&!"COMPLETED".equals(status)){
                var row=new com.shenzhenenergy.newplatform.persistence.runtime.RuntimeRows.ChatRunRow();row.id=id;row.resourceId=record.resourceId();
                String partial=ChatHistoryService.partialText(List.of(row),records.chatDeltas(record.ownerId(),UsageService.text(d,"sessionId"),List.of(id))).getOrDefault(id,"");
                if(!partial.isEmpty())savedResult.put("text",partial);
            }
            d.put("status",status);d.put("finishedAt",Instant.now().toString());d.put("result",savedResult);d.put("errorCode",error==null?"":error);
            d.put("waitingInteractions",List.of());
            records.saveRun(id,record.ownerId(),record.resourceId(), d);
            Map<String, Object> visibleResult = publicResult(savedResult);
            saveMessage(record.ownerId(), UsageService.text(d, "sessionId"), id, "assistant", UsageService.text(visibleResult, "text", "COMPLETED".equals(status) ? JsonUtils.getJsonCodec().toJson(visibleResult):""));
            String kind=switch(status){case "COMPLETED"->"run.completed";case "CANCELLED"->"run.cancelled";case "INTERRUPTED"->"run.interrupted";default->"run.failed";
            };
            emit(id, kind, Map.of("status", status, "result", visibleResult, "code", error == null?"":error));
            notification(record.ownerId(),id,"运行"+status,"运行已结束，可查看执行记录");return null;
        });
    }

    private Map<String, Object> publicRun(RecordDocument r) {
        Map<String, Object> d = new LinkedHashMap<>(r.data());
        d.remove("resources");
        d.remove("clientRequestId");
        RunKnowledgeContext context = RunKnowledgeContext.fromResult(d.get("result"));
        if (!context.projectId().isBlank()) {
            d.put("projectId", context.projectId());
            d.put("projectKnowledgeResourceId", context.resourceId());
        }
        Map<String, Object> content = publicResult(d.get("result"));
        if (CreationProtocol.MODE.equals(d.get("executionMode")) && creation != null && content.get("creation") instanceof Map<?, ?> value)
            content.put("creation", creation.getObject().visibleCreation(identity.actor(r.ownerId()), AgentExecution.object(value)));
        d.put("result", content);
        return d;
    }
    private void dispatch(String session,SessionQueue queue){if(queue.current!=null||queue.pending.isEmpty())return;queue.current=queue.pending.remove();String id=queue.current;try{workers.schedule(()->execute(id));}catch(RejectedExecutionException error){finish(id,"FAILED",Map.of(),"RUNTIME_BUSY");queue.current=null;dispatch(session,queue);}}
    private void release(String id){cleanup(id);RecordDocument r=records.getRun(id);String session=UsageService.text(r.data(),"sessionId");SessionQueue q=queues.get(session);if(q!=null)synchronized(q){q.pending.remove(id);if(id.equals(q.current)){q.current=null;if(!closing)dispatch(session,q);}}}
    private void cleanup(String id){
        // 仅在Harness订阅已释放或重启恢复后清理临时区，人工等待保留；持久成果由FileService隔离。
        try{files.cleanupWorkingDirectory(id);}
        catch(RuntimeException error){LOG.warn("运行临时目录清理失败 runId={} errorType={} reason={}",id,error.getClass().getSimpleName(),error.getMessage(),error);}
    }
    static boolean terminal(Map<String,Object> d){return TERMINAL.contains(UsageService.text(d,"status"));}

    private KnowledgeAuthorization knowledgeAuthorization(Actor actor, Map<String, Map<String, Object>> snapshots) {
        if (knowledgePolicies == null) {
            boolean required = snapshots.values().stream().anyMatch(resource -> "KNOWLEDGE".equals(UsageService.text(resource, "type"))
                    && KnowledgePolicy.resolve(AgentExecution.object(resource.get("config"))) == KnowledgePolicy.INVESTMENT_PROJECT_V1);
            if (required) throw new ApiException(503, "KNOWLEDGE_POLICY_UNAVAILABLE", "知识库策略服务不可用");
            return KnowledgeAuthorization.none();
        }
        return knowledgePolicies.forRun(actor, snapshots);
    }
    @SuppressWarnings("unchecked") private Map<String,Map<String,Object>> resources(Object value){return (Map<String,Map<String,Object>>)value;}
    @SuppressWarnings("unchecked") private Map<String,Object> copy(Map<String,Object> value){return JsonUtils.getJsonCodec().fromJson(JsonUtils.getJsonCodec().toJson(value),Map.class);}
    /** 单会话队列只保存标识，不持有等待线程或可变 Agent。 */
    private static final class SessionQueue {final Deque<String> pending=new ArrayDeque<>();String current;}
    /** 服务持有的执行句柄，浏览器订阅不接触此取消通道。 */
    private static final class Handle {final Sinks.One<Boolean> stop=Sinks.one();final AtomicBoolean cancelled=new AtomicBoolean();final AtomicReference<Disposable> subscription=new AtomicReference<>();}
    /** 单次持久事件读取及终态标记。 */
    private record Batch(List<Map<String,Object>> items,boolean done) {}
}
