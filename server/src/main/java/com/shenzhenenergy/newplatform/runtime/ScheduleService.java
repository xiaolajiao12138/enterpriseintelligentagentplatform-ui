package com.shenzhenenergy.newplatform.runtime;

import com.shenzhenenergy.newplatform.core.ApiException;
import com.shenzhenenergy.newplatform.core.PageRequest;
import com.shenzhenenergy.newplatform.core.PageResult;
import com.shenzhenenergy.newplatform.core.RecordDocument;
import com.shenzhenenergy.newplatform.core.Values;
import com.shenzhenenergy.newplatform.capabilities.HttpRequestService;
import com.shenzhenenergy.newplatform.capabilities.ToolInputSchema;
import com.shenzhenenergy.newplatform.identity.AccessService;
import com.shenzhenenergy.newplatform.identity.Actor;
import com.shenzhenenergy.newplatform.identity.ExecutionScope;
import com.shenzhenenergy.newplatform.identity.IdentityService;
import com.shenzhenenergy.newplatform.operations.ManagementAudit;
import com.shenzhenenergy.newplatform.persistence.runtime.RuntimeData;
import com.shenzhenenergy.newplatform.persistence.assets.AssetData;
import io.agentscope.core.util.JsonUtils;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.core.annotation.Order;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.scheduling.support.CronExpression;
import org.springframework.stereotype.Service;
import reactor.core.scheduler.Scheduler;
import reactor.core.scheduler.Schedulers;

import java.time.DateTimeException;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * 单活 PostgreSQL 持久计划：短事务领取后分派到 Run 或登记的内部HTTP目标。
 */
@Service
public final class ScheduleService {
    private static final Logger log = LoggerFactory.getLogger(ScheduleService.class);
    private final RuntimeData records;private final IdentityService identity;private final AccessService access;private final RunService runs;private final AssetData assets;
    private final InternalScheduleHttpClient http;
    private final HttpRequestService httpRequests;
    private final ManagementAudit audit;
    private final Scheduler workers=Schedulers.newBoundedElastic(2,256,"platform-schedule");
    private final Scheduler httpWorkers = Schedulers.newBoundedElastic(2, 256, "platform-schedule-http");
    private volatile boolean ready;

    /** 调度组件不保存 Cookie 或 provider 凭证。 */
    public ScheduleService(RuntimeData records, IdentityService identity, AccessService access, RunService runs, AssetData assets, InternalScheduleHttpClient http, HttpRequestService httpRequests, ManagementAudit audit) {
        this.records = records;
        this.identity = identity;
        this.access = access;
        this.runs = runs;
        this.assets = assets;
        this.http = http;
        this.httpRequests = httpRequests;
        this.audit = audit;
    }

    private static boolean http(Map<String, Object> data) {
        return "HTTP".equals(UsageService.text(data, "targetType", "RUN"));}

    public Map<String,Object> get(Actor actor,String id){return publicSchedule(owned(records.getSchedule(id),actor));}

    /** 返回本人计划；内部资源快照不公开为独立资源详情。 */
    public List<Map<String, Object>> list(Actor actor) {
        return records.pageSchedules(scheduleQuery(actor, null, null)).stream().map(this::publicSchedule).toList();}

    /** 保持通用分页顶层字段，并附加全筛选范围的调度汇总。 */
    public record SchedulePage(List<Map<String,Object>> items,long total,int page,int pageSize,long totalPages,
            com.shenzhenenergy.newplatform.persistence.runtime.RuntimeRows.ScheduleSummaryRow summary){}

    /** 保存计划并固定当前发布版本，更新同样需要当前有效身份及入口使用权限。 */
    public Map<String,Object> save(Actor actor,String id,Map<String,Object> request) {
        var data=prepareSchedule(actor,id,request);String scheduleId=UsageService.text(data,"id"),resourceId=UsageService.text(data,"resourceId");
        return records.locked("runtime:schedule:"+scheduleId,()->publicSchedule(records.saveSchedule(scheduleId,actor.userId(),resourceId,data)));
    }
    public Map<String,Object> previewCreation(Actor actor,Map<String,Object> request){var data=prepareSchedule(actor,null,request);data.remove("resources");for(String key:List.of("id","createdAt","updatedAt","nextAt"))data.remove(key);return data;}
    public Map<String,Object> saveCreation(Actor actor,Map<String,Object> request,long expectedVersion){
        var data=prepareSchedule(actor,null,request);
        if(UsageService.num(data,"publishedVersion",0)!=expectedVersion)throw new ApiException(409,"RESOURCE_VERSION_CHANGED","自动化入口发布版本已变化，请重新预览");
        String id=UsageService.text(data,"id");return records.locked("runtime:schedule:"+id,()->publicSchedule(records.saveSchedule(id,actor.userId(),UsageService.text(data,"resourceId"),data)));
    }

