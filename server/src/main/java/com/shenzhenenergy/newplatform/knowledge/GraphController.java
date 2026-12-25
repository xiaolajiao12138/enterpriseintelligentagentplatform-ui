package com.shenzhenenergy.newplatform.knowledge;

import com.shenzhenenergy.newplatform.core.PageRequest;
import com.shenzhenenergy.newplatform.identity.Actor;
import com.shenzhenenergy.newplatform.identity.IdentityService;
import com.shenzhenenergy.newplatform.operations.ManagementAudit;
import com.shenzhenenergy.newplatform.operations.OperationAudit;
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

import java.util.Map;
import java.util.concurrent.Callable;

/** 图谱管理和流式抽取入口，复用统一身份及来源授权边界。 */
@RestController
@RequestMapping("/api/graphs")
@Validated
public class GraphController {
    private final IdentityService identity;
    private final GraphService graphs;
    private final ManagementAudit managementAudit;

    /** 将服务端身份传入图谱领域，拒绝客户端伪造用户上下文。 */
    public GraphController(IdentityService identity, GraphService graphs, ManagementAudit managementAudit) {
        this.identity = identity;
        this.graphs = graphs;
        this.managementAudit = managementAudit;
    }

    /** 返回用户可读来源范围内的实体和关系。 */
    @GetMapping("/{id}/data")
    public Mono<Map<String, Object>> data(ServerWebExchange exchange, @PathVariable String id,
                                         @RequestParam Map<String, String> filters) {
        return blocking(() -> audited(exchange, "GRAPH_DATA_READ", "GRAPH", id,
                actor -> graphs.data(actor, id, new java.util.LinkedHashMap<String, Object>(filters))));
    }

    /** 汇总当前获权来源的抽取覆盖率与真实失败记录。 */
    @GetMapping("/{id}/statistics")
    public Mono<Map<String, Object>> statistics(ServerWebExchange exchange, @PathVariable String id) {
        return blocking(() -> graphs.statistics(identity.require(exchange), id));
    }

    /** 创建经过来源权限检查的人工实体。 */
    @PostMapping("/{id}/entities")
    public Mono<Map<String, Object>> createEntity(ServerWebExchange exchange, @PathVariable String id, @RequestBody Map<String, Object> input) {
        return blocking(() -> {
            Actor actor = identity.require(exchange);
            return managementAudit.record(actor, "GRAPH_ENTITY_CREATED", "GRAPH_ENTITY", "", () -> graphs.createEntity(actor, id, input),
                    result -> new OperationAudit.Target("GRAPH_ENTITY", String.valueOf(result.get("id")), null, null, null, null));
        });
    }

    /** 人工校正实体并产生新版本。 */
    @PutMapping("/{id}/entities/{entityId}")
    public Mono<Map<String, Object>> updateEntity(ServerWebExchange exchange, @PathVariable String id, @PathVariable String entityId, @RequestBody Map<String, Object> input) {
        return blocking(() -> audited(exchange, "GRAPH_ENTITY_UPDATED", "GRAPH_ENTITY", entityId,
                actor -> graphs.updateEntity(actor, id, entityId, input)));
    }

    /** 删除实体和关联关系，版本记录仍可追溯。 */
    @DeleteMapping("/{id}/entities/{entityId}")
    public Mono<Map<String, Object>> deleteEntity(ServerWebExchange exchange, @PathVariable String id, @PathVariable String entityId) {
        return blocking(() -> audited(exchange, "GRAPH_ENTITY_DELETED", "GRAPH_ENTITY", entityId,
                actor -> {
                    graphs.deleteEntity(actor, id, entityId);
                    return Map.of("deleted", true);
                }));
    }

    /** 人工明确指定来源实体后执行合并。 */
    @PostMapping("/{id}/entities/{entityId}/merge")
    public Mono<Map<String, Object>> merge(ServerWebExchange exchange, @PathVariable String id, @PathVariable String entityId, @RequestBody Map<String, Object> input) {
        return blocking(() -> audited(exchange, "GRAPH_ENTITIES_MERGED", "GRAPH_ENTITY", entityId,
                actor -> graphs.merge(actor, id, entityId, com.shenzhenenergy.newplatform.core.Values.text(input, "sourceId"))));
    }

