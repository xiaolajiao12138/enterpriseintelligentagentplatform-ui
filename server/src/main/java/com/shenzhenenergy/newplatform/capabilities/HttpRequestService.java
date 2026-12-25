package com.shenzhenenergy.newplatform.capabilities;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.shenzhenenergy.newplatform.core.ApiException;
import com.shenzhenenergy.newplatform.core.Values;
import com.shenzhenenergy.newplatform.identity.AccessService;
import com.shenzhenenergy.newplatform.identity.ExecutionScope;
import com.shenzhenenergy.newplatform.identity.InvestmentToolAuthentication;
import com.shenzhenenergy.newplatform.integration.gims.AgentExternalApiClient;
import com.shenzhenenergy.newplatform.persistence.identity.IdentityData;
import io.netty.channel.ChannelOption;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ssl.SslBundles;
import org.springframework.core.io.buffer.DataBufferLimitException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.client.reactive.ReactorClientHttpConnector;
import org.springframework.stereotype.Service;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.reactive.function.client.WebClientRequestException;
import reactor.netty.http.Http11SslContextSpec;
import reactor.netty.http.client.HttpClient;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeoutException;
import java.util.stream.Collectors;

/** 带发布快照和出站限制的只读 HTTP 执行入口。 */
@Service
public class HttpRequestService {
    private static final Logger log = LoggerFactory.getLogger(HttpRequestService.class);
    private static final String CALLER_HEADER = "x-agentPlatform-user";
    private static final String INVESTMENT_TOOLS_PATH = "/api/proxy/agent-service/api/internal/investment-tools/";
    private static final Set<String> INVESTMENT_TOOLS = Set.of(
            "list_authorized_projects", "get_project_info", "get_project_phase_progress", "get_template_configuration",
            "query_capital_report_data", "generate_project_flow_html", "query_customer_business",
            "query_handling_guide_template_items", "create_handling_guide", "generate_shenneng_ppt");
    private static final byte[] EMPTY = new byte[0];
    private final AccessService access;
    private final IdentityData identities;
    private final HttpRequestCredentials credentials;
    private final AgentExternalApiClient gims;
    private final WebClient client;
    private final WebClient investmentToolClient;
    private final String investmentToolOrigin;
    private final InvestmentToolAuthentication investmentAuthentication;
    private final URI investmentBearerBase;
    private final Set<String> allowedOrigins;

    HttpRequestService(AccessService access, IdentityData identities, HttpRequestCredentials credentials, AgentExternalApiClient gims,
                       @Value("${platform.http-requests.allowed-origins:}") String allowedOrigins,
                       @Value("${platform.http-requests.investment-tool-origin:}") String investmentOrigin,
                       @Value("${platform.http-requests.investment-tool-tls-bundle:}") String investmentBundle,
                       SslBundles sslBundles, InvestmentToolAuthentication investmentAuthentication,
                       @Value("${platform.http-requests.investment-tool-bearer-base-url:}") String investmentBearerBase) {
        this.access = access;
        this.identities = identities;
        this.credentials = credentials;
        this.gims = gims;
        this.investmentAuthentication = investmentAuthentication;
        this.allowedOrigins = Arrays.stream(allowedOrigins.split(",")).map(String::strip).filter(s -> !s.isEmpty())
                .map(HttpRequestService::configuredOrigin).collect(Collectors.toUnmodifiableSet());
        this.investmentBearerBase = investmentBearerBase.isBlank() ? null : CapabilitySupport.httpUri(investmentBearerBase.strip());
        if (this.investmentBearerBase != null && (!"https".equals(this.investmentBearerBase.getScheme())
                || this.investmentBearerBase.getRawQuery() != null
                || !this.allowedOrigins.contains(HttpRequestDefinition.origin(this.investmentBearerBase)))) {
            throw new IllegalArgumentException("投资工具 Bearer 网关地址须使用已登记的 HTTPS 源");
        }
        HttpClient http = HttpClient.create().option(ChannelOption.CONNECT_TIMEOUT_MILLIS, 10_000)
                .followRedirect(false).disableRetry(true);
        var builder = WebClient.builder().codecs(codecs -> codecs.defaultCodecs().maxInMemorySize(1024 * 1024));
        this.client = builder.clone().clientConnector(new ReactorClientHttpConnector(http)).build();
        this.investmentToolOrigin = investmentOrigin.isBlank() ? "" : configuredOrigin(investmentOrigin.strip());
        if (investmentToolOrigin.isEmpty() && investmentBundle.isBlank()) {
            this.investmentToolClient = client;
        } else {
            if (!investmentToolOrigin.startsWith("https://") || !this.allowedOrigins.contains(investmentToolOrigin)
                    || investmentBundle.isBlank()) {
                throw new IllegalArgumentException("投资工具须配置已登记的 HTTPS 源和客户端证书包");
            }
            var managers = sslBundles.getBundle(investmentBundle.strip()).getManagers();
            var context = Http11SslContextSpec.forClient().configure(ssl -> ssl
                    .keyManager(managers.getKeyManagerFactory()).trustManager(managers.getTrustManagerFactory()));
            this.investmentToolClient = builder.clientConnector(new ReactorClientHttpConnector(
                    http.secure(ssl -> ssl.sslContext(context)))).build();
        }
    }