    /** 页面计划在数据库按本人和文本筛选；总数与分页共用同一条件。 */
    public Object list(Actor actor,PageRequest page,String q){
        if(page==null&&(q==null||q.isBlank()))return list(actor);
        var query = scheduleQuery(actor, page,q);
        List<Map<String,Object>> items=records.pageSchedules(query).stream().map(this::publicSchedule).toList();
        if(page==null)return items;
        // 列表分页不缩小统计口径；数据库仅返回聚合值，避免逐计划加载所有触发记录。
        LocalDate today=LocalDate.now(ZoneId.of("Asia/Shanghai"));
        query.from=java.sql.Timestamp.from(today.atStartOfDay(ZoneId.of("Asia/Shanghai")).toInstant());
        query.to=java.sql.Timestamp.from(today.plusDays(1).atStartOfDay(ZoneId.of("Asia/Shanghai")).toInstant());
        var summary=records.scheduleSummary(query);var result=PageResult.of(page,items,summary.total);
        return new SchedulePage(result.items(),result.total(),result.page(),result.pageSize(),result.totalPages(),summary);
    }

    private Map<String,Object> prepareSchedule(Actor actor,String id,Map<String,Object> request) {
        Map<String, Object> old = Map.of();
        if (id != null) {
            RecordDocument existing = owned(records.getSchedule(id), actor);
            editable(existing);
            old = existing.data();
        }
        if ((request.containsKey("targetType") && !Set.of("RUN", "HTTP_REQUEST").contains(request.get("targetType")))
                || (request.containsKey("systemManaged") && !Boolean.FALSE.equals(request.get("systemManaged")))
                || List.of("ownerId", "ownerPrincipalId", "userId").stream().anyMatch(request::containsKey)
                || SystemAttachmentSchedules.find(UsageService.text(request, "id")).isPresent())
            throw invalid("不能指定系统计划类型、归属或内置ID");
        String scheduleId=id==null?Values.id(): id;
        Map<String, Object> d = new LinkedHashMap<>(old);
        d.putAll(request);
        String targetType = UsageService.text(d, "targetType", "RUN");
        if (!old.isEmpty() && !Objects.equals(UsageService.text(old, "targetType", "RUN"), targetType))
            throw invalid("计划目标类型创建后不可更改");
        String resourceId=UsageService.text(d,"resourceId");ExecutionScope scope=access.scope(actor,Values.id(),resourceId);
        String kind=UsageService.text(d,"kind","ONCE"),zone=UsageService.text(d,"timeZone","Asia/Shanghai");
        try{ZoneId.of(zone);}catch(DateTimeException ex){throw invalid("无效时区");}
        if(!Set.of("ONCE","INTERVAL","CRON").contains(kind))throw invalid("无效计划类型");
        String misfire=UsageService.text(d,"misfirePolicy","SKIP"),overlap=UsageService.text(d,"overlapPolicy","SKIP");
        if(!Set.of("SKIP","COALESCE").contains(misfire)||!Set.of("SKIP","QUEUE").contains(overlap))throw invalid("无效错过/重叠策略");
        if("INTERVAL".equals(kind)&&UsageService.num(d,"intervalSeconds",0)<1)throw invalid("intervalSeconds必须大于零");
        if("CRON".equals(kind))cron(d);
        if("ONCE".equals(kind))parseAt(d,zone);
        if(UsageService.num(d,"maxQueued",10)<1||UsageService.num(d,"maxQueued",10)>1000)throw invalid("maxQueued范围为1至1000");
        d.put("id",scheduleId);d.put("kind",kind);d.put("timeZone",zone);d.put("misfirePolicy",misfire);d.put("overlapPolicy",overlap);
        d.put("targetType", targetType);
        d.put("systemManaged", false);
        d.putIfAbsent("enabled",!"HTTP_REQUEST".equals(targetType));
        Map<String, Map<String,Object>> snapshots = new LinkedHashMap<>(scope.resources());
        long currentVersion = Values.number(scope.resources().get(resourceId), "publishedVersion", 0);
        long boundVersion = currentVersion;
        if ("HTTP_REQUEST".equals(targetType)) {
            boundVersion = old.isEmpty() || !Objects.equals(old.get("resourceId"), resourceId)
                    ? currentVersion : UsageService.num(old, "publishedVersion", currentVersion);
            if (request.containsKey("publishedVersion")) boundVersion = UsageService.num(request, "publishedVersion", 0);
            if (boundVersion != currentVersion)
                snapshots.put(resourceId, assets.getResourceVersion(resourceId + ":" + boundVersion).data());
        }
        if ("HTTP_REQUEST".equals(targetType)) {
            Map<String,Object> resource = snapshots.get(resourceId);
            if (resource == null || !"HTTP_REQUEST".equals(UsageService.text(resource, "type")))
                throw invalid("计划目标必须是已发布的HTTP请求能力");
            Map<String,Object> config = Values.object(resource, "config");
            Map<String,Object> parameters = Values.object(d, "parameters");
            scheduledParameters(parameters, first(d, Instant.now()).toString(), config);
        } else if (!"RUN".equals(targetType)) throw invalid("无效计划目标类型");
        d.put("resources",snapshots);d.put("publishedVersion",boundVersion);
        d.put("updatedAt",Instant.now().toString());d.putIfAbsent("createdAt",Instant.now().toString());
        Map<String, Object> previous = old;
        boolean timingChanged = id == null || List.of("kind", "at", "intervalSeconds", "cron", "timeZone").stream().anyMatch(k -> request.containsKey(k) && !Objects.equals(previous.get(k), request.get(k)));
        if(timingChanged||UsageService.text(d,"nextAt").isBlank())d.put("nextAt",first(d,Instant.now()).toString());
        return d;
    }

