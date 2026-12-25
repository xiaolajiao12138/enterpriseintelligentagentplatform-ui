package com.shenzhenenergy.newplatform.identity;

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

/** 平台角色与角色分配接口，身份字段不在这里修改。 */
@RestController @RequestMapping("/api")
public class RoleController {
    private final RoleService roles;private final IdentityService identities;
    public RoleController(RoleService roles,IdentityService identities){this.roles=roles;this.identities=identities;}
    @GetMapping("/roles") public Mono<?> list(ServerWebExchange e){Actor a=identities.require(e);return io(()->roles.list(a));}
    @PostMapping("/roles") public Mono<?> create(@RequestBody Map<String,Object> body,ServerWebExchange e){Actor a=identities.require(e);return io(()->roles.save(a,null,body));}
    @PutMapping("/roles/{id}") public Mono<?> update(@PathVariable String id,@RequestBody Map<String,Object> body,ServerWebExchange e){Actor a=identities.require(e);return io(()->roles.save(a,id,body));}
    @GetMapping("/role-assignments") public Mono<?> assignments(@RequestParam(required=false) String roleId,@RequestParam(required=false) String subjectType,@RequestParam(required=false) String subjectId,ServerWebExchange e){Actor a=identities.require(e);return io(()->roles.assignments(a,roleId,subjectType,subjectId));}
    @PostMapping("/role-assignments") public Mono<?> assign(@RequestBody Map<String,Object> body,ServerWebExchange e){Actor a=identities.require(e);return io(()->roles.assign(a,body));}

    @PostMapping("/role-assignments/batch")
    public Mono<?> assignBatch(@RequestBody Map<String, Object> body, ServerWebExchange e) {
        Actor a = identities.require(e);
        return io(() -> roles.assignBatch(a, body));
    }
    @DeleteMapping("/role-assignments/{id}") public Mono<?> revoke(@PathVariable String id,ServerWebExchange e){Actor a=identities.require(e);return io(()->{roles.revoke(a,id);return Map.of("revoked",true);});}
    private <T>Mono<T> io(Callable<T> work){return Mono.fromCallable(work).subscribeOn(Schedulers.boundedElastic());}
}
