package com.shenzhenenergy.newplatform.operations;

import com.shenzhenenergy.newplatform.core.PageRequest;
import com.shenzhenenergy.newplatform.identity.IdentityService;
import jakarta.validation.Valid;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/** 管理员保留策略与只读归档元数据入口，不开放会话或文件归档正文下载。 */
@RestController
@RequestMapping("/api/operations/retention")
@Validated
public class RetentionController {
    private final IdentityService identity;
    private final RetentionService retention;
    private final ManagementAudit audit;

    /** 复用既有认证身份与独立归档工作线程。 */
    public RetentionController(IdentityService identity, RetentionService retention, ManagementAudit audit) {
        this.identity = identity;
        this.retention = retention;
        this.audit = audit;
    }

    /** 获取固定五项策略，0表示永久保留。 */
    @GetMapping public Mono<RetentionService.Policy> policy(ServerWebExchange exchange) {return io(()->retention.policy(identity.require(exchange)));}

    /** 完整替换五项天数，Bean Validation与服务端同样约束合法范围。 */
    @PutMapping
    public Mono<RetentionService.Policy> save(ServerWebExchange exchange, @Valid @RequestBody RetentionService.Policy policy) {
        return io(() -> {
            var actor = identity.require(exchange);
            return audit.record(actor, "RETENTION_POLICY_SAVE", "RETENTION_POLICY", "", () -> retention.savePolicy(actor, policy));
        });
    }

    /** 非阻塞观察同一后台归档任务，HTTP断开不取消已开始的文件归档。 */
    @PostMapping("/archive")
    public Mono<RetentionService.ArchiveResult> archive(ServerWebExchange exchange) {
        return io(() -> {
            var actor = identity.require(exchange);
            return audit.record(actor, "RETENTION_ARCHIVE_REQUESTED", "RETENTION_ARCHIVE", "", () -> retention.archiveTask(actor), task -> new OperationAudit.Target("RETENTION_ARCHIVE", task.id(), null, null, null, null));
        }).flatMap(future -> Mono.fromFuture(future, true));
    }

    /** 仅返回归档元数据，不因平台管理角色授予其他用户正文访问权。 */
    @GetMapping("/archives") public Mono<?> archives(ServerWebExchange exchange,@RequestParam(required=false) Integer page,@RequestParam(required=false) Integer pageSize) {
        PageRequest paging=PageRequest.optional(page,pageSize);
        return paging==null?io(()->retention.archives(identity.require(exchange))):io(()->retention.archives(identity.require(exchange),paging));
    }

    private <T> Mono<T> io(java.util.concurrent.Callable<T> action) {return Mono.fromCallable(action).subscribeOn(Schedulers.boundedElastic());}
}
