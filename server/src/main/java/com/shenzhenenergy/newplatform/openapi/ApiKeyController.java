package com.shenzhenenergy.newplatform.openapi;

import com.shenzhenenergy.newplatform.core.PageRequest;
import com.shenzhenenergy.newplatform.core.Values;
import com.shenzhenenergy.newplatform.identity.IdentityService;
import com.shenzhenenergy.newplatform.operations.ManagementAudit;
import com.shenzhenenergy.newplatform.operations.OperationAudit;
import org.springframework.http.HttpHeaders;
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
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.util.List;
import java.util.Map;

/** API Key管理和脱敏调用审计入口，仅平台管理员可访问。 */
@RestController @RequestMapping("/api") @Validated
public class ApiKeyController {
    private final IdentityService identities;
    private final ApiKeyService keys;
    private final ApiKeyAuditService audits;
    private final ManagementAudit managementAudit;
    /** 认证与领域验证分离，数据库操作统一隔离到有界线程。 */
    public ApiKeyController(IdentityService identities, ApiKeyService keys, ApiKeyAuditService audits, ManagementAudit managementAudit) {
        this.identities = identities;
        this.keys = keys;
        this.audits = audits;
        this.managementAudit = managementAudit;
    }

    /**
     * 保留历史路径以兼容旧客户端；当前返回空目录，Key不再要求选择或匹配接口范围。
     */
    @GetMapping("/api-keys/scopes") public Mono<List<ApiKeyScopes.Scope>> scopes(ServerWebExchange exchange){return io(()->{keys.manager(identities.require(exchange));return ApiKeyScopes.catalog();});}
    /** 按文本和状态读取Key；显式分页返回items及总数，无分页参数保留安全元数据数组。 */
    @GetMapping("/api-keys") public Mono<Object> list(ServerWebExchange exchange,@RequestParam Map<String,String> filters,@RequestParam(required=false) Integer page,@RequestParam(required=false) Integer pageSize){return io(()->keys.list(identities.require(exchange),filters,PageRequest.optional(page,pageSize)));}
    /** 创建返回一次性secret，同时禁止浏览器或代理缓存响应。 */
    @PostMapping("/api-keys")
    public Mono<Map<String, Object>> create(ServerWebExchange exchange, @RequestBody Map<String, Object> body) {
        noStore(exchange);
        return io(() -> {
            var actor = identities.require(exchange);
            return managementAudit.record(actor, "API_KEY_CREATE", "API_KEY", "", () -> keys.create(actor, body), this::target);
        });
    }

    /** 更新名称、资源包、启停及有效期，不接受客户端secret。旧apiScopes字段仅兼容保存。 */
    @PutMapping("/api-keys/{id}")
    public Mono<Map<String, Object>> update(ServerWebExchange exchange, @PathVariable String id, @RequestBody Map<String, Object> body) {
        return io(() -> {
            var actor = identities.require(exchange);
            String action = body.containsKey("bundleIds") ? "API_KEY_BINDINGS_UPDATE" : "API_KEY_UPDATE";
            return managementAudit.record(actor, action, "API_KEY", id, () -> keys.update(actor, id, body), this::target);
        });
    }
    /** 轮换secret只在当前响应显示，旧摘要立即失效。 */
    @PostMapping("/api-keys/{id}/rotate")
    public Mono<Map<String, Object>> rotate(ServerWebExchange exchange, @PathVariable String id) {
        noStore(exchange);
        return io(() -> {
            var actor = identities.require(exchange);
            return managementAudit.record(actor, "API_KEY_ROTATE", "API_KEY", id, () -> keys.rotate(actor, id), this::target);
        });
    }

    /**
     * 删除Key并隐藏管理列表记录；底层保留墓碑及历史调用审计。
     */
    @DeleteMapping("/api-keys/{id}")
    public Mono<Map<String, Object>> delete(ServerWebExchange exchange, @PathVariable String id) {
        return io(() -> {
            var actor = identities.require(exchange);
            return managementAudit.record(actor, "API_KEY_DELETE", "API_KEY", id, () -> keys.delete(actor, id), this::target);
        });
    }

    /**
     * 吊销保留安全元信息及历史调用审计，仍可在列表中追踪。
     */
    @PostMapping("/api-keys/{id}/revoke")
    public Mono<Map<String, Object>> revoke(ServerWebExchange exchange, @PathVariable String id) {
        return io(() -> {
            var actor = identities.require(exchange);
            return managementAudit.record(actor, "API_KEY_REVOKE", "API_KEY", id, () -> keys.revoke(actor, id), this::target);
        });
    }
    /** 查询请求与模型账本关联；分页只限制明细，汇总保持同一完整筛选范围。 */
    @GetMapping("/api-key-audits") public Mono<Map<String,Object>> audits(ServerWebExchange exchange,@RequestParam Map<String,String> filters,@RequestParam(required=false) Integer page,@RequestParam(required=false) Integer pageSize){return io(()->audits.query(identities.require(exchange),filters,PageRequest.optional(page,pageSize)));}

    private OperationAudit.Target target(Map<String, Object> key) {
        return new OperationAudit.Target("API_KEY", Values.text(key, "id"), Values.text(key, "name"), key.get("recordVersion") instanceof Number version ? version.longValue() : null, null, null);
    }
    private void noStore(ServerWebExchange exchange){exchange.getResponse().getHeaders().set(HttpHeaders.CACHE_CONTROL,"no-store");}
    private <T>Mono<T> io(java.util.concurrent.Callable<T> work){return Mono.fromCallable(work).subscribeOn(Schedulers.boundedElastic());}
}