    public record Result(int statusCode, long elapsedMs, String method, Map<String, Object> result, String traceId) {}

    private record Response(int status, byte[] body) {}

    /** 调度和绑定工具在发送前检查资源仍在当前授权的执行图中。 */
    public Result invoke(ExecutionScope scope, String resourceId, Map<String, Object> arguments, String source) {
        access.requireUse(scope, resourceId);
        return execute(scope, resourceId, arguments, source);
    }

    /** Controller 已建立当前真人的发布或诊断快照。 */
    Result execute(ExecutionScope scope, String resourceId, Map<String, Object> arguments, String source) {
        long start = System.nanoTime();
        String requestId = UUID.randomUUID().toString();
        String method = "";
        int status = 0;
        long version = 0;
        try {
            var resource = resource(scope, resourceId);
            version = Values.number(resource, "publishedVersion", 0);
            var config = Values.object(resource, "config");
            method = HttpRequestDefinition.method(config);
            if ("test".equals(source)) HttpRequestDefinition.validate(config);
            var request = HttpRequestDefinition.prepare(config, arguments);
            requireOrigin(request.uri());
            var secretHeaders = authentication(scope, resourceId, config, request);
            var headers = outgoingHeaders(scope, request, secretHeaders, false);
            try {
                var response = send(scope.runId(), requestId, request, headers, config);
                status = response.status();
                if (!successfulStatus(config, status)) {
                    throw new ApiException(502, "HTTP_UPSTREAM_STATUS", "上游 HTTP 状态 " + status);
                }
                var secretValues = new ArrayList<>(secretHeaders.values());
                if (headers.containsKey(HttpHeaders.AUTHORIZATION))
                    secretValues.add(headers.get(HttpHeaders.AUTHORIZATION));
                var result = decode(config, status, response.body(), secretValues);
                long elapsed = elapsedMs(start);
                log.info("http_request_succeeded source={} resourceId={} version={} method={} status={} elapsedMs={} traceId={} requestId={}",
                        source, resourceId, version, method, status, elapsed, scope.runId(), requestId);
                return new Result(status, elapsed, method, result, scope.runId());
            } catch (WebClientRequestException error) {
                throw new ApiException(502, "HTTP_CONNECTION_FAILED", "HTTP 请求连接失败");
            } catch (DataBufferLimitException error) {
                throw new ApiException(502, "HTTP_RESPONSE_TOO_LARGE", "HTTP 请求响应超过 1 MiB");
            }
        } catch (RuntimeException error) {
            String code = error instanceof ApiException api ? api.code() : "HTTP_REQUEST_FAILED";
            log.warn("http_request_failed source={} resourceId={} version={} method={} status={} elapsedMs={} code={} traceId={} requestId={}",
                    source, resourceId, version, method, status, elapsedMs(start), code, scope.runId(), requestId);
            throw error;
        }
    }

    void saveCredentials(ExecutionScope scope, String resourceId, Map<String, Object> supplied) {
        var config = Values.object(resource(scope, resourceId), "config");
        if (!"HEADERS".equals(HttpRequestDefinition.authMode(config))) {
            throw new ApiException(422, "VALIDATION_FAILED", "请先保存使用凭证请求头的草稿");
        }
        requireOrigin(HttpRequestDefinition.templateUri(Values.text(config, "url")));
        credentials.save(resourceId, config, supplied);
        log.info("http_request_credentials_saved resourceId={} traceId={}", resourceId, scope.runId());
    }

    Map<String, Object> preview(ExecutionScope scope, String resourceId, Map<String, Object> arguments) {
        var config = Values.object(resource(scope, resourceId), "config");
        HttpRequestDefinition.validate(config);
        var plan = HttpRequestDefinition.prepare(config, arguments);
        requireOrigin(plan.uri());
        var headers = outgoingHeaders(scope, plan, authentication(scope, resourceId, config, plan), true);
        if (!plan.contentType().isEmpty()) headers.put("content-type", plan.contentType());
        return Map.of("method", plan.method(), "url", plan.uri().toASCIIString(), "headers", headers,
                "bodyEncoding", Values.text(config, "bodyEncoding", "POST".equals(plan.method()) ? "JSON" : "NONE"));
    }

