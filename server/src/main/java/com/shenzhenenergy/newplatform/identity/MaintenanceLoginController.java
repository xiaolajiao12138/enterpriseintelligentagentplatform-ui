package com.shenzhenenergy.newplatform.identity;

import com.shenzhenenergy.newplatform.core.ApiException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.core.env.Environment;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseCookie;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * 在模拟登录停用后，用部署口令登录已配置的账号。
 */
@RestController
public class MaintenanceLoginController {
    static final String PATH = "/api/auth/maintenance-login";
    private static final Logger LOG = LoggerFactory.getLogger(MaintenanceLoginController.class);
    private static final Pattern HEX_256 = Pattern.compile("[0-9a-f]{64}");
    private static final Duration LIFETIME = Duration.ofHours(1);

    private final IdentityService identities;
    private final Map<String, Account> accounts;
    private final boolean localProfile;

    public MaintenanceLoginController(IdentityService identities, Environment environment,
                                      @Value("${platform.maintenance-login.password-sha256:}") String passwordSha256) {
        this.identities = identities;
        this.localProfile = environment.matchesProfiles("local & !prod");
        boolean enabled = "disabled".equals(identities.identityMode());
        var configured = new LinkedHashMap<String, Account>();
        String adminId = UserHubService.LOCAL_ADMIN_ID;
        if (enabled && HEX_256.matcher(passwordSha256).matches()) {
            configured.put(adminId, new Account(adminId, passwordSha256.getBytes(StandardCharsets.US_ASCII)));
        } else if (!passwordSha256.isBlank()) {
            LOG.warn("maintenance_login_config outcome=DISABLED identityMode={} errorCode=MAINTENANCE_LOGIN_CONFIG_INVALID",
                    identities.identityMode());
        }
        if (enabled) {
            Binder.get(environment).bind("platform.maintenance-login.accounts", Bindable.mapOf(String.class, AccountSettings.class))
                    .orElse(Map.of()).forEach((name, settings) -> {
                        String userId = settings.userId();
                        String digest = settings.passwordSha256();
                        if (name.isBlank() || adminId.equals(name) || userId == null || userId.isBlank()
                                || adminId.equals(userId) || userId.startsWith("api-key:")
                                || digest == null || !HEX_256.matcher(digest).matches()) {
                            LOG.warn("maintenance_login_config outcome=DISABLED errorCode=MAINTENANCE_LOGIN_ACCOUNT_INVALID");
                            return;
                        }
                        configured.put(name, new Account(userId, digest.getBytes(StandardCharsets.US_ASCII)));
                    });
        }
        this.accounts = Map.copyOf(configured);
    }

    @PostMapping(path = PATH, consumes = MediaType.APPLICATION_JSON_VALUE)
    public Mono<Actor> login(@RequestBody Map<String, Object> body, ServerWebExchange exchange) {
        long started = System.nanoTime();
        String requestId = exchange.getAttribute("requestId");
        String traceId = exchange.getAttribute("traceId");
        var request = exchange.getRequest();
        var peer = request.getRemoteAddress();
        boolean loopback = peer != null && peer.getAddress().isLoopbackAddress();
        // HTTPS 由后端 TLS 或回环代理传入，开发代理覆盖客户端的转发头。
        boolean https = request.getSslInfo() != null
                || (loopback && "https".equals(request.getHeaders().getFirst("X-Forwarded-Proto")));
        Object selection = body.getOrDefault("userName", UserHubService.LOCAL_ADMIN_ID);
        String userName = selection instanceof String name ? name : "";
        exchange.getResponse().getHeaders().setCacheControl("no-store");
        return Mono.fromCallable(() -> {
                    if (accounts.isEmpty()) throw new ApiException(404, "NOT_FOUND", "应急登录入口未启用");
                    Actor caller = exchange.getAttribute("newplatform.actor");
                    if (caller != null && caller.apiKey())
                        throw new ApiException(403, "PERMISSION_DENIED", "API Key不能调用真人登录接口");
                    String host = request.getURI().getHost();
                    boolean localHttp = localProfile && loopback && ("localhost".equalsIgnoreCase(host)
                            || "127.0.0.1".equals(host) || "[::1]".equals(host));
                    if (!https && !localHttp) throw new ApiException(403, "HTTPS_REQUIRED", "请通过 HTTPS 使用应急登录入口");
                    Account account = accounts.get(userName);
                    if (account == null || !(body.get("password") instanceof String password) || !HEX_256.matcher(password).matches()
                            || !MessageDigest.isEqual(account.passwordDigest(), identities.digest(password).getBytes(StandardCharsets.US_ASCII))) {
                        throw new ApiException(401, "INVALID_CREDENTIALS", "应急账号或口令错误");
                    }
                    Actor actor = UserHubService.LOCAL_ADMIN_ID.equals(userName)
                            ? identities.localAdministrator("star 当前没有平台管理员权限")
                            : identities.actor(account.userId());
                    String session = identities.createBrowserSession(actor, LIFETIME);
                    exchange.getResponse().addCookie(ResponseCookie.from(IdentityService.COOKIE, session)
                            .httpOnly(true).secure(https).sameSite("Lax").path("/").maxAge(LIFETIME).build());
                    return actor;
                }).subscribeOn(Schedulers.boundedElastic()).doOnSuccess(actor -> LOG.info(
                        "maintenance_login outcome=SUCCESS requestId={} traceId={} userId={} userName={} https={} durationMs={}",
                        requestId, traceId, actor.userId(), userName, https, Duration.ofNanos(System.nanoTime() - started).toMillis()))
                .doOnError(error -> LOG.warn(
                        "maintenance_login outcome=FAILED requestId={} traceId={} durationMs={} errorCode={}",
                        requestId, traceId, Duration.ofNanos(System.nanoTime() - started).toMillis(),
                        error instanceof ApiException api ? api.code() : "INTERNAL_ERROR"));
    }

    public record AccountSettings(String userId, String passwordSha256) {
    }

    private record Account(String userId, byte[] passwordDigest) {
    }
}
