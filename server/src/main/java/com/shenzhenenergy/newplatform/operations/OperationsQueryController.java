package com.shenzhenenergy.newplatform.operations;

import com.shenzhenenergy.newplatform.core.PageRequest;
import com.shenzhenenergy.newplatform.identity.IdentityService;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.util.Map;

/** 运维查询与内部审计链校验入口，JDBC计算在有界工作线程执行。 */
@RestController @RequestMapping("/api/operations") @Validated
public class OperationsQueryController {
    private final IdentityService identity;private final OperationsQueryService queries;private final AuditChainService chain;
    /** 只信任认证过滤器身份，管理员跨用户接口仍只投影元数据。 */
    public OperationsQueryController(IdentityService identity,OperationsQueryService queries,AuditChainService chain){this.identity=identity;this.queries=queries;this.chain=chain;}
    /** 追踪保留原条件并支持q和page/pageSize；分页前应用身份范围，不开放正文读取。 */
    @GetMapping("/traces") public Mono<Object> traces(ServerWebExchange exchange,@RequestParam Map<String,String> filter,@RequestParam(required=false) Integer page,@RequestParam(required=false) Integer pageSize){return io(()->queries.traces(identity.require(exchange),OperationsQueryService.Filter.of(filter),PageRequest.optional(page,pageSize)));}
    /** 用量筛选支持q和page/pageSize，仅返回账本元数据，不包含供应商原始响应。 */
    @GetMapping("/usage-records") public Mono<Object> ledger(ServerWebExchange exchange,@RequestParam Map<String,String> filter,@RequestParam(required=false) Integer page,@RequestParam(required=false) Integer pageSize){return io(()->queries.ledger(identity.require(exchange),OperationsQueryService.Filter.of(filter),PageRequest.optional(page,pageSize)));}
    /** 审计支持原action/module、q和page/pageSize，历史未纳链记录保持未验证标识。 */
    @GetMapping("/audit-records") public Mono<Object> audits(ServerWebExchange exchange,@RequestParam Map<String,String> filter,@RequestParam(required=false) Integer page,@RequestParam(required=false) Integer pageSize){return io(()->queries.audits(identity.require(exchange),OperationsQueryService.Filter.of(filter),false,PageRequest.optional(page,pageSize)));}

    /**
     * 详情沿用管理员/本人主体范围，普通用户不读取配置变更连带影响的受众。
     */
    @GetMapping("/audit-records/{id}")
    public Mono<Map<String, Object>> audit(ServerWebExchange exchange, @PathVariable String id) {
        return io(() -> queries.audit(identity.require(exchange), id));
    }
    /** MCP能力调用元数据支持q和page/pageSize，缺失字段不虚构历史名称或失败码。 */
    @GetMapping("/mcp-calls") public Mono<Object> mcp(ServerWebExchange exchange,@RequestParam Map<String,String> filter,@RequestParam(required=false) Integer page,@RequestParam(required=false) Integer pageSize){return io(()->queries.audits(identity.require(exchange),OperationsQueryService.Filter.of(filter),true,PageRequest.optional(page,pageSize)));}
    /** CSV与审计列表共用筛选和身份范围，仅包含安全诊断元数据。 */
    @GetMapping(value = "/audit-records.csv", produces = "text/csv")
    public Mono<ResponseEntity<String>> csv(ServerWebExchange exchange, @RequestParam Map<String, String> filter, @RequestParam(defaultValue = "false") boolean includeDetails) {
        return io(() -> ResponseEntity.ok().contentType(MediaType.parseMediaType("text/csv;charset=UTF-8")).header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=platform-audits.csv").body(queries.csv(identity.require(exchange), OperationsQueryService.Filter.of(filter), includeDetails)));}
    /** 概览range为DAY/7D/30D/CUSTOM，自定义使用from含/to不含的UTC窗口。 */
    @GetMapping("/overview") public Mono<Map<String,Object>> overview(ServerWebExchange exchange,@RequestParam Map<String,String> filter){return io(()->queries.overview(identity.require(exchange),OperationsQueryService.Filter.of(filter)));}
    /** 仅管理员校验当前在线链及链头；该接口完全只读且不重置损坏链。 */
    @GetMapping("/audit-integrity") public Mono<Map<String,Object>> integrity(ServerWebExchange exchange){return io(()->chain.verify(identity.require(exchange)));}
    private static <T>Mono<T> io(java.util.concurrent.Callable<T> work){return Mono.fromCallable(work).subscribeOn(Schedulers.boundedElastic());}
}
