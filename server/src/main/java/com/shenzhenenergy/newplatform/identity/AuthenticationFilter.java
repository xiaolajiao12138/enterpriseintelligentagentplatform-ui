package com.shenzhenenergy.newplatform.identity;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.shenzhenenergy.newplatform.core.ApiException;
import com.shenzhenenergy.newplatform.openapi.ApiKeyAuditService;
import com.shenzhenenergy.newplatform.openapi.ApiKeyResponseObserver;
import com.shenzhenenergy.newplatform.openapi.ApiKeyService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpCookie;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Mono;
import reactor.core.publisher.SignalType;
import reactor.core.scheduler.Schedulers;

import java.time.Instant;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 在有界线程读取身份，Key按当前状态认证并保留请求计量关联。
 */
@Component @Order(Ordered.HIGHEST_PRECEDENCE+10)
public class AuthenticationFilter implements WebFilter {
    private static final Logger LOG=LoggerFactory.getLogger(AuthenticationFilter.class);
    private final IdentityService identities;private final ObjectMapper json;private final ApiKeyService keys;private final ApiKeyAuditService audits;
    /** 注入身份、Key目录、独立事务审计与安全错误序列化。 */
    public AuthenticationFilter(IdentityService identities,ObjectMapper json,ApiKeyService keys,ApiKeyAuditService audits){this.identities=identities;this.json=json;this.keys=keys;this.audits=audits;
    }

    /** 普通登录保持兼容；Key的资源准入由对应领域服务实时校验。 */
    @Override public Mono<Void> filter(ServerWebExchange exchange,WebFilterChain chain){
        String path=exchange.getRequest().getPath().value(),method=exchange.getRequest().getMethod().name();String trace=UUID.randomUUID().toString(),requestId=UUID.randomUUID().toString();
        exchange.getAttributes().put("traceId",trace);exchange.getAttributes().put("requestId",requestId);exchange.getResponse().getHeaders().set("X-Trace-Id",trace);exchange.getResponse().getHeaders().set("X-Request-Id",requestId);
        String token=token(exchange);boolean keyRequest=ApiKeyService.keyToken(token);
        if (!keyRequest && (!path.startsWith("/api/")
                || Set.of("/api/health", "/api/auth/mode", "/api/auth/login").contains(path)
                || ("POST".equals(method) && Set.of(MaintenanceLoginController.PATH, InvestmentToolAuthentication.VERIFY_PATH).contains(path)))) {
            return chain.filter(exchange);
        }
        String timestamp=Instant.now().toString();long started=System.nanoTime();AtomicReference<String> keyId=new AtomicReference<>(""),errorCode=new AtomicReference<>("");AtomicInteger failedStatus=new AtomicInteger();AtomicBoolean businessCancelled=new AtomicBoolean();
        ServerWebExchange observed=keyRequest?exchange.mutate().response(new ApiKeyResponseObserver(exchange.getResponse(),json,errorCode,businessCancelled)).build():exchange;
        return Mono.fromCallable(()->{
            if(keyRequest){keyId.set(keys.identify(token).orElse(""));String authorization=exchange.getRequest().getHeaders().getFirst(HttpHeaders.AUTHORIZATION);if(authorization==null||!authorization.startsWith("Bearer "))throw new ApiException(401,"API_KEY_INVALID","API Key必须通过Bearer调用");}
            Actor actor=identities.authenticate(token).withRequest(requestId);if(actor.apiKey())keys.requireEndpoint(actor,method,path);return actor;
        }).subscribeOn(Schedulers.boundedElastic()).flatMap(actor->{observed.getAttributes().put("newplatform.actor",actor);return chain.filter(observed);})
        .doOnError(error->{errorCode.set(error instanceof ApiException api?api.code():"INTERNAL_ERROR");failedStatus.set(error instanceof ApiException api?api.status():500);})
        .onErrorResume(ApiException.class,error->{if(observed.getResponse().isCommitted())return Mono.error(error);observed.getResponse().setStatusCode(HttpStatusCode.valueOf(error.status()));observed.getResponse().getHeaders().setContentType(MediaType.APPLICATION_JSON);try{return observed.getResponse().writeWith(Mono.just(observed.getResponse().bufferFactory().wrap(json.writeValueAsBytes(Map.of("code",error.code(),"message",error.getMessage(),"traceId",trace,"requestId",requestId)))));}catch(Exception serialization){return Mono.error(serialization);}})
        .doFinally(signal->{if(keyId.get().isBlank())return;
            boolean requestCancelled=signal==SignalType.CANCEL;int status=observed.getResponse().getStatusCode()==null?(failedStatus.get()>0?failedStatus.get():requestCancelled?499:200):observed.getResponse().getStatusCode().value();long duration=(System.nanoTime()-started)/1_000_000;
            // 请求业务链已经结束；调度独立短事务，不让旁路异常改变业务结果或回滚状态。
            try{Schedulers.boundedElastic().schedule(()->audits.record(keyId.get(),requestId,trace,method,path,status,errorCode.get(),duration,timestamp,businessCancelled.get(),requestCancelled));}
            catch(RuntimeException error){LOG.warn("API Key审计调度失败 keyId={} requestId={} errorType={} reason={}",keyId.get(),requestId,error.getClass().getSimpleName(),error.getMessage(),error);}
        });
    }
    /** Cookie和Bearer是原用户凭证通道，Key额外要求Bearer来源。 */
    public static String token(ServerWebExchange exchange){String bearer=exchange.getRequest().getHeaders().getFirst(HttpHeaders.AUTHORIZATION);if(bearer!=null&&bearer.startsWith("Bearer "))return bearer.substring(7);HttpCookie cookie=exchange.getRequest().getCookies().getFirst(IdentityService.COOKIE);return cookie==null?null:cookie.getValue();}
}