    /** 删除计划仅逻辑删除计划记录，不取消已受理的 Run。 */
    public void delete(Actor actor, String id) {
        editable(owned(records.getSchedule(id), actor));
        records.deleteSchedule(id);}

    /** 查看计划的已触发、排队、跳过及失败记录。 */
    public List<Map<String,Object>> triggers(Actor actor,String id){owned(records.getSchedule(id),actor);return records.listTriggersBySchedule(id).stream().sorted(Comparator.comparing(RecordDocument::createdAt).reversed()).map(this::publicTrigger).toList();}

    /** 站内通知仅向所属用户展示。 */
    public List<Map<String,Object>> notifications(Actor actor){return records.listNotificationsByOwner(actor.userId()).stream().sorted(Comparator.comparing(RecordDocument::createdAt).reversed()).map(RecordDocument::data).toList();}

    /** 先沿用计划归属权限，再按文本条件分页读取触发记录，不参与调度领取。 */
    public Object triggers(Actor actor,String id,PageRequest page,String q){
        if(page==null&&(q==null||q.isBlank()))return triggers(actor,id);
        owned(records.getSchedule(id),actor);
        var query=new com.shenzhenenergy.newplatform.persistence.runtime.RuntimeRows.ListQuery(actor.userId(),q,page);query.scheduleId=id;
        List<Map<String,Object>> items=records.pageTriggers(query).stream().map(this::publicTrigger).toList();
        return page==null?items:PageResult.of(page,items,records.countTriggers(query));
    }

    /** 页面通知按认证收件人分页；q仅匹配现有通知文本和关联标识。 */
    public Object notifications(Actor actor,PageRequest page,String q){
        if(page==null&&(q==null||q.isBlank()))return notifications(actor);
        var query=new com.shenzhenenergy.newplatform.persistence.runtime.RuntimeRows.ListQuery(actor.userId(),q,page);
        List<Map<String,Object>> items=records.pageNotifications(query).stream().map(RecordDocument::data).toList();
        return page==null?items:PageResult.of(page,items,records.countNotifications(query));
    }

