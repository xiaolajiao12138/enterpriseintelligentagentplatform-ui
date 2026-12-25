package com.shenzhenenergy.newplatform.assets;

import com.shenzhenenergy.newplatform.core.PageRequest;
import com.shenzhenenergy.newplatform.core.PageResult;
import com.shenzhenenergy.newplatform.core.Values;
import com.shenzhenenergy.newplatform.identity.Actor;
import com.shenzhenenergy.newplatform.identity.IdentityService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Positive;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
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
import java.util.function.Supplier;

/** 统一资源目录与分配入口，数据库操作从WebFlux事件循环隔离。 */
@RestController @RequestMapping("/api")
public class ResourceController {
    private static final Logger LOG = LoggerFactory.getLogger(ResourceController.class);
    private final ResourceService resources;private final IdentityService identity;
    /** 注入资源服务与服务端认证上下文。 */
    public ResourceController(ResourceService resources,IdentityService identity){this.resources=resources;this.identity=identity;}
    /** 返回按动作并集可见的目录；任一分页参数出现即返回含total的数据库页。 */
    @GetMapping("/resources") public Mono<?> list(@RequestParam(required=false)String type,@RequestParam(defaultValue="USE")String action,
            @RequestParam(required=false)String actions,@RequestParam(required=false)String q,@RequestParam(required=false)String status,
            @RequestParam(required=false)String category,@RequestParam(required=false)String tag,@RequestParam(required=false)String provider,
            @RequestParam(required=false)String protocol,@RequestParam(required=false)String capability,@RequestParam(required=false)Boolean onlyMine,
            @RequestParam(required=false)Boolean onlyFavorites,@RequestParam(required=false)String ids,@RequestParam(required=false)String agentRole,
            @RequestParam(required=false)String excludeIds,@RequestParam(required=false)String retrievalMode,@RequestParam(required=false)String toolKind,
                                                  @RequestParam(defaultValue = "false") boolean excludeInternal,
            @RequestParam(required=false)Integer page,@RequestParam(required=false)Integer pageSize,ServerWebExchange e){
        Actor a=identity.require(e);PageRequest pagination=PageRequest.optional(page,pageSize);
        var query = new ResourceService.CatalogRequest(type, action, actions, q, status, category, tag, provider, protocol, capability, onlyMine, onlyFavorites, ids, agentRole, excludeIds, retrievalMode, toolKind, excludeInternal);
        return io(() -> resources.list(a, query, pagination)).doOnSuccess(result -> {
            if (excludeInternal && LOG.isDebugEnabled())
                LOG.debug("resource_catalog_loaded traceId={} total={}", e.getAttribute("traceId"),
                        result instanceof PageResult<?> resultPage ? resultPage.total() : ((List<?>) result).size());
        });
    }
    /** 返回完整可见目录的分类、标签和模型厂商协议候选，不依赖当前列表页。 */
    @GetMapping("/resources/facets") public Mono<?> facets(@RequestParam(required=false)String type,@RequestParam(defaultValue="USE")String action,
                                                           @RequestParam(required = false) String actions, @RequestParam(required = false) String toolKind,
                                                           @RequestParam(defaultValue = "false") boolean excludeInternal, ServerWebExchange e) {
        Actor a = identity.require(e);
        return io(() -> resources.facets(a, type, action, actions, toolKind, excludeInternal)).doOnSuccess(result -> {
            if (excludeInternal)
                LOG.debug("resource_catalog_facets_loaded traceId={} categoryCount={} tagCount={} providerCount={} protocolCount={}",
                        e.getAttribute("traceId"), result.get("categories").size(), result.get("tags").size(),
                        result.get("providers").size(), result.get("protocols").size());
        });
    }
    /** 创建资源草稿。 */
    @PostMapping("/resources") public Mono<?> create(@RequestBody Map<String,Object>b,ServerWebExchange e){Actor a=identity.require(e);return io(()->resources.create(a,b));}
    /** 获取资源与当前用户有效操作。 */
    @GetMapping("/resources/{id}")
    public Mono<?> get(@PathVariable String id,
                       @RequestParam(defaultValue = "false") boolean excludeInternal, ServerWebExchange e) {
        Actor a = identity.require(e);
        return io(() -> resources.get(a, id, excludeInternal));
    }
    /** 保存草稿，已有发布版本继续生效。 */
    @PutMapping("/resources/{id}") public Mono<?> update(@PathVariable String id,@RequestBody Map<String,Object>b,ServerWebExchange e){Actor a=identity.require(e);return io(()->resources.update(a,id,b));}
    /** 发布不可变资源快照；可选版本仅用于显式确认本次保存内容，兼容原有空请求。 */
    @PostMapping("/resources/{id}/publish") public Mono<?> publish(@PathVariable String id,@Valid @RequestBody(required=false) PublishRequest body,ServerWebExchange e){Actor a=identity.require(e);return io(()->resources.publish(a,id,body==null?null:body.recordVersion()));}
    /** 省略版本沿用原发布行为，显式版本要求发布前草稿仍为该记录版本。 */
    public record PublishRequest(@Positive Long recordVersion){}
    /** 停用后禁止后续能力调用。 */
    @PostMapping("/resources/{id}/disable") public Mono<?> disable(@PathVariable String id,ServerWebExchange e){Actor a=identity.require(e);return io(()->resources.disable(a,id));}
    /** 删除草稿及目录项，保留历史版本和审计。 */
    @DeleteMapping("/resources/{id}") public Mono<?> delete(@PathVariable String id,ServerWebExchange e){Actor a=identity.require(e);return io(()->{resources.delete(a,id);return Map.of("deleted",true);});}
    /** 列出有独立查看权的发布版本。 */
    @GetMapping("/resources/{id}/versions") public Mono<?> versions(@PathVariable String id,@RequestParam(required=false)Integer page,@RequestParam(required=false)Integer pageSize,ServerWebExchange e){Actor a=identity.require(e);PageRequest pagination=PageRequest.optional(page,pageSize);return io(()->resources.versions(a,id,pagination));}
    /** 返回来源用于解释授权并集。 */
    @GetMapping("/resources/{id}/access") public Mono<?> access(@PathVariable String id,ServerWebExchange e){Actor a=identity.require(e);return io(()->resources.permissions(a,id));}
    /** 保存个人收藏，不扩张资源权限。 */
    @PostMapping("/resources/{id}/favorite") public Mono<?> favorite(@PathVariable String id,@RequestBody Map<String,Object>b,ServerWebExchange e){Actor a=identity.require(e);return io(()->resources.favorite(a,id,Values.bool(b,"favorite",true)));}
    private <T>Mono<T> io(Supplier<T>work){return Mono.fromCallable(work::get).subscribeOn(Schedulers.boundedElastic());}
}
