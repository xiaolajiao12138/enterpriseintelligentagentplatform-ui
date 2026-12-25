package com.shenzhenenergy.newplatform.identity.externalauth;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.shenzhenenergy.newplatform.core.ApiException;
import com.shenzhenenergy.newplatform.persistence.externalauth.AuthConnectorRow;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Mono;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 仅处理受控地址、网络超时及安全错误；鉴权、参数与响应转换由业务代码维护。
 */
@Component
public class ExternalAuthClient {
    private static final Logger log = LoggerFactory.getLogger(ExternalAuthClient.class);
    private static final ObjectMapper DIAGNOSTIC_JSON = new ObjectMapper().enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private final WebClient client;

    public ExternalAuthClient(WebClient.Builder builder) {
        this.client = builder.clone().codecs(c -> c.defaultCodecs().maxInMemorySize(256 * 1024)).build();
    }

    public WebClient.RequestBodySpec request(AuthConnectorRow config, BusinessAuthAdapter.AuthAttempt attempt, HttpMethod method) {
        return client.method(method).uri(URI.create(config.verifyUrl)).accept(MediaType.APPLICATION_JSON)
                .header("X-Request-Id", attempt.requestId()).header("X-Protocol-Version", "1").header("X-Timestamp", Instant.now().toString());
    }

    private static Map<String, String> safeHeaders(HttpHeaders headers) {
        var result = new LinkedHashMap<String, String>();
        headers.forEach((name, values) -> result.put(name, switch (name.toLowerCase(Locale.ROOT)) {
            case "accept", "x-request-id", "x-protocol-version", "x-timestamp", "timestamp" ->
                    String.join(", ", values);
            default -> "[REDACTED]";
        }));
        return result;
    }

    private static List<Map<String, Object>> cookieMetadata(String header) {
        return Arrays.stream(header.split(";")).map(String::strip).map(pair -> {
            int separator = pair.indexOf('=');
            String name = separator > 0 ? pair.substring(0, separator).strip() : "";
            return Map.<String, Object>of("name", name.matches("[A-Za-z0-9_.$-]{1,128}") ? name : "[invalid]",
                    "valueLength", pair.length() - separator - 1);
        }).toList();
    }

    private static String fingerprint(String header) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(header.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException error) {
            return "-";
        }
    }

    private static String mediaType(String header) {
        if (header == null) return "-";
        String type = header.split(";", 2)[0].strip();
        return type.matches("[A-Za-z0-9.+_-]{1,32}/[A-Za-z0-9.+_-]{1,64}") ? type : "[invalid]";
    }

    private static Map<String, Object> summarizeErrorBody(byte[] body) {
        if (body.length == 0) return Map.of("type", "EMPTY");
        try {
            return summarizeBody(DIAGNOSTIC_JSON.readValue(body, Object.class));
        } catch (IOException error) {
            return Map.of("type", "NON_JSON", "byteLength", body.length);
        }
    }

    /**
     * 上游查人正文可能含凭据或人员资料，仅提取诊断所需的业务码和结构。
     */
    private static Map<String, Object> summarizeBody(Object value) {
        if (value == null) return Map.of("type", "EMPTY");
        if (!(value instanceof Map<?, ?> body)) return Map.of("type", "JSON_VALUE");
        var result = new LinkedHashMap<String, Object>();
        result.put("type", "JSON_OBJECT");
        if (body.get("code") instanceof Number code) result.put("code", code.longValue());
        if (body.get("msg") instanceof String message) result.put("msgLength", message.length());
        result.put("dataPresent", body.get("data") != null);
        if (body.get("data") instanceof Map<?, ?> data) {
            result.put("subjectPresent", data.get("subject") != null);
            if (data.get("organizationPaths") instanceof List<?> paths)
                result.put("organizationPathCount", paths.size());
        }
        return result;
    }

    /**
     * 记录投资查人适配器已组装的出站请求及上游返参。
     */
    Map<String, Object> exchangeInvestmentCookie(AuthConnectorRow config, BusinessAuthAdapter.AuthAttempt attempt,
                                                 WebClient.RequestHeadersSpec<?> request) {
        URI target = URI.create(config.verifyUrl);
        request.headers(headers -> {
            String cookie = headers.getFirst(HttpHeaders.COOKIE);
            log.info("投资 Cookie 校验出站 method=GET host={} path={} connectorId={} requestId={} requestHeaders={} cookies={} cookieSha256={}",
                    target.getHost(), target.getPath(), config.id, attempt.requestId(), safeHeaders(headers),
                    cookieMetadata(cookie), fingerprint(cookie));
        });
        return exchange(config, request, attempt.requestId());
    }

    public Map<String, Object> exchange(AuthConnectorRow config, WebClient.RequestHeadersSpec<?> request) {
        return exchange(config, request, null);
    }

    private Map<String, Object> exchange(AuthConnectorRow config, WebClient.RequestHeadersSpec<?> request, String investmentRequestId) {
        Mono<Object> payload = request.exchangeToMono(response -> {
            if (investmentRequestId != null) {
                HttpHeaders headers = response.headers().asHttpHeaders();
                String contentType = headers.getFirst(HttpHeaders.CONTENT_TYPE);
                log.info("投资 Cookie 校验上游响应 requestId={} httpStatus={} contentType={} hasLocation={}",
                        investmentRequestId, response.statusCode().value(), mediaType(contentType),
                        headers.getFirst(HttpHeaders.LOCATION) != null);
            }
            if (!response.statusCode().is2xxSuccessful()) {
                Mono<Void> body = investmentRequestId == null ? response.releaseBody() : response.bodyToMono(byte[].class)
                        .defaultIfEmpty(new byte[0])
                        .doOnNext(bytes -> log.info("投资 Cookie 校验上游返参 requestId={} responseBody={}",
                                investmentRequestId, summarizeErrorBody(bytes)))
                        .then();
                return body.then(Mono.error(new ApiException(502, "AUTH_UPSTREAM_UNAVAILABLE", "业务系统认证接口返回失败状态")));
            }
            return response.bodyToMono(Object.class)
                    .doOnSuccess(value -> {
                        if (investmentRequestId != null) {
                            log.info("投资 Cookie 校验上游返参 requestId={} responseBody={}",
                                    investmentRequestId, summarizeBody(value));
                        }
                    })
                    .switchIfEmpty(Mono.error(new ApiException(502, "AUTH_RESPONSE_INVALID", "业务系统认证接口返回空响应")));
        }).timeout(Duration.ofSeconds(config.timeoutSeconds));
        if (investmentRequestId != null) {
            payload = payload.doOnError(error -> {
                if (!(error instanceof ApiException)) {
                    Throwable cause = error.getCause();
                    log.warn("投资 Cookie 校验出站异常 requestId={} errorType={} causeType={}",
                            investmentRequestId, error.getClass().getSimpleName(),
                            cause == null ? "-" : cause.getClass().getSimpleName());
                }
            });
        }
        Object raw = payload.onErrorMap(error -> error instanceof ApiException ? error :
                new ApiException(502, "AUTH_UPSTREAM_UNAVAILABLE", "业务系统认证接口不可用或超时")).block();
        if(!(raw instanceof Map<?,?> source))throw new ApiException(502,"AUTH_RESPONSE_INVALID","业务系统认证响应必须为JSON对象");
        Map<String,Object> result=new LinkedHashMap<>();source.forEach((key,value)->result.put(String.valueOf(key),value));return result;
    }
}