    /**
     * 投资计划的人工触发按发起人去重和登记，普通计划仍使用计划所有者。
     */
    public Map<String,Object> trigger(Actor actor,String id,String clientRequestId) {
        record Admission(Map<String, Object> trigger, boolean created) {
        }
        RecordDocument schedule=owned(records.getSchedule(id),actor);String requestId=clientRequestId==null||clientRequestId.isBlank()?Values.id():clientRequestId;
        boolean investment = SystemAttachmentSchedules.INVESTMENT.id().equals(id);
        String ownerId = investment ? actor.userId() : schedule.ownerId();
        String triggerId = investment ? PgAgentStateStore.key(id, "manual", ownerId, requestId)
                : PgAgentStateStore.key(id, "manual", requestId);
        Admission admission = records.locked("runtime:schedule:" + id, () -> {
            Optional<RecordDocument> existing = records.findScheduleTrigger(triggerId);
            if (existing.isPresent()) return new Admission(publicTrigger(existing.get()), false);
            return new Admission(publicTrigger(claim(records.getSchedule(schedule.id()), triggerId, Instant.now(), true, ownerId)), true);
        });
        Map<String, Object> result = admission.trigger();
        if (admission.created()) {
            String status = UsageService.text(result, "status");
            if (Set.of("CLAIMED", "QUEUED").contains(status))
                audit.success(actor, "SCHEDULE_TRIGGER_ACCEPTED", "SCHEDULE_TRIGGER", triggerId);
            else
                audit.success(actor, "SCHEDULE_TRIGGER_" + status, "SCHEDULE_TRIGGER", triggerId);
        }
        if("CLAIMED".equals(result.get("status")))submit(triggerId);return result;
    }

    /** 遵循平台单活部署契约；重启中断遗留HTTP，不自动重放外部副作用。 */
    @EventListener(ApplicationReadyEvent.class)
    @Order(10)
    public void initialize() {
        String ownerId = identity.ensureLocalScheduleOwner();
        for (SystemAttachmentSchedules definition : SystemAttachmentSchedules.values())
            records.locked("runtime:schedule:" + definition.id(), () -> {
                if (records.findSchedule(definition.id()).isPresent()) return null;
                Map<String, Object> data = new LinkedHashMap<>();
                data.put("id", definition.id());
                data.put("name", definition.displayName());
                data.put("targetType", "HTTP");
                data.put("systemManaged", true);
                data.put("kind", "CRON");
                data.put("cron", "0 0 1 * * *");
                data.put("timeZone", "Asia/Shanghai");
                data.put("enabled", true);
                data.put("misfirePolicy", "COALESCE");
                data.put("overlapPolicy", "SKIP");
                data.put("parameters", Map.of());
                data.put("nextAt", first(data, Instant.now()).toString());
                data.put("createdAt", Instant.now().toString());
                records.createSchedule(definition.id(), ownerId, null, data);
                return null;
            });
        records.listActiveTriggers().stream().filter(d -> http(d.data()) || Set.of("CLAIMED", "QUEUED").contains(UsageService.text(d.data(), "status"))
                || UsageService.text(d.data(), "runId").isBlank()).forEach(d -> updateTrigger(d.id(), "INTERRUPTED", null, "SERVICE_RESTART"));
        ready=true;
    }

