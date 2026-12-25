package com.shenzhenenergy.newplatform.runtime;

import com.shenzhenenergy.newplatform.identity.IdentityService;
import java.util.Map;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

@RestController
@RequestMapping("/api/creation-proposals")
public final class CreationController {
    private final IdentityService identity;private final CreationService creation;
    public CreationController(IdentityService identity,CreationService creation){this.identity=identity;this.creation=creation;}
    @GetMapping("/{id}")public Mono<Map<String,Object>> get(ServerWebExchange exchange,@PathVariable String id){return Mono.fromCallable(()->creation.get(identity.require(exchange),id)).subscribeOn(Schedulers.boundedElastic());}
    @PostMapping("/{id}/actions")public Mono<Map<String,Object>> action(ServerWebExchange exchange,@PathVariable String id,@RequestBody Map<String,Object> body){return Mono.fromCallable(()->creation.action(identity.require(exchange),id,body)).subscribeOn(Schedulers.boundedElastic());}
    @PostMapping("/{id}/continuations")public Mono<Map<String,Object>> continueRemaining(ServerWebExchange exchange,@PathVariable String id,@RequestBody Map<String,Object> body){return Mono.fromCallable(()->creation.continuation(identity.require(exchange),id,body)).subscribeOn(Schedulers.boundedElastic());}
}
