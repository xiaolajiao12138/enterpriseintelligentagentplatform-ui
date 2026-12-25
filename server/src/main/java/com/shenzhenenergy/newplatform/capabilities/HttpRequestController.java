package com.shenzhenenergy.newplatform.capabilities;

import com.shenzhenenergy.newplatform.core.ApiException;
import com.shenzhenenergy.newplatform.core.Values;
import com.shenzhenenergy.newplatform.identity.AccessService;
import com.shenzhenenergy.newplatform.identity.IdentityService;
import com.shenzhenenergy.newplatform.persistence.assets.AssetData;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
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

/** 编辑者诊断草稿，调用者只读取和执行有权使用的发布版本。 */
@RestController
@RequestMapping("/api/http-requests/{id}")
public class HttpRequestController {
    private final IdentityService identities;
    private final AccessService access;
    private final HttpRequestService service;
    private final AssetData assets;

    public HttpRequestController(IdentityService identities, AccessService access, HttpRequestService service, AssetData assets) {
        this.identities = identities;
        this.access = access;
        this.service = service;
        this.assets = assets;
    }

    public record Request(@NotNull Map<String, Object> arguments) {}
    public record Credentials(@NotNull Map<String, Object> headers) {}

    @GetMapping("/contract")
    public Mono<Map<String, Object>> contract(ServerWebExchange exchange, @PathVariable String id,
                                              @RequestParam(required = false) Long publishedVersion) {
        return blocking(() -> {
            if (publishedVersion != null && publishedVersion < 1) {
                throw new ApiException(422, "VALIDATION_FAILED", "发布版本必须为正整数");
            }
            var scope = access.scope(identities.requireHuman(exchange), Values.id(), id);
            var resource = HttpRequestService.resource(scope, id);
            if (publishedVersion != null && publishedVersion != Values.number(resource, "publishedVersion", 0)) {
                resource = assets.getResourceVersion(id + ":" + publishedVersion).data();
            }
            var config = Values.object(resource, "config");
            return Map.of("resourceId", id, "publishedVersion", Values.number(resource, "publishedVersion", 0),
                    "inputSchema", HttpRequestDefinition.inputSchema(config),
                    "outputSchema", Values.object(config, "outputSchema"));
        });
    }

    @PostMapping("/preview")
    public Mono<Map<String, Object>> preview(ServerWebExchange exchange, @PathVariable String id,
                                             @Valid @RequestBody Request request) {
        return blocking(() -> service.preview(access.diagnosticScope(identities.requireHuman(exchange),
                Values.id(), id), id, request.arguments()));
    }

    @PostMapping("/test")
    public Mono<HttpRequestService.Result> test(ServerWebExchange exchange, @PathVariable String id,
                                                @Valid @RequestBody Request request) {
        return blocking(() -> service.execute(access.diagnosticScope(identities.requireHuman(exchange),
                Values.id(), id), id, request.arguments(), "test"));
    }

    @PostMapping("/invoke")
    public Mono<HttpRequestService.Result> invoke(ServerWebExchange exchange, @PathVariable String id,
                                                  @Valid @RequestBody Request request) {
        return blocking(() -> service.execute(access.scope(identities.requireHuman(exchange), Values.id(), id),
                id, request.arguments(), "direct"));
    }

    @PutMapping("/credentials")
    public Mono<Map<String, Object>> credentials(ServerWebExchange exchange, @PathVariable String id,
                                                  @Valid @RequestBody Credentials request) {
        return blocking(() -> {
            service.saveCredentials(access.diagnosticScope(identities.requireHuman(exchange), Values.id(), id),
                    id, request.headers());
            return Map.of("configured", true);
        });
    }

    private static <T> Mono<T> blocking(Callable<T> call) {
        return Mono.fromCallable(call).subscribeOn(Schedulers.boundedElastic());
    }
}