    /** 单进程定时唤醒，持久唯一业务键和短 advisory lock 避免重复领取。 */
    @Scheduled(fixedDelayString="${platform.schedules.poll-ms:1000}")
    public void tick() {
        if(!ready)return;reconcile();Instant now=Instant.now();
        for(RecordDocument candidate:records.listSchedulesForTick(now)) {
            try {
                List<RecordDocument> skipped = new ArrayList<>();
                List<String> dispatch=records.locked("runtime:schedule:"+candidate.id(),()-> {
                    RecordDocument current=records.getSchedule(candidate.id());Map<String,Object> d=new LinkedHashMap<>(current.data());List<String> claims=new ArrayList<>();
                    boolean busy=busy(current.id());
                    if(!busy) {
                        Optional<RecordDocument> queued=records.listTriggersBySchedule(current.id()).stream().filter(t->"QUEUED".equals(t.data().get("status"))).min(Comparator.comparing(RecordDocument::createdAt));
                        if(queued.isPresent()){updateTrigger(queued.get().id(),"CLAIMED",null,null);claims.add(queued.get().id());busy=true;}
                    }
                    if(!Boolean.TRUE.equals(d.get("enabled"))||UsageService.text(d,"nextAt").isBlank())return claims;
                    Instant due=Instant.parse(UsageService.text(d,"nextAt"));if(due.isAfter(now))return claims;
                    String triggerId=PgAgentStateStore.key(current.id(),due.toString());
                    if(records.findScheduleTrigger(triggerId).isEmpty()) {
                        RecordDocument trigger = claim(current, triggerId, due, false, current.ownerId());
                        if ("CLAIMED".equals(trigger.data().get("status"))) claims.add(trigger.id());
                        else if (UsageService.text(trigger.data(), "status").startsWith("SKIPPED_"))
                            skipped.add(trigger);
                    }
                    if("ONCE".equals(d.get("kind"))){d.put("enabled",false);d.put("nextAt","");}
                    else d.put("nextAt",next(d,due,now).toString());
                    d.put("lastScheduledAt",due.toString());records.saveSchedule(current.id(),current.ownerId(),current.resourceId(),d);return claims;
                });
                skipped.forEach(trigger -> auditTerminal(trigger.id(), UsageService.text(trigger.data(), "status"), null));
                dispatch.forEach(this::submit);
            } catch(RuntimeException error) {
                // 单个无效计划保留明确通知，不使其他计划的唤醒停止。
                if (http(candidate.data()) || httpRequest(candidate.data()))
                    log.warn("计划调度失败 scheduleId={} code={}", candidate.id(), error instanceof ApiException api ? api.code() : "SCHEDULE_PERSISTENCE_FAILED");
                else
                    runs.notification(candidate.ownerId(), "", "计划调度失败", error instanceof ApiException ? error.getMessage() : "计划配置或持久化失败，请检查诊断");
            }
        }
    }

    /** 关闭仅停止本组件任务线程，Run 的终态由统一运行服务保存。 */
    @PreDestroy
    public void close() {
        ready = false;
        workers.dispose();
        httpWorkers.dispose();
    }

    private RecordDocument claim(RecordDocument schedule, String id, Instant due, boolean manual, String ownerId) {
        Map<String,Object> d=schedule.data();String status="CLAIMED",reason="";
        if(!manual&&Duration.between(due,Instant.now()).getSeconds()>5&&"SKIP".equals(UsageService.text(d,"misfirePolicy","SKIP"))){status="SKIPPED_MISFIRE";reason="错过执行时间，按SKIP策略跳过";}
        else if(busy(schedule.id())) {
            if("QUEUE".equals(UsageService.text(d,"overlapPolicy","SKIP"))) {
                long queued=records.listTriggersBySchedule(schedule.id()).stream().filter(t->"QUEUED".equals(t.data().get("status"))).count();
                status=queued<UsageService.num(d,"maxQueued",10)?"QUEUED":"SKIPPED_QUEUE_FULL";reason="前一个运行仍执行或等待输入";
            }else{status="SKIPPED_OVERLAP";reason="前一个运行仍执行或等待输入";}
        }
        Map<String,Object> trigger=new LinkedHashMap<>();trigger.put("id",id);trigger.put("scheduleId",schedule.id());trigger.put("resourceId",schedule.resourceId());
        trigger.put("targetType", UsageService.text(d, "targetType", "RUN"));
        trigger.put("scheduledAt",due.toString());trigger.put("manual",manual);trigger.put("status",status);trigger.put("reason",reason);
        trigger.put("resources",d.get("resources"));trigger.put("parameters",d.getOrDefault("parameters",Map.of()));trigger.put("createdAt",Instant.now().toString());
        return records.createScheduleTrigger(id, ownerId, schedule.id(),trigger);
    }

