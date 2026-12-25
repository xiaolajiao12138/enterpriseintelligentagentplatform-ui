package com.shenzhenenergy.newplatform.identity;

import com.shenzhenenergy.newplatform.core.ApiException;
import com.shenzhenenergy.newplatform.core.SecretService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.reactive.function.client.WebClientRequestException;
import reactor.core.publisher.Mono;

import java.math.BigInteger;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeoutException;

/**
 * 用户中心 HTTP 边界；人员字段与组织关系由上层服务解释，不在此处转换外部 ID。
 */
@Component
public class UserHubClient {
    private static final Set<String> USER_FIELDS = Set.of("userId", "userName", "displayName", "phone", "email",
            "workNo", "departmentIds", "departmentNames", "positionIds", "positionNames", "companyIds",
            "companyNames", "roleIds", "roleCodes", "roleNames", "state", "page", "size");
    private static final Set<String> DEPARTMENT_FIELDS = Set.of("id", "name", "code", "companyId", "parentId",
            "level", "isLeaf", "state", "deleted");
    private static final Set<String> DEPARTMENT_NUMBERS = Set.of("level", "isLeaf", "deleted");
    private static final Set<String> DEPARTMENT_IDS = Set.of("id", "companyId", "parentId");
    private final WebClient client;
    private final SecretService secrets;
    private final String baseUrl;
    private final String credentialRef;
    private final String authentication;

    @Autowired
    public UserHubClient(WebClient.Builder builder, SecretService secrets,
                         @Value("${platform.userhub.base-url:}") String baseUrl,
                         @Value("${platform.userhub.credential-ref:}") String credentialRef,
                         @Value("${platform.userhub.authentication:bearer}") String authentication) {
        this(builder.clone().build(), secrets, baseUrl, credentialRef, authentication);
    }

    /**
     * 可注入内存 ExchangeFunction 的 HTTP 客户端，验证时无需业务服务或数据库。
     */
    public UserHubClient(WebClient client, SecretService secrets, String baseUrl, String credentialRef,
                         String authentication) {
        this.client = client;
        this.secrets = secrets;
        this.baseUrl = baseUrl == null ? "" : baseUrl.strip().replaceAll("/+$", "");
        this.credentialRef = credentialRef == null ? "" : credentialRef.strip();
        this.authentication = authentication == null ? "" : authentication.strip();
    }

    private static Map<?, ?> envelope(Object response) {
        if (!(response instanceof Map<?, ?> envelope) || !Boolean.TRUE.equals(envelope.get("success"))
                || !Long.valueOf(200).equals(integer(envelope.get("code")))) throw invalidResponse();
        return envelope;
    }

    private static List<Map<String, Object>> rows(Object value) {
        if (!(value instanceof List<?> list)) throw invalidResponse();
        List<Map<String, Object>> result = new ArrayList<>(list.size());
        for (Object item : list) {
            if (!(item instanceof Map<?, ?> row)) throw invalidResponse();
            Map<String, Object> copy = new LinkedHashMap<>();
            for (var field : row.entrySet()) {
                if (!(field.getKey() instanceof String key)) throw invalidResponse();
                copy.put(key, field.getValue());
            }
            result.add(Collections.unmodifiableMap(copy));
        }
        return List.copyOf(result);
    }

    static Long integer(Object value) {
        if (value instanceof Byte || value instanceof Short || value instanceof Integer || value instanceof Long)
            return ((Number) value).longValue();
        if (value instanceof BigInteger number && number.bitLength() < 64) return number.longValue();
        return null;
    }

    private static ApiException invalidQuery() {
        return new ApiException(400, "USERHUB_INVALID_QUERY", "用户中心查询参数或分页无效");
    }

    private static ApiException invalidResponse() {
        return new ApiException(502, "USERHUB_INVALID_RESPONSE", "用户中心返回数据不符合接口约定");
    }

    private static ApiException notConfigured() {
        return new ApiException(424, "USERHUB_NOT_CONFIGURED", "请配置用户中心服务地址、认证方式及数据库凭证引用");
    }

