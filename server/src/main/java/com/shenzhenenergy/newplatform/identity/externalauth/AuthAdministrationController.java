package com.shenzhenenergy.newplatform.identity.externalauth;

import com.shenzhenenergy.newplatform.core.ApiException;
import com.shenzhenenergy.newplatform.core.PageRequest;
import com.shenzhenenergy.newplatform.identity.Actor;
import com.shenzhenenergy.newplatform.identity.IdentityService;
import com.shenzhenenergy.newplatform.persistence.externalauth.ExternalAuthData;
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
import java.util.Set;
import java.util.function.Supplier;

/** 认证管理不向API Key开放，所有列表使用数据库分页。 */
@RestController
@RequestMapping("/api/admin/auth")
public class AuthAdministrationController {
    private final ExternalAuthData data;
    private final AuthConfigurationService config;
    private final IdentityService identities;
    private final InvestmentIdentityBindingService investmentBindings;

    public AuthAdministrationController(ExternalAuthData data, AuthConfigurationService config, IdentityService identities,
                                        InvestmentIdentityBindingService investmentBindings) {
        this.data = data;
        this.config = config;
        this.identities = identities;
        this.investmentBindings = investmentBindings;
    }
    @GetMapping("/metadata") public Mono<?> metadata(ServerWebExchange e){Actor actor=admin(e);return io(()->config.metadata(actor));}

    @GetMapping("/root-organizations")
    public Mono<?> roots(ServerWebExchange e, @RequestParam(defaultValue = "1") int page, @RequestParam(defaultValue = "13") int pageSize, @RequestParam(required = false) String q) {
        admin(e);
        return io(() -> data.rootOrganizations(optional(q), new PageRequest(page, pageSize)));
    }
    @GetMapping("/connectors") public Mono<?> connectors(ServerWebExchange e,@RequestParam(defaultValue="1") int page,@RequestParam(defaultValue="20") int pageSize,@RequestParam(required=false) String q){admin(e);return io(()->data.connectors(optional(q),new PageRequest(page,pageSize)));}
    @PutMapping("/connectors/{id}") public Mono<?> connector(@PathVariable String id,@RequestBody Map<String,Object> body,ServerWebExchange e){Actor actor=admin(e);return io(()->config.saveConnector(actor,id,body));}
    @GetMapping("/entries") public Mono<?> entries(ServerWebExchange e,@RequestParam(defaultValue="1") int page,@RequestParam(defaultValue="20") int pageSize,@RequestParam(required=false) String connectorId){admin(e);return io(()->data.entries(optional(connectorId),new PageRequest(page,pageSize)));}
    @PutMapping("/entries/{id}") public Mono<?> entry(@PathVariable String id,@RequestBody Map<String,Object> body,ServerWebExchange e){Actor actor=admin(e);return io(()->config.saveEntry(actor,id,body));}
    @GetMapping("/login-events") public Mono<?> events(ServerWebExchange e,@RequestParam(defaultValue="1") int page,@RequestParam(defaultValue="20") int pageSize,@RequestParam(required=false) String connectorId,@RequestParam(required=false) String outcome){admin(e);if(optional(outcome)!=null&&!Set.of("SUCCESS","FAILED","REUSED").contains(outcome))throw new ApiException(400,"VALIDATION_FAILED","登录结果筛选无效");return io(()->data.loginEvents(optional(connectorId),optional(outcome),new PageRequest(page,pageSize)));}
    @GetMapping("/config-events") public Mono<?> changes(ServerWebExchange e,@RequestParam(defaultValue="1") int page,@RequestParam(defaultValue="20") int pageSize){admin(e);return io(()->data.configEvents(new PageRequest(page,pageSize)));}

    @PostMapping("/investment/identities/bind")
    public Mono<InvestmentIdentityBindingService.Result> bindInvestmentIdentities(
            @RequestBody InvestmentIdentityBindingService.Request request, ServerWebExchange exchange) {
        Actor actor = identities.requireHuman(exchange);
        return io(() -> investmentBindings.bind(actor, exchange.getRequiredAttribute("traceId"), request));
    }

    private Actor admin(ServerWebExchange e){Actor actor=identities.requireHuman(e);AuthConfigurationService.admin(actor);return actor;}
    private String optional(String text){return text==null||text.isBlank()?null:text;}
    private <T> Mono<T> io(Supplier<T> work){return Mono.fromCallable(work::get).subscribeOn(Schedulers.boundedElastic());}
}