    private void submit(String triggerId) {
        // 内置HTTP会等待整个同步完成，独立有界池避免占满普通Run的受理线程。
        Scheduler executor = http(records.getScheduleTrigger(triggerId).data()) || httpRequest(records.getScheduleTrigger(triggerId).data()) ? httpWorkers : workers;
        executor.schedule(() -> {
            // 重复HTTP请求和tick可能都提交同一ID；只有短事务内成功推进状态的线程执行副作用。
            RecordDocument trigger = records.locked("runtime:trigger:" + triggerId, () -> {
                RecordDocument current = records.getScheduleTrigger(triggerId);
                if (!"CLAIMED".equals(current.data().get("status"))) return null;
                Map<String, Object> data = new LinkedHashMap<>(current.data());
                data.put("status", "RUNNING");
                data.put("startedAt", Instant.now().toString());
                data.put("updatedAt", Instant.now().toString());
                return records.saveScheduleTrigger(current.id(), current.ownerId(), current.resourceId(), data);
            });
            if (trigger == null) return;
            try {
                Map<String, Object> d = trigger.data();
                if (http(d)) {
                    // 仅分派登记动作；身份在内部HTTP入口核销本次票据后校验一次。
                    String scheduleId = trigger.resourceId();
                    if (SystemAttachmentSchedules.find(scheduleId).isEmpty())
                        throw invalid("未登记的内部HTTP计划");
                    log.info("附件同步开始 scheduleId={} triggerId={} manual={}", scheduleId, triggerId, d.get("manual"));
                    finishHttp(trigger, "SUCCEEDED", null, http.execute(scheduleId, triggerId));
                    return;
                }
                if (httpRequest(d)) {
                    Actor actor = identity.freshActor(trigger.ownerId());
                    String resource = UsageService.text(d, "resourceId");
                    @SuppressWarnings("unchecked") Map<String,Map<String,Object>> snapshots=(Map<String,Map<String,Object>>)d.get("resources");
                    ExecutionScope scope = new ExecutionScope(actor, triggerId, resource, snapshots);
                    Map<String,Object> config = Values.object(snapshots.get(resource), "config");
                    Map<String,Object> arguments = scheduledParameters(Values.object(d, "parameters"), UsageService.text(d, "scheduledAt"), config);
                    var result = httpRequests.invoke(scope, resource, arguments, "schedule");
                    String summary = "HTTP " + result.statusCode() + " " + result.method() + " " + result.elapsedMs() + "ms";
                    finishHttp(trigger, "SUCCEEDED", null, summary);
                    log.info("HTTP能力计划执行 scheduleId={} triggerId={} version={} statusCode={} elapsedMs={} method={}",
                            d.get("scheduleId"), triggerId, snapshots.get(resource).get("publishedVersion"), result.statusCode(), result.elapsedMs(), result.method());
                    return;
                }
                // 普通Run仍在领取事务提交后刷新其创建者，保持现有执行身份契约。
                Actor actor = identity.freshActor(trigger.ownerId());
                String resource = UsageService.text(d, "resourceId");
                @SuppressWarnings("unchecked") Map<String,Map<String,Object>> snapshots=(Map<String,Map<String,Object>>)d.get("resources");
                ExecutionScope scope=new ExecutionScope(actor,triggerId,resource,snapshots);access.requireUse(scope,resource);
                Map<String,Object> run=runs.startScheduled(actor,trigger.resourceId(),resource,JsonUtils.getJsonCodec().toJson(d.get("parameters")),triggerId,snapshots);
                updateTrigger(triggerId,"RUNNING",run.get("id").toString(),null);
            } catch(RuntimeException error) {
                String code = error instanceof ApiException api ? api.code() : "SCHEDULE_TRIGGER_FAILED";
                if (http(trigger.data()))
                    finishHttp(trigger, "FAILED", code, error instanceof ApiException ? error.getMessage() : "内部HTTP执行失败，请检查服务诊断");
                else if (httpRequest(trigger.data())) {
                    finishHttp(trigger, "FAILED", code, "HTTP请求能力执行失败");
                    log.warn("HTTP能力计划执行失败 scheduleId={} triggerId={} code={}", trigger.data().get("scheduleId"), triggerId, code);
                }
                else {
                    updateTrigger(triggerId, "FAILED", null, code);
                    runs.notification(trigger.ownerId(), "", "计划触发失败", code);}
            }
        });
    }