    private Map<String, String> authentication(ExecutionScope scope, String resourceId, Map<String, Object> config,
                                                HttpRequestDefinition.Request request) {
        HttpRequestDefinition.requireSigningAuthority(scope.actor(), config);
        return "GIMS".equals(HttpRequestDefinition.authMode(config))
                ? gims.httpRequestHeaders(request.uri()) : credentials.resolve(resourceId, config);
    }

    private Map<String, String> outgoingHeaders(ExecutionScope scope, HttpRequestDefinition.Request request,
                                                 Map<String, String> secretHeaders, boolean preview) {
        var headers = new LinkedHashMap<>(request.headers());
        secretHeaders.forEach((name, value) -> headers.put(name, preview ? "[REDACTED]" : value));
        // 已发布配置及旧凭证也可能包含同名请求头，出站前统一以执行身份为准。
        headers.keySet().removeIf(CALLER_HEADER::equalsIgnoreCase);
        String investmentTool = investmentBearerTool(request);
        if (investmentTool != null && scope.actor().apiKey()) {
            throw new ApiException(403, "HTTP_CALLER_REQUIRED", "投资工具要求真人调用身份");
        }
        if (!scope.actor().apiKey()) {
            String userName = identities.findUser(scope.actor().userId())
                    .map(user -> Values.text(user.data(), "userName").strip())
                    .filter(name -> !name.isBlank())
                    .orElseThrow(() -> new ApiException(424, "HTTP_CALLER_USER_NAME_UNAVAILABLE", "当前执行用户缺少登录账号"));
            headers.put(CALLER_HEADER, userName);
            if (investmentTool != null) {
                headers.keySet().removeIf(HttpHeaders.AUTHORIZATION::equalsIgnoreCase);
                headers.put(HttpHeaders.AUTHORIZATION, preview ? "[REDACTED]"
                        : "Bearer " + investmentAuthentication.issue(investmentTool, userName));
            }
        }
        return headers;
    }

    /**
     * 只向部署登记的网关源和固定 POST 工具路由发送用户凭证。
     */
    private String investmentBearerTool(HttpRequestDefinition.Request request) {
        if (investmentBearerBase == null || !"POST".equals(request.method())
                || !HttpRequestDefinition.origin(investmentBearerBase).equals(HttpRequestDefinition.origin(request.uri()))) {
            return null;
        }
        String prefix = investmentBearerBase.getRawPath().replaceFirst("/$", "") + INVESTMENT_TOOLS_PATH;
        String path = request.uri().getRawPath();
        if (!path.startsWith(prefix)) return null;
        String tool = path.substring(prefix.length());
        return INVESTMENT_TOOLS.contains(tool) ? tool : null;
    }

    static Map<String, Object> resource(ExecutionScope scope, String resourceId) {
        var resource = CapabilitySupport.resource(scope, resourceId);
        if (!"HTTP_REQUEST".equals(resource.get("type"))) {
            throw new ApiException(422, "HTTP_REQUEST_TYPE_REQUIRED", "请选择 HTTP 请求能力");
        }
        return resource;
    }

    private Response send(String traceId, String requestId, HttpRequestDefinition.Request plan,
                          Map<String, String> outgoingHeaders, Map<String, Object> config) {
        // 客户端证书只用于登记的投资网关及工具路径。
        String path = plan.uri().getRawPath();
        var transport = "POST".equals(plan.method()) && path.startsWith(INVESTMENT_TOOLS_PATH)
                && INVESTMENT_TOOLS.contains(path.substring(INVESTMENT_TOOLS_PATH.length()))
                && investmentToolOrigin.equals(HttpRequestDefinition.origin(plan.uri())) ? investmentToolClient : client;
        WebClient.RequestBodySpec spec = transport.method(HttpMethod.valueOf(plan.method())).uri(plan.uri())
                .headers(headers -> {
                    outgoingHeaders.forEach(headers::set);
                    headers.set("X-Trace-Id", traceId);
                    headers.set("X-Request-Id", requestId);
                });
        if (!plan.contentType().isEmpty()) {
            spec.contentType(MediaType.parseMediaType(plan.contentType()))
                    .bodyValue(plan.body().getBytes(StandardCharsets.UTF_8));
        }
        return spec.exchangeToMono(response -> {
            int status = response.statusCode().value();
            if (!successfulStatus(config, status)) return response.releaseBody().thenReturn(new Response(status, EMPTY));
            return response.bodyToMono(byte[].class).defaultIfEmpty(EMPTY).map(body -> new Response(status, body));
        }).timeout(Duration.ofSeconds(plan.timeout()))
                .onErrorMap(TimeoutException.class, error -> new ApiException(504, "HTTP_TIMEOUT", "HTTP 请求超时"))
                .block();
    }

