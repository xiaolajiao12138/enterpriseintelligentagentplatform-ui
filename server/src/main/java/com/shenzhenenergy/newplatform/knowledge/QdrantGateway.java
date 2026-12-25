package com.shenzhenenergy.newplatform.knowledge;

import com.shenzhenenergy.newplatform.core.ApiException;
import com.shenzhenenergy.newplatform.core.SecretService;
import com.shenzhenenergy.newplatform.core.Values;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.client.reactive.ReactorClientHttpConnector;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.reactive.function.client.WebClientResponseException;
import reactor.netty.http.client.HttpClient;

import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** Qdrant HTTP 适配，只操作程序生成的 newplatform_* 集合。 */
@Component
public class QdrantGateway {
    private static final Logger log = LoggerFactory.getLogger(QdrantGateway.class);
    private final WebClient.Builder builder;
    private final SecretService secrets;

    /** 复用平台受管理客户端构建器，凭证仅在发送请求时解析。 */
    public QdrantGateway(WebClient.Builder builder, SecretService secrets) {
        this.builder = builder;
        this.secrets = secrets;
    }

    /** 比较索引地址，不解析 DNS；保留路径和查询参数的实际差异。 */
    static boolean sameEndpoint(String left, String right) {
        String first = left.strip(), second = right.strip();
        try {
            URI a = URI.create(first), b = URI.create(second);
            if (a.getScheme() == null || b.getScheme() == null || a.getHost() == null || b.getHost() == null)
                return first.equals(second);
            return a.getScheme().equalsIgnoreCase(b.getScheme())
                    && a.getHost().equalsIgnoreCase(b.getHost())
                    && effectivePort(a) == effectivePort(b)
                    && Objects.equals(a.getRawUserInfo(), b.getRawUserInfo())
                    && a.getRawPath().replaceAll("/+$", "").equals(b.getRawPath().replaceAll("/+$", ""))
                    && Objects.equals(a.getRawQuery(), b.getRawQuery())
                    && Objects.equals(a.getRawFragment(), b.getRawFragment());
        } catch (IllegalArgumentException e) {
            return first.equals(second);
        }
    }

    private static int effectivePort(URI endpoint) {
        if (endpoint.getPort() != -1) return endpoint.getPort();
        return "http".equalsIgnoreCase(endpoint.getScheme()) ? 80
                : "https".equalsIgnoreCase(endpoint.getScheme()) ? 443 : -1;
    }

    /** 为新一代文档创建独立维度集合，不能覆盖已有其他业务集合。 */
    public void create(Map<String, Object> config, String collection, int dimensions) {
        checkCollection(collection);
        @SuppressWarnings("unchecked") Map<String, Object> existing = client(config).get().uri("/collections/" + collection)
                .exchangeToMono(response -> {
                    if (response.statusCode().value() == 404) return response.releaseBody().then(reactor.core.publisher.Mono.<Map>empty());
                    if (response.statusCode().is2xxSuccessful()) return response.bodyToMono(Map.class);
                    return response.createException().flatMap(reactor.core.publisher.Mono::error);
                }).block(Duration.ofSeconds(65));
        if (existing != null) {
            Map<String, Object> vectors = Values.object(Values.object(Values.object(Values.object(existing, "result"), "config"), "params"), "vectors");
            if (Values.number(vectors, "size", -1) != dimensions)
                throw new ApiException(409, "VECTOR_DIMENSION_MISMATCH", "已有向量集合维度与当前模型不一致");
            return;
        }
        call(config, "PUT", "/collections/" + collection,
                Map.of("vectors", Map.of("size", dimensions, "distance", "Cosine")));
    }

    /** 等待真实向量写入成功后返回，调用方再切换活动文档索引。 */
    public void upsert(Map<String, Object> config, String collection, List<Map<String, Object>> points) {
        checkCollection(collection);
        call(config, "PUT", "/collections/" + collection + "/points?wait=true", Map.of("points", points));
    }

    /** 检索时附带已授权文档及版本过滤，结果还必须由服务层复核。 */
    @SuppressWarnings("unchecked")
    public List<Map<String, Object>> search(Map<String, Object> config, String collection,
                                           List<Double> vector, String documentId, long version, int topK) {
        checkCollection(collection);
        Map<String, Object> response = call(config, "POST", "/collections/" + collection + "/points/search", Map.of(
                "vector", vector, "limit", topK, "with_payload", true,
                "filter", Map.of("must", List.of(
                        Map.of("key", "documentId", "match", Map.of("value", documentId)),
                        Map.of("key", "sourceVersion", "match", Map.of("value", version))))));
        Object result = response.get("result");
        if (!(result instanceof List<?> list)) throw new ApiException(502, "DOWNSTREAM_INVALID_RESPONSE", "Qdrant 未返回检索结果列表");
        return list.stream().map(item -> (Map<String, Object>) item).toList();
    }

