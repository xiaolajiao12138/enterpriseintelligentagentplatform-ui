package com.shenzhenenergy.newplatform.assets;

import com.shenzhenenergy.newplatform.core.PageRequest;
import com.shenzhenenergy.newplatform.identity.Actor;
import com.shenzhenenergy.newplatform.identity.IdentityService;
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

import java.util.Map;
import java.util.concurrent.Callable;

/** 提供资源包与资源包授权的HTTP入口，阻塞存储访问隔离到有界线程。 */
@RestController
@RequestMapping("/api")
public class ResourceBundleController {
    private final ResourceBundleService bundles;
    private final IdentityService identity;

    /** 注入资源包领域服务和已验证身份上下文。 */
    public ResourceBundleController(ResourceBundleService bundles, IdentityService identity) {
        this.bundles = bundles;
        this.identity = identity;
    }

    /** 在原管理范围内按名称、说明或标识搜索资源包，分页与计数使用相同条件。 */
    @GetMapping("/resource-bundles")
    public Mono<?> list(@RequestParam(required=false) Integer page, @RequestParam(required=false) Integer pageSize, @RequestParam(required=false) String q, ServerWebExchange exchange) {
        Actor actor = identity.require(exchange);
        PageRequest pagination = PageRequest.optional(page, pageSize);
        return io(() -> bundles.list(actor, pagination, q));
    }

    /** 创建资源包并返回其recordVersion。 */
    @PostMapping("/resource-bundles")
    public Mono<?> create(@RequestBody Map<String, Object> body, ServerWebExchange exchange) {
        Actor actor = identity.require(exchange);
        return io(() -> bundles.create(actor, body));
    }

    /** 更新资源包，必须携带读取时的recordVersion。 */
    @PutMapping("/resource-bundles/{id}")
    public Mono<?> update(@PathVariable String id, @RequestBody Map<String, Object> body, ServerWebExchange exchange) {
        Actor actor = identity.require(exchange);
        return io(() -> bundles.update(actor, id, body));
    }

    /** 删除资源包和授权来源墓碑，保留相关审计。 */
    @DeleteMapping("/resource-bundles/{id}")
    public Mono<?> delete(@PathVariable String id, ServerWebExchange exchange) {
        Actor actor = identity.require(exchange);
        return io(() -> {
            bundles.delete(actor, id);
            return Map.of("deleted", true);
        });
    }

    /** 返回指定资源包当前有效的授权来源。 */
    @GetMapping("/resource-bundle-grants")
    public Mono<?> grants(@RequestParam String bundleId, @RequestParam(required=false) Integer page, @RequestParam(required=false) Integer pageSize, ServerWebExchange exchange) {
        Actor actor = identity.require(exchange);
        PageRequest pagination = PageRequest.optional(page, pageSize);
        return io(() -> bundles.grants(actor, bundleId, pagination));
    }

    /** 创建个人或组织资源包授权。 */
    @PostMapping("/resource-bundle-grants")
    public Mono<?> grant(@RequestBody Map<String, Object> body, ServerWebExchange exchange) {
        Actor actor = identity.require(exchange);
        return io(() -> bundles.grant(actor, body));
    }

    /**
     * 在同一短事务中向所选组织新增独立资源包授权来源。
     */
    @PostMapping("/resource-bundle-grants/batch")
    public Mono<?> grantBatch(@RequestBody Map<String, Object> body, ServerWebExchange exchange) {
        Actor actor = identity.require(exchange);
        return io(() -> bundles.grantBatch(actor, body));
    }

    /** 撤销单条资源包授权来源。 */
    @DeleteMapping("/resource-bundle-grants/{id}")
    public Mono<?> revoke(@PathVariable String id, ServerWebExchange exchange) {
        Actor actor = identity.require(exchange);
        return io(() -> {
            bundles.revoke(actor, id);
            return Map.of("revoked", true);
        });
    }

    private <T> Mono<T> io(Callable<T> work) {
        return Mono.fromCallable(work).subscribeOn(Schedulers.boundedElastic());
    }
}