    public UserPage users(Map<String, Object> query) {
        Map<String, Object> request = query(query, true);
        Object response = post("/userhub/rest/selectPageQuery", request);
        Map<?, ?> envelope = envelope(response);
        List<Map<String, Object>> items = rows(envelope.get("data"));
        Long total = integer(envelope.get("total"));
        if (total == null || total < items.size()) throw invalidResponse();
        return new UserPage(items, total);
    }

    public List<Map<String, Object>> departments(Map<String, Object> query) {
        Object response = post("/userhub/rest/queryDepartment", query(query, false));
        return rows(response instanceof List<?> ? response : envelope(response).get("data"));
    }

    private Map<String, Object> query(Map<String, Object> query, boolean users) {
        Map<String, Object> result = new LinkedHashMap<>();
        if (query != null) for (var entry : query.entrySet()) {
            String field = entry.getKey();
            Object value = entry.getValue();
            if (field == null || !(users ? USER_FIELDS : DEPARTMENT_FIELDS).contains(field)) throw invalidQuery();
            if (value == null) continue;
            if (users && (field.equals("page") || field.equals("size"))) {
                Long number = integer(value);
                if (number == null || number < 1 || number > (field.equals("size") ? 100 : Integer.MAX_VALUE))
                    throw invalidQuery();
            } else if (!users && DEPARTMENT_NUMBERS.contains(field)) {
                if (integer(value) == null) throw invalidQuery();
            } else if (!users && DEPARTMENT_IDS.contains(field)) {
                if (!(value instanceof String) && integer(value) == null) throw invalidQuery();
            } else if (!(value instanceof String)) throw invalidQuery();
            result.put(field, value);
        }
        if (users && (!result.containsKey("page") || !result.containsKey("size"))) throw invalidQuery();
        return result;
    }

    private Object post(String path, Map<String, Object> request) {
        URI uri;
        try {
            uri = URI.create(baseUrl);
        } catch (IllegalArgumentException error) {
            throw notConfigured();
        }
        if (!("http".equals(uri.getScheme()) || "https".equals(uri.getScheme())) || uri.getHost() == null
                || uri.getUserInfo() != null || uri.getQuery() != null || uri.getFragment() != null
                || !(authentication.equals("bearer") || authentication.equals("none"))) throw notConfigured();
        String token = "";
        if (authentication.equals("bearer")) {
            if (credentialRef.isBlank()) throw notConfigured();
            try {
                token = secrets.resolve(credentialRef);
            } catch (ApiException error) {
                throw error;
            } catch (RuntimeException error) {
                throw new ApiException(503, "USERHUB_CREDENTIAL_UNAVAILABLE", "用户中心访问凭证暂不可用");
            }
            if (token == null || token.isBlank() || token.indexOf('\r') >= 0 || token.indexOf('\n') >= 0)
                throw notConfigured();
        }
        var operation = client.post().uri(URI.create(baseUrl + path))
                .contentType(MediaType.APPLICATION_JSON).accept(MediaType.APPLICATION_JSON);
        if (authentication.equals("bearer")) operation.header(HttpHeaders.AUTHORIZATION, "Bearer " + token);
        return operation.bodyValue(request).exchangeToMono(response -> {
            if (!response.statusCode().is2xxSuccessful()) {
                int status = switch (response.statusCode().value()) {
                    case 503 -> 503;
                    case 504 -> 504;
                    default -> 502;
                };
                return response.releaseBody().then(Mono.error(new ApiException(status, "USERHUB_HTTP_FAILED", "用户中心返回失败状态")));
            }
            return response.bodyToMono(Object.class).switchIfEmpty(Mono.error(invalidResponse()));
        }).timeout(Duration.ofSeconds(15)).onErrorMap(error -> {
            if (error instanceof ApiException) return error;
            for (Throwable cause = error; cause != null; cause = cause.getCause()) {
                if (cause instanceof TimeoutException || cause instanceof SocketTimeoutException
                        || cause.getClass().getName().equals("io.netty.handler.timeout.ReadTimeoutException"))
                    return new ApiException(504, "USERHUB_TIMEOUT", "用户中心请求超时");
            }
            if (error instanceof WebClientRequestException)
                return new ApiException(503, "USERHUB_UNAVAILABLE", "用户中心暂不可用");
            return invalidResponse();
        }).block();
    }

    public record UserPage(List<Map<String, Object>> items, long total) {
        public UserPage {
            items = List.copyOf(items);
        }
    }
}