    /** 个人记忆每代集合只查询本用户、本记忆和当前hash的真实点；结果仍由MemoryService复核。 */
    @SuppressWarnings("unchecked")
    public List<Map<String, Object>> searchMemory(Map<String, Object> config, String collection, List<Double> vector,
                                                 String ownerId, String memoryId, String contentHash) {
        checkCollection(collection);
        Map<String, Object> response = call(config, "POST", "/collections/" + collection + "/points/search", Map.of(
                "vector", vector, "limit", 1, "with_payload", true,
                "filter", Map.of("must", List.of(
                        Map.of("key", "ownerId", "match", Map.of("value", ownerId)),
                        Map.of("key", "memoryId", "match", Map.of("value", memoryId)),
                        Map.of("key", "contentHash", "match", Map.of("value", contentHash))))));
        Object result = response.get("result");
        if (!(result instanceof List<?> list) || list.stream().anyMatch(item -> !(item instanceof Map<?, ?>)))
            throw new ApiException(502, "DOWNSTREAM_INVALID_RESPONSE", "Qdrant未返回合法的记忆检索结果");
        return list.stream().map(item -> (Map<String, Object>) item).toList();
    }

    /** 清理本平台的整代索引；不存在视作幂等删除成功。 */
    public void delete(Map<String, Object> config, String collection) {
        if (collection == null || collection.isBlank()) return;
        checkCollection(collection);
        try { call(config, "DELETE", "/collections/" + collection, null); }
        catch (ApiException e) {
            // 通过专用存在性检查区分未配置、网络失败和真实 404，其他错误不能吞掉。
            if (!missing(config, collection)) throw e;
        }
    }

    private boolean missing(Map<String, Object> config, String collection) {
        try {
            Boolean value = client(config).get().uri("/collections/" + collection).exchangeToMono(r -> {
                if (r.statusCode().value() == 404) return r.releaseBody().thenReturn(true);
                if (r.statusCode().is2xxSuccessful()) return r.releaseBody().thenReturn(false);
                return r.createException().flatMap(reactor.core.publisher.Mono::error);
            }).block(Duration.ofSeconds(65));
            return Boolean.TRUE.equals(value);
        } catch (RuntimeException e) { return false; }
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> call(Map<String, Object> config, String method, String path, Object body) {
        try {
            var request = client(config).method(org.springframework.http.HttpMethod.valueOf(method)).uri(path);
            WebClient.ResponseSpec response = body == null ? request.retrieve() : request.bodyValue(body).retrieve();
            Map<String, Object> value = response.bodyToMono(Map.class).block(Duration.ofSeconds(65));
            if (value == null || !"ok".equals(String.valueOf(value.get("status"))))
                throw new ApiException(502, "DOWNSTREAM_INVALID_RESPONSE", "Qdrant 返回非成功状态");
            return value;
        } catch (WebClientResponseException e) {
            // 下游正文可能夹带凭证或数据，只提取固定的基础设施错误标记供运维定位。
            String reason = "QDRANT_HTTP_ERROR";
            String response = e.getResponseBodyAsString();
            if (response.contains("Too many open files")) reason = "TOO_MANY_OPEN_FILES";
            else if (response.contains("No space left on device")) reason = "NO_SPACE_LEFT_ON_DEVICE";
            else if (response.contains("Permission denied")) reason = "STORAGE_PERMISSION_DENIED";
            log.error("Qdrant调用失败 method={} path={} httpStatus={} errorType={} reason={}",
                    method, path, e.getStatusCode().value(), e.getClass().getSimpleName(), reason, e);
            throw new ApiException(502, "DOWNSTREAM_UNAVAILABLE", "Qdrant HTTP " + e.getStatusCode().value() + " (" + reason + ")");
        } catch (ApiException e) { throw e; }
        catch (RuntimeException e) { throw new ApiException(502, "DOWNSTREAM_UNAVAILABLE", "Qdrant 调用失败：" + e.getClass().getSimpleName()); }
    }

    private WebClient client(Map<String, Object> config) {
        String url = Values.text(config, "qdrantUrl");
        if (url.isBlank()) throw new ApiException(503, "DEPENDENCY_NOT_CONFIGURED", "知识空间未配置 Qdrant 地址");
        URI uri;
        try { uri = URI.create(url); }
        catch (IllegalArgumentException e) { throw new ApiException(400, "VALIDATION_FAILED", "Qdrant 地址不合法"); }
        if (uri.getHost() == null || uri.getUserInfo() != null || !List.of("http", "https").contains(uri.getScheme()))
            throw new ApiException(400, "VALIDATION_FAILED", "Qdrant 地址必须是无内嵌凭证的 HTTP 地址");
        var copy = builder.clone().baseUrl(url.replaceAll("/+$", ""))
                .clientConnector(new ReactorClientHttpConnector(HttpClient.create().responseTimeout(Duration.ofSeconds(60))));
        String credential = secrets.resolve(Values.text(config, "qdrantCredentialRef"));
        if (credential != null && !credential.isBlank()) copy.defaultHeader("api-key", credential);
        return copy.build();
    }

    private void checkCollection(String collection) {
        if (collection == null || !collection.matches("newplatform_[a-z0-9_]{1,180}"))
            throw new ApiException(400, "VALIDATION_FAILED", "禁止访问非本平台向量集合");
    }
}
