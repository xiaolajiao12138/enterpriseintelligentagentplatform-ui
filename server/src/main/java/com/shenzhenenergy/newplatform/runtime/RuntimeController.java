package com.shenzhenenergy.newplatform.runtime;

import com.shenzhenenergy.newplatform.core.ApiException;
import com.shenzhenenergy.newplatform.core.PageRequest;
import com.shenzhenenergy.newplatform.core.Values;
import com.shenzhenenergy.newplatform.identity.Actor;
import com.shenzhenenergy.newplatform.identity.IdentityService;
import com.shenzhenenergy.newplatform.operations.ManagementAudit;
import com.shenzhenenergy.newplatform.operations.OperationAudit;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import org.springframework.http.MediaType;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.util.List;
import java.util.Map;

/** 运行、流程交互、调度及治理入口，所有 JDBC 操作隔离到 boundedElastic。 */
@RestController
@RequestMapping("/api")
@Validated
public class RuntimeController {
    private final IdentityService identity;
    private final RunService runs;
    private final ScheduleService schedules;
    private final UsageService usage;
    private final ManagementAudit audit;

    /** 控制器仅接收服务端认证身份，不能通过请求正文伪造用户。 */
    public RuntimeController(IdentityService identity, RunService runs, ScheduleService schedules, UsageService usage, ManagementAudit audit) {
        this.identity = identity;
        this.runs = runs;
        this.schedules = schedules;
        this.usage = usage;
        this.audit = audit;
    }