    private void reconcile() {
        for(RecordDocument trigger:records.listActiveTriggers())if("RUNNING".equals(trigger.data().get("status"))) {
            if (http(trigger.data()) || httpRequest(trigger.data())) continue;
            String runId = UsageService.text(trigger.data(), "runId");
            if (runId.isBlank()) continue;
            records.findRun(runId).filter(r -> RunService.terminal(r.data())).ifPresent(r -> updateTrigger(trigger.id(), UsageService.text(r.data(), "status"), runId, UsageService.text(r.data(), "errorCode")));
        }
    }

    private boolean busy(String scheduleId) {
        return records.listTriggersBySchedule(scheduleId).stream().anyMatch(t -> {
            String s = UsageService.text(t.data(), "status");
            if ("CLAIMED".equals(s)) return true;
            if (!"RUNNING".equals(s)) return false;
            if (http(t.data()) || httpRequest(t.data())) return true;
            return records.findRun(UsageService.text(t.data(), "runId")).map(r -> !RunService.terminal(r.data())).orElse(true);
        });
    }

    private void updateTrigger(String id, String status, String runId, String reason) {
        boolean changed = records.locked("runtime:trigger:" + id, () -> {
            RecordDocument r = records.getScheduleTrigger(id);
            Map<String, Object> d = new LinkedHashMap<>(r.data());
            d.put("status", status);
            if (runId != null) d.put("runId", runId);
            if (reason != null) d.put("reason", reason);
            if ((http(d) || httpRequest(d)) && !Set.of("CLAIMED", "RUNNING", "QUEUED").contains(status))
                d.put("finishedAt", Instant.now().toString());
            d.put("updatedAt", Instant.now().toString());
            records.saveScheduleTrigger(id, r.ownerId(), r.resourceId(), d);
            return !status.equals(r.data().get("status"));
        });
        if (changed) auditTerminal(id, status, reason);
    }
    private Instant first(Map<String,Object> d,Instant now){return switch(UsageService.text(d,"kind")){case "ONCE"->parseAt(d,UsageService.text(d,"timeZone"));case "INTERVAL"->now.plusSeconds(UsageService.num(d,"intervalSeconds",1));default->cronNext(d,now);};}
    private Instant next(Map<String,Object> d,Instant due,Instant now){if("CRON".equals(d.get("kind")))return cronNext(d,now);long step=UsageService.num(d,"intervalSeconds",1);long periods=Math.max(1,Duration.between(due,now).getSeconds()/step+1);return due.plusSeconds(Math.multiplyExact(step,periods));}
    private Instant cronNext(Map<String,Object> d,Instant now){ZonedDateTime next=cron(d).next(now.atZone(ZoneId.of(UsageService.text(d,"timeZone","Asia/Shanghai"))));if(next==null)throw invalid("cron不存在下次触发时间");return next.toInstant();}
    private CronExpression cron(Map<String,Object> d){String expression=UsageService.text(d,"cron").trim();if(expression.split("\\s+").length==5)expression="0 "+expression;try{return CronExpression.parse(expression);}catch(IllegalArgumentException error){throw invalid("cron表达式无效");}}

    private void finishHttp(RecordDocument trigger, String status, String reason, String summary) {
        String id = trigger.id();
        boolean changed = records.locked("runtime:trigger:" + id, () -> {
            RecordDocument r = records.getScheduleTrigger(id);
            Map<String, Object> d = new LinkedHashMap<>(r.data());
            d.put("status", status);
            if (reason != null) d.put("reason", reason);
            d.put("summary", summary);
            d.put("finishedAt", Instant.now().toString());
            d.put("updatedAt", Instant.now().toString());
            records.saveScheduleTrigger(id, r.ownerId(), r.resourceId(), d);
            return !status.equals(r.data().get("status"));
        });
        if (changed) {
            log.info("计划HTTP执行结束 scheduleId={} triggerId={} status={} reason={}", trigger.data().get("scheduleId"), id, status, reason);
            auditTerminal(id, status, reason);
        }
    }