    private static boolean successfulStatus(Map<String, Object> config, int status) {
        if (config.get("successStatusCodes") instanceof List<?> codes && !codes.isEmpty()) {
            return codes.stream().anyMatch(code -> code instanceof Number value && value.intValue() == status);
        }
        return status >= 200 && status < 300;
    }

    private static Map<String, Object> decode(Map<String, Object> config, int status,
                                              byte[] bytes, Collection<String> secretValues) {
        List<String> redact = new ArrayList<>();
        for (String value : secretValues) {
            redact.add(value);
            if (value.regionMatches(true, 0, "Bearer ", 0, 7)) redact.add(value.substring(7).strip());
        }
        var mapping = Values.object(config, "outputMapping");
        var condition = Values.object(config, "successCondition");
        var result = new LinkedHashMap<String, Object>();
        String type = HttpRequestDefinition.responseType(config);
        if ("TEXT".equals(type)) {
            result.put("data", scrubText(new String(bytes, StandardCharsets.UTF_8), redact));
        } else if ("JSON".equals(type) && (status != 204 || !condition.isEmpty() || !mapping.isEmpty())) {
            JsonNode raw;
            try {
                raw = CapabilitySupport.JSON.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readTree(bytes);
            } catch (java.io.IOException error) {
                throw new ApiException(502, "HTTP_RESPONSE_INVALID", "上游返回的 JSON 无效");
            }
            if (raw == null || raw.isMissingNode()) throw new ApiException(502, "HTTP_RESPONSE_INVALID", "上游未返回 JSON");
            if (!condition.isEmpty() && !raw.at(HttpRequestDefinition.pointer(condition.get("pointer")))
                    .equals(CapabilitySupport.JSON.valueToTree(condition.get("equals")))) {
                throw new ApiException(502, "HTTP_BUSINESS_REJECTED", "上游响应不符合配置的业务成功条件");
            }
            if (mapping.isEmpty()) {
                result.put("data", scrub(CapabilitySupport.JSON.convertValue(raw, Object.class), redact));
            } else {
                for (var entry : mapping.entrySet()) {
                    var value = raw.at(HttpRequestDefinition.pointer(entry.getValue()));
                    if (!value.isMissingNode()) {
                        result.put(entry.getKey(), scrub(CapabilitySupport.JSON.convertValue(value, Object.class), redact));
                    }
                }
            }
        }
        var schema = CapabilityService.outputValidator(config);
        if (schema != null && !schema.validate(CapabilitySupport.JSON.valueToTree(result)).isEmpty()) {
            throw new ApiException(502, "HTTP_RESPONSE_INVALID", "上游结果不符合已发布的输出 Schema");
        }
        return result;
    }

    private static Object scrub(Object value, List<String> secrets) {
        if (secrets.isEmpty() || value == null) return value;
        if (value instanceof String text) return scrubText(text, secrets);
        if (value instanceof Map<?, ?> map) {
            var safe = new LinkedHashMap<String, Object>();
            map.forEach((key, item) -> safe.put(scrubText(String.valueOf(key), secrets), scrub(item, secrets)));
            return safe;
        }
        if (value instanceof List<?> items) return items.stream().map(item -> scrub(item, secrets)).toList();
        return secrets.contains(String.valueOf(value)) ? "[REDACTED]" : value;
    }

    private static String scrubText(String text, List<String> secrets) {
        for (String secret : secrets) if (!secret.isEmpty()) text = text.replace(secret, "[REDACTED]");
        return text;
    }

    private static long elapsedMs(long start) {
        return (System.nanoTime() - start) / 1_000_000L;
    }

    private void requireOrigin(URI url) {
        if (!allowedOrigins.contains(HttpRequestDefinition.origin(url))) {
            throw new ApiException(403, "HTTP_ORIGIN_DENIED", "HTTP 请求服务地址未在部署配置中登记");
        }
    }

    private static String configuredOrigin(String value) {
        URI uri = CapabilitySupport.httpUri(value);
        if ((!uri.getRawPath().isEmpty() && !"/".equals(uri.getRawPath())) || uri.getRawQuery() != null) {
            throw new IllegalArgumentException("HTTP 请求允许地址须为 scheme://host[:port]");
        }
        return HttpRequestDefinition.origin(uri);
    }
}