    /** 新建会话请求，agentId可稍后从已授权目录选择。 */
    public record SessionRequest(String title,String agentId){}
    /** 受理和观察分离，HTTP断开只取消此事件读取，不取消后台Run。 */
    @PostMapping(value="/sessions/{id}/runs",produces=MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<ServerSentEvent<Map<String,Object>>> start(ServerWebExchange exchange,@PathVariable String id,@Valid @RequestBody RunRequest request){
        return call(() -> {
            Actor actor = identity.require(exchange);
            Map<String, Object> run = runs.start(actor, id, request.resourceId(), request.input(),
                    request.attachmentIds() == null ? List.of() : request.attachmentIds(), request.clientRequestId(),
                    Boolean.TRUE.equals(request.debug()), request.projectId(), !Boolean.FALSE.equals(request.thinkingEnabled()));
            return new Accepted(actor, run.get("id").toString());
        })
                .flatMapMany(a->runs.events(a.actor(),a.id(),0));
    }
    /** 人工输入请求允许结构化字段或文本，重复请求不会推进两次。 */
    public record InteractionRequest(Object response,@NotBlank String clientRequestId){}
    /** 手动触发可显式携带幂等键。 */
    public record TriggerRequest(String clientRequestId){}

    @GetMapping("/sessions/{id}/requests/{key}") public Mono<Map<String,Object>> request(ServerWebExchange exchange,@PathVariable String id,@PathVariable String key){return call(()->runs.request(identity.require(exchange),id,key));}

    /** 创建本人会话。 */
    @PostMapping("/sessions")
    public Mono<Map<String, Object>> createSession(ServerWebExchange exchange, @Valid @RequestBody SessionRequest request) {
        return call(() -> {
            Actor actor = identity.require(exchange);
            return audit.record(actor, "SESSION_CREATED", "SESSION", "", () -> runs.createSession(actor, request.title(), request.agentId()),
                    result -> new OperationAudit.Target("SESSION", Values.text(result, "id"), null, null, null, null));
        });
    }
    /** 本人会话支持分页、文本和最近实际入口筛选；默认置顶优先，省略分页保留数组。 */
    @GetMapping("/sessions") public Mono<Object> sessions(ServerWebExchange exchange,
            @RequestParam(required=false) Integer page,@RequestParam(required=false) Integer pageSize,@RequestParam(required=false) String q,
            @RequestParam(required=false) String kind,@RequestParam(required=false) String resourceId,@RequestParam(defaultValue="true") boolean pinnedFirst){return call(()->runs.sessions(identity.require(exchange),PageRequest.optional(page,pageSize),q,kind,resourceId,pinnedFirst));}
    /** 本人会话的精确元数据查询，用于打开不在历史当前页中的会话；不返回消息正文。 */
    @GetMapping("/sessions/{id}") public Mono<Map<String,Object>> session(ServerWebExchange exchange,@PathVariable String id){return call(()->runs.session(identity.require(exchange),id));}
    /** 查看本人会话消息。 */
    @GetMapping("/sessions/{id}/messages")
    public Mono<List<Map<String, Object>>> messages(ServerWebExchange exchange, @PathVariable String id) {
        return call(() -> {
            Actor actor = identity.require(exchange);
            return audit.record(actor, "SESSION_MESSAGES_READ", "SESSION", id, () -> runs.messages(actor, id));
        });
    }
    /** 删除会话并取消尚未结束的执行。 */
    @DeleteMapping("/sessions/{id}")
    public Mono<Map<String, Object>> deleteSession(ServerWebExchange exchange, @PathVariable String id) {
        return call(() -> {
            Actor actor = identity.require(exchange);
            audit.run(actor, "SESSION_DELETED", "SESSION", id, () -> runs.deleteSession(actor, id));
            return Map.of("id", id, "deleted", true);
        });
    }

    /** 执行请求用客户端稳定标识保证重连/重复提交幂等。 */
    public record RunRequest(String resourceId, String input, List<String> attachmentIds,
                             @NotBlank String clientRequestId, Boolean debug, String projectId,
                             Boolean thinkingEnabled) {
    }
    /** 本人运行按文本、资源、会话和状态筛选后分页；省略分页保留数组。 */
    @GetMapping("/runs") public Mono<Object> runs(ServerWebExchange exchange,
            @RequestParam(required=false) Integer page,@RequestParam(required=false) Integer pageSize,@RequestParam(required=false) String q,
            @RequestParam(required=false) String resourceId,@RequestParam(required=false) String sessionId,@RequestParam(required=false) String status,
            @RequestParam(required=false) String kind){return call(()->runs.runs(identity.require(exchange),PageRequest.optional(page,pageSize),q,resourceId,sessionId,status,kind));}
    /** 查询快照及与快照一致的事件游标。 */
    @GetMapping("/runs/{id}") public Mono<Map<String,Object>> run(ServerWebExchange exchange,@PathVariable String id){return call(()->runs.run(identity.require(exchange),id));}
    /** 按sequence增量订阅，支持Last-Event-ID作为未传after时的游标。 */
    @GetMapping(value="/runs/{id}/events",produces=MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<ServerSentEvent<Map<String,Object>>> events(ServerWebExchange exchange,@PathVariable String id,@RequestParam(defaultValue="0")long after){return call(()->identity.require(exchange)).flatMapMany(a->runs.events(a,id,cursor(exchange,after)));}
    /** 显式停止任务，返回当前真实状态。 */
    @PostMapping("/runs/{id}/cancel") public Mono<Map<String,Object>> cancel(ServerWebExchange exchange,@PathVariable String id){return call(()->{Actor actor=identity.require(exchange);runs.cancel(actor,id);return runs.run(actor,id);});}
    /** 提交人工响应并以原Run事件流观察后续执行。 */
    @PostMapping("/interactions/{id}/responses") public Mono<Map<String,Object>> respond(ServerWebExchange exchange,@PathVariable String id,@Valid @RequestBody InteractionRequest request){return call(()->runs.respond(identity.require(exchange),id,request.response(),request.clientRequestId()));}
    /** 独立模型用量账本支持分页和文本条件，计量写入保持独立。 */
    @GetMapping("/operations/usage") public Mono<Object> usage(ServerWebExchange exchange,@RequestParam(required=false) Integer page,@RequestParam(required=false) Integer pageSize,@RequestParam(required=false) String q){return call(()->usage.usage(identity.require(exchange),PageRequest.optional(page,pageSize),q));}
    /** 诊断审计支持分页和文本筛选，不改变审计链及白名单投影。 */
    @GetMapping("/operations/audits") public Mono<Object> audits(ServerWebExchange exchange,@RequestParam(required=false) Integer page,@RequestParam(required=false) Integer pageSize,@RequestParam(required=false) String q){return call(()->usage.audits(identity.require(exchange),PageRequest.optional(page,pageSize),q));}
    /** 个人配额汇总保留原对象；分页及文本条件仅影响usage明细，另附usagePagination。 */
    @GetMapping("/me/usage") public Mono<Map<String,Object>> personalUsage(ServerWebExchange exchange,@RequestParam(required=false) Integer page,@RequestParam(required=false) Integer pageSize,@RequestParam(required=false) String q){return call(()->usage.me(identity.require(exchange),PageRequest.optional(page,pageSize),q));}
    /** 配额在原适用范围内按文本筛选后分页，省略分页保留数组。 */
    @GetMapping("/operations/quotas") public Mono<Object> quotas(ServerWebExchange exchange,@RequestParam(required=false) Integer page,@RequestParam(required=false) Integer pageSize,@RequestParam(required=false) String q){return call(()->usage.quotas(identity.require(exchange),PageRequest.optional(page,pageSize),q));}
    /** 管理员保存硬配额。 */
    @PostMapping("/operations/quotas")
    public Mono<Map<String, Object>> quota(ServerWebExchange exchange, @RequestBody Map<String, Object> request) {
        return call(() -> {
            var actor = identity.require(exchange);
            return audit.record(actor, "QUOTA_SAVED", "QUOTA", null, () -> usage.quota(actor, request),
                    saved -> new OperationAudit.Target("QUOTA", Values.text(saved, "id"), null, null, null, null));
        });
    }
    /** 本人计划支持分页和文本筛选，省略分页保留数组。 */
    @GetMapping("/schedules") public Mono<Object> schedules(ServerWebExchange exchange,@RequestParam(required=false) Integer page,@RequestParam(required=false) Integer pageSize,@RequestParam(required=false) String q){return call(()->schedules.list(identity.require(exchange),PageRequest.optional(page,pageSize),q));}
    @GetMapping("/schedules/{id}") public Mono<Map<String,Object>> schedule(ServerWebExchange exchange,@PathVariable String id){return call(()->schedules.get(identity.require(exchange),id));}
    /** 创建发布版本固定的持久计划。 */
    @PostMapping("/schedules")
    public Mono<Map<String, Object>> createSchedule(ServerWebExchange exchange, @RequestBody Map<String, Object> request) {
        return call(() -> {
            Actor actor = identity.require(exchange);
            return audit.record(actor, "SCHEDULE_CREATE", "SCHEDULE", null, () -> schedules.save(actor, null, request), result -> new OperationAudit.Target("SCHEDULE", Values.text(result, "id"), Values.text(result, "name"), null, null, "BUSINESS_RECORD"));
        });
    }
    /** 更新本人计划及执行策略。 */
    @PutMapping("/schedules/{id}")
    public Mono<Map<String, Object>> updateSchedule(ServerWebExchange exchange, @PathVariable String id, @RequestBody Map<String, Object> request) {
        return call(() -> {
            Actor actor = identity.require(exchange);
            return audit.record(actor, "SCHEDULE_UPDATE", "SCHEDULE", id, () -> schedules.save(actor, id, request), result -> new OperationAudit.Target("SCHEDULE", id, Values.text(result, "name"), null, null, "BUSINESS_RECORD"));
        });
    }
    /** 停止后续触发，不撤销已开始的运行。 */
    @DeleteMapping("/schedules/{id}")
    public Mono<Map<String, Object>> deleteSchedule(ServerWebExchange exchange, @PathVariable String id) {
        return call(() -> {
            Actor actor = identity.require(exchange);
            audit.run(actor, "SCHEDULE_DELETE", "SCHEDULE", id, () -> schedules.delete(actor, id));
            return Map.of("id", id, "deleted", true);
        });
    }
    /** 人工触发同一调度链路，允许明确的幂等键。 */
    @PostMapping("/schedules/{id}/trigger")
    public Mono<Map<String, Object>> trigger(ServerWebExchange exchange, @PathVariable String id, @RequestBody(required = false) TriggerRequest request) {
        return call(() -> {
            Actor actor = identity.require(exchange);
            return audit.withFailure(actor, "SCHEDULE_TRIGGER_ACCEPTED", "SCHEDULE", () -> schedules.trigger(actor, id, request == null ? null : request.clientRequestId()));
        });
    }
    /** 校验本人计划归属后按文本分页读取触发终态，不影响领取流程。 */
    @GetMapping("/schedules/{id}/triggers") public Mono<Object> triggers(ServerWebExchange exchange,@PathVariable String id,@RequestParam(required=false) Integer page,@RequestParam(required=false) Integer pageSize,@RequestParam(required=false) String q){return call(()->schedules.triggers(identity.require(exchange),id,PageRequest.optional(page,pageSize),q));}
    /** 本人通知按文本筛选后分页，收件人由认证身份限定。 */
    @GetMapping("/notifications") public Mono<Object> notifications(ServerWebExchange exchange,@RequestParam(required=false) Integer page,@RequestParam(required=false) Integer pageSize,@RequestParam(required=false) String q){return call(()->schedules.notifications(identity.require(exchange),PageRequest.optional(page,pageSize),q));}

    private static <T> Mono<T> call(java.util.concurrent.Callable<T> task){return Mono.fromCallable(task).subscribeOn(Schedulers.boundedElastic());}
    private static long cursor(ServerWebExchange exchange,long after){if(after>0)return after;String last=exchange.getRequest().getHeaders().getFirst("Last-Event-ID");if(last==null||last.isBlank())return after;try{return Long.parseLong(last.substring(last.lastIndexOf(':')+1));}catch(NumberFormatException error){throw new ApiException(400,"VALIDATION_FAILED","事件游标无效");}}
    /** 只在线程间传递已验证身份与Run标识。 */
    private record Accepted(Actor actor,String id){}
}