    /** 创建指向本图谱有效实体的关系。 */
    @PostMapping("/{id}/relations")
    public Mono<Map<String, Object>> createRelation(ServerWebExchange exchange, @PathVariable String id, @RequestBody Map<String, Object> input) {
        return blocking(() -> {
            Actor actor = identity.require(exchange);
            return managementAudit.record(actor, "GRAPH_RELATION_CREATED", "GRAPH_RELATION", "", () -> graphs.createRelation(actor, id, input),
                    result -> new OperationAudit.Target("GRAPH_RELATION", String.valueOf(result.get("id")), null, null, null, null));
        });
    }

    /** 校正关系名称、类型、端点和来源并保留上一版本。 */
    @PutMapping("/{id}/relations/{relationId}")
    public Mono<Map<String, Object>> updateRelation(ServerWebExchange exchange, @PathVariable String id, @PathVariable String relationId, @RequestBody Map<String, Object> input) {
        return blocking(() -> audited(exchange, "GRAPH_RELATION_UPDATED", "GRAPH_RELATION", relationId,
                actor -> graphs.updateRelation(actor, id, relationId, input)));
    }

    /** 逻辑删除指定关系。 */
    @DeleteMapping("/{id}/relations/{relationId}")
    public Mono<Map<String, Object>> deleteRelation(ServerWebExchange exchange, @PathVariable String id, @PathVariable String relationId) {
        return blocking(() -> audited(exchange, "GRAPH_RELATION_DELETED", "GRAPH_RELATION", relationId,
                actor -> {
                    graphs.deleteRelation(actor, id, relationId);
                    return Map.of("deleted", true);
                }));
    }

    /** 按当前来源权限读取人工维护版本。 */
    @GetMapping("/{id}/versions")
    public Mono<Object> versions(ServerWebExchange exchange, @PathVariable String id,
                                 @RequestParam(required = false) Integer page, @RequestParam(required = false) Integer pageSize,
                                 @RequestParam(required = false) String q) {
        return blocking(() -> audited(exchange, "GRAPH_VERSIONS_READ", "GRAPH", id,
                actor -> graphs.versions(actor, id, PageRequest.optional(page, pageSize), q)));
    }

    /** 读取人工文本来源或经过独立原文授权的文档引用。 */
    @GetMapping("/{id}/sources/{sourceId}")
    public Mono<Map<String, Object>> source(ServerWebExchange exchange, @PathVariable String id, @PathVariable String sourceId) {
        return blocking(() -> audited(exchange, "GRAPH_SOURCE_READ", "GRAPH_SOURCE", sourceId,
                actor -> graphs.source(actor, id, sourceId)));
    }

    /** 运行有界图探索和起终点路径查询。 */
    @PostMapping("/{id}/query")
    public Mono<Map<String, Object>> query(ServerWebExchange exchange, @PathVariable String id, @RequestBody Map<String, Object> input) {
        return blocking(() -> audited(exchange, "GRAPH_QUERIED", "GRAPH", id,
                actor -> graphs.query(actor, id, input)));
    }

    /** 用真实模型从授权文档或显式文本流式抽取候选。 */
    @PostMapping(value = "/{id}/extract", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<ServerSentEvent<Map<String, Object>>> extract(ServerWebExchange exchange, @PathVariable String id, @RequestBody Map<String, Object> input) {
        return Flux.defer(() -> audited(exchange, "GRAPH_EXTRACTION_REQUESTED", "GRAPH", id,
                actor -> graphs.extract(actor, id, input))).subscribeOn(Schedulers.boundedElastic());
    }

    /** 重建指定文档的模型抽取内容，人工创建实体不受影响。 */
    @PostMapping(value = "/{id}/rebuild", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<ServerSentEvent<Map<String, Object>>> rebuild(ServerWebExchange exchange, @PathVariable String id, @RequestBody Map<String, Object> input) {
        Map<String, Object> request = new java.util.LinkedHashMap<>(input); request.put("rebuild", true);
        return Flux.defer(() -> audited(exchange, "GRAPH_REBUILD_REQUESTED", "GRAPH", id,
                actor -> graphs.extract(actor, id, request))).subscribeOn(Schedulers.boundedElastic());
    }

    private static <T> Mono<T> blocking(Callable<T> action) { return Mono.fromCallable(action).subscribeOn(Schedulers.boundedElastic()); }

    private <T> T audited(ServerWebExchange exchange, String action, String type, String id,
                          java.util.function.Function<Actor, T> work) {
        Actor actor = identity.require(exchange);
        return managementAudit.record(actor, action, type, id, () -> work.apply(actor));
    }
}
