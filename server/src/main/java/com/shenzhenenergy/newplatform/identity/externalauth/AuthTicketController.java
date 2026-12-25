package com.shenzhenenergy.newplatform.identity.externalauth;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.shenzhenenergy.newplatform.core.ApiException;
import com.shenzhenenergy.newplatform.identity.Actor;
import com.shenzhenenergy.newplatform.identity.IdentityService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.buffer.DataBufferLimitException;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseCookie;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.function.Supplier;

/**
 * 验证浏览器的业务登录态，并通过 HttpOnly Cookie 下发平台会话。
 */
@Controller
public class AuthTicketController {
    private static final Logger LOG = LoggerFactory.getLogger(AuthTicketController.class);
    private static final String INVESTMENT_ENTRY = "investment";

    private final AuthTicketService service;
    private final ObjectMapper json;
    public AuthTicketController(AuthTicketService service,ObjectMapper json){this.service=service;this.json=json;}
    @RequestMapping(path="/auth/ticket/{entryCode}",method={RequestMethod.GET,RequestMethod.POST})
    public Mono<Void> ticket(@PathVariable String entryCode,ServerWebExchange exchange) {
        return authenticate(entryCode, exchange, false);
    }

    /**
     * 按当前投资 Cookie 签发平台会话，成功用 204 响应页内请求。
     */
    @PostMapping("/auth/ticket/" + INVESTMENT_ENTRY + "/exchange")
    public Mono<Void> exchangeInvestmentSession(ServerWebExchange exchange) {
        return authenticate(INVESTMENT_ENTRY, exchange, true);
    }

    private Mono<Void> authenticate(String entryCode, ServerWebExchange exchange, boolean cookieExchange) {
        Actor actor = exchange.getAttribute("newplatform.actor");
        if (actor != null && actor.apiKey()) {
            return Mono.error(new ApiException(403, "PERMISSION_DENIED", "API Key不能调用真人认证入口"));
        }
        long started = System.nanoTime();
        String requestId = exchange.getAttribute("requestId");
        String traceId = exchange.getAttribute("traceId");
        exchange.getResponse().getHeaders().setCacheControl("no-store");
        exchange.getResponse().getHeaders().set("Referrer-Policy", "no-referrer");

        return io(() -> service.resolve(entryCode, cookieExchange ? null
                : single(exchange.getRequest().getQueryParams().get("target"))))
                .flatMap(context -> {
                    if (cookieExchange) {
                        // 限定固定查人协议，避免误配置时把整条 Cookie 交给标准票据接口。
                        if (!InvestmentAuthAdapter.usesCookieSession(context.connector())) {
                            return Mono.error(new ApiException(409, "AUTH_CONFIGURATION_CHANGED",
                                    "投资会话兑换须配置投资 Cookie 查人接口"));
                        }
                        return io(() -> {
                            String cookie = required(single(exchange.getRequest().getHeaders().get(HttpHeaders.COOKIE)));
                            return service.login(context, cookie, requestId, traceId, started);
                        });
                    }
                    var cookie = exchange.getRequest().getCookies().getFirst(IdentityService.COOKIE);
                    return io(() -> service.reuse(context, cookie == null ? null : cookie.getValue(),
                            requestId, traceId, started))
                            .switchIfEmpty(Mono.defer(() -> extract(context, exchange)
                                    .flatMap(value -> io(() -> service.login(context, value, requestId, traceId, started)))));
                })
                .flatMap(result -> respond(result, exchange, cookieExchange))
                .doOnSuccess(ignored -> {
                    if (cookieExchange) {
                        LOG.info("investment_session_exchange outcome=SUCCESS requestId={} traceId={} durationMs={}",
                                requestId, traceId, Duration.ofNanos(System.nanoTime() - started).toMillis());
                    }
                })
                .onErrorResume(error -> {
                    ApiException safe;
                    if (error instanceof ApiException api) {
                        safe = api;
                    } else if (error instanceof DataBufferLimitException) {
                        safe = new ApiException(413, "AUTH_TICKET_INVALID", "票据请求超过大小限制");
                    } else {
                        safe = new ApiException(500, "AUTH_INTERNAL_ERROR", "平台认证处理失败");
                    }
                    if (cookieExchange) {
                        LOG.warn("investment_session_exchange outcome=FAILED requestId={} traceId={} durationMs={} errorCode={}",
                                requestId, traceId, Duration.ofNanos(System.nanoTime() - started).toMillis(), safe.code());
                    }
                    return io(() -> {
                        service.failure(entryCode, requestId, traceId, started, safe.code());
                        return true;
                    }).then(Mono.error(safe));
                });
    }
    private Mono<String> extract(AuthTicketService.Context context,ServerWebExchange exchange) {
        String name=context.entry().credentialName;
        return switch(context.entry().credentialLocation) {
            case "QUERY" -> Mono.fromSupplier(()->required(single(exchange.getRequest().getQueryParams().get(name))));
            case "HEADER" -> Mono.fromSupplier(()->required(single(exchange.getRequest().getHeaders().get(name))));
            case "COOKIE" -> Mono.fromSupplier(()->{var cookies=exchange.getRequest().getCookies().get(name);return required(cookies==null?null:single(cookies.stream().map(org.springframework.http.HttpCookie::getValue).toList()));});
            case "FORM" -> {requirePost(exchange);yield exchange.getFormData().map(form->required(single(form.get(name))));}
            case "JSON" -> {
                requirePost(exchange);
                yield DataBufferUtils.join(exchange.getRequest().getBody(),16*1024).switchIfEmpty(Mono.error(ticketInvalid())).flatMap(buffer->{
                    byte[] bytes=new byte[buffer.readableByteCount()];buffer.read(bytes);DataBufferUtils.release(buffer);
                    return io(()->{try{Object body=json.readValue(bytes,Object.class);if(body instanceof java.util.Map<?,?> map&&map.get(name) instanceof String value)return required(value);throw ticketInvalid();}catch(java.io.IOException error){throw ticketInvalid();}});
                });
            }
            default -> Mono.error(ticketInvalid());
        };
    }

    private Mono<Void> respond(AuthTicketService.LoginResult result, ServerWebExchange exchange, boolean cookieExchange) {
        var response = exchange.getResponse();
        if (result.token() != null) {
            response.addCookie(ResponseCookie.from(IdentityService.COOKIE, result.token())
                    .httpOnly(true).secure(true).sameSite("Lax").path("/").maxAge(Duration.ofHours(8)).build());
        }
        if (cookieExchange) {
            response.setStatusCode(HttpStatus.NO_CONTENT);
        } else {
            response.setStatusCode(HttpStatus.SEE_OTHER);
            response.getHeaders().setLocation(URI.create(result.target()));
        }
        return response.setComplete();
    }
    private static String single(List<String> values){if(values==null||values.isEmpty())return null;if(values.size()!=1)throw ticketInvalid();return values.getFirst();}
    private static String required(String value){if(value==null)throw ticketInvalid();return value;}
    private static void requirePost(ServerWebExchange exchange){if(exchange.getRequest().getMethod()!=org.springframework.http.HttpMethod.POST)throw new ApiException(405,"AUTH_METHOD_INVALID","该认证入口须使用POST提交票据");}
    private static ApiException ticketInvalid(){return new ApiException(401,"AUTH_TICKET_INVALID","登录票据缺失或字段不唯一");}
    private static <T> Mono<T> io(Supplier<T> work){return Mono.fromCallable(work::get).subscribeOn(Schedulers.boundedElastic());}
}