    /**
     * 终态先提交原触发账本；审计只关联任务ID和安全错误码，不保存执行参数或HTTP摘要。
     */
    private void auditTerminal(String triggerId, String status, String reason) {
        Actor task = new Actor("system:schedule", "计划调度任务", List.of(), List.of()).withRequest(triggerId);
        if (Set.of("SUCCEEDED", "COMPLETED").contains(status))
            audit.success(task, "SCHEDULE_TRIGGER_COMPLETED", "SCHEDULE_TRIGGER", triggerId);
        else if ("CANCELLED".equals(status))
            audit.success(task, "SCHEDULE_TRIGGER_CANCELLED", "SCHEDULE_TRIGGER", triggerId);
        else if (Set.of("SKIPPED_MISFIRE", "SKIPPED_OVERLAP", "SKIPPED_QUEUE_FULL").contains(status))
            audit.success(task, "SCHEDULE_TRIGGER_" + status, "SCHEDULE_TRIGGER", triggerId);
        else if (Set.of("FAILED", "INTERRUPTED").contains(status)) {
            String code = reason != null && reason.matches("[A-Z][A-Z0-9_]{0,79}") ? reason : "SCHEDULE_TRIGGER_FAILED";
            audit.failed(task, "SCHEDULE_TRIGGER_COMPLETED", "SCHEDULE_TRIGGER",
                    new ApiException(500, code, "计划执行未成功"));
        }
    }

    private Instant parseAt(Map<String,Object> d,String zone){String value=UsageService.text(d,"at");try{return Instant.parse(value);}catch(DateTimeException ignored){try{return LocalDateTime.parse(value).atZone(ZoneId.of(zone)).toInstant();}catch(DateTimeException error){throw invalid("at必须为ISO8601时间");
    }
    }
    }

    private RecordDocument owned(RecordDocument d, Actor actor) {
        if (Boolean.TRUE.equals(d.data().get("systemManaged"))) {
            if (!identity.current(actor).admin())
                throw new ApiException(403, "PERMISSION_DENIED", "只有平台管理员可访问内置计划");
        } else access.requireOwner(actor, d.ownerId());
        return d;
    }

    private void editable(RecordDocument d) {
        if (Boolean.TRUE.equals(d.data().get("systemManaged")) || SystemAttachmentSchedules.find(d.id()).isPresent())
            throw new ApiException(409, "SYSTEM_SCHEDULE_IMMUTABLE", "内置计划不可编辑、启停或删除");
    }

    private com.shenzhenenergy.newplatform.persistence.runtime.RuntimeRows.ListQuery scheduleQuery(Actor supplied, PageRequest page, String q) {
        Actor actor = identity.current(supplied);
        var query = new com.shenzhenenergy.newplatform.persistence.runtime.RuntimeRows.ListQuery(actor.userId(), q, page);
        query.includeSystemSchedules = actor.admin();
        return query;
    }
    private Map<String,Object> publicSchedule(RecordDocument record){Map<String,Object> d=new LinkedHashMap<>(record.data());d.remove("resources");return d;}
    private Map<String,Object> publicTrigger(RecordDocument record){Map<String,Object> d=new LinkedHashMap<>(record.data());d.remove("resources");return d;}
    private static ApiException invalid(String m){return new ApiException(400,"VALIDATION_FAILED",m);}

    private static boolean httpRequest(Map<String,Object> data) { return "HTTP_REQUEST".equals(UsageService.text(data, "targetType")); }

    private static Map<String,Object> scheduledParameters(Map<String,Object> parameters, String scheduledAt, Map<String,Object> config) {
        Map<String,Object> resolved = new LinkedHashMap<>(parameters);
        Map<String,Object> inputSchema = Values.object(config, "inputSchema");
        Map<String,Object> properties = Values.object(inputSchema, "properties");
        parameters.forEach((name, value) -> {
            if (!(value instanceof Map<?,?> marker) || !marker.containsKey("$source")) return;
            if (marker.size() != 1 || !"scheduledAt".equals(marker.get("$source")))
                throw invalid("计划参数仅支持$source=scheduledAt绑定");
            Map<String,Object> property = Values.object(properties, name);
            if (!"string".equals(property.get("type"))) throw invalid("计划时间只能绑定到显式声明为string的参数");
            resolved.put(name, scheduledAt);
        });
        return ToolInputSchema.arguments(inputSchema, resolved);
    }
}
