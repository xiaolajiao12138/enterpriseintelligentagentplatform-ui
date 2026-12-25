package com.shenzhenenergy.newplatform.identity;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/** 当前登录用户的侧栏菜单入口，数据库访问隔离到有界线程池。 */
@RestController
@RequestMapping("/api/navigation")
public class NavigationController {
    private final NavigationService navigation;
    private final IdentityService identities;

    /** 复用现有服务端认证身份和菜单授权计算。 */
    public NavigationController(NavigationService navigation,IdentityService identities) { this.navigation=navigation; this.identities=identities; }

    /** 返回菜单目录及本人通过资源包获得的菜单标识。 */
    @GetMapping
    public Mono<NavigationService.NavigationPermissions> navigation(ServerWebExchange exchange) {
        return Mono.fromCallable(()->navigation.navigation(identities.require(exchange))).subscribeOn(Schedulers.boundedElastic());
    }
}
