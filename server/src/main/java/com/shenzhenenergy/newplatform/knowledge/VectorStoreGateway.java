package com.shenzhenenergy.newplatform.knowledge;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.shenzhenenergy.newplatform.core.ApiException;
import com.shenzhenenergy.newplatform.core.SecretService;
import com.shenzhenenergy.newplatform.core.Values;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.client.reactive.ReactorClientHttpConnector;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Mono;
import reactor.netty.http.client.HttpClient;

import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 知识库向量协议边界；只操作程序生成集合，返回ID/分数，不传播下游正文。
 */
@Component
public class VectorStoreGateway {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String WEAVIATE_DIMENSION = "newplatform-vector-dimensions:";
    private final WebClient.Builder builder;
    private final SecretService secrets;
    private final KnowledgeVectorSettings settings;

    public VectorStoreGateway(WebClient.Builder builder, SecretService secrets, KnowledgeVectorSettings settings) {
        this.builder = builder;
        this.secrets = secrets;
        this.settings = settings;
    }

    private static PostgresVectorStore postgres(Connection c) {
        return new PostgresVectorStore(c.url, c.postgresCredential);
    }

    private static Map<?, ?> qdrant(Object value) {
        Map<?, ?> map = object(value);
        if (!"ok".equals(map.get("status"))) throw response();
        return map;
    }

    private static Object milvus(Object value) {
        Map<?, ?> map = object(value);
        if (!(map.get("code") instanceof Number) || integer(map.get("code")) != 0 || !map.containsKey("data"))
            throw response();
        return map.get("data");
    }

    private static Map<?, ?> weaviate(Object value) {
        Map<?, ?> map = object(value);
        if (nonempty(map.get("error")) || nonempty(map.get("errors"))) throw response();
        return map;
    }

    private static Map<?, ?> elasticsearch(Object value) {
        Map<?, ?> result = object(value);
        if (nonempty(result.get("error"))) throw response();
        return result;
    }

    private static boolean nonempty(Object value) {
        return value != null && !(value instanceof Collection<?> collection && collection.isEmpty())
                && !(value instanceof Map<?, ?> map && map.isEmpty());
    }

    private static String weaviateClass(String collection) {
        return "N" + collection.substring(1);
    }

    private static boolean uuid(String value) {
        return value.matches("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}");
    }

    private static void validateVector(Object value) {
        if (!(value instanceof List<?> vector) || vector.isEmpty()
                || vector.stream().anyMatch(item -> !(item instanceof Number number) || !Double.isFinite(number.doubleValue())))
            throw invalid("向量必须为非空有限数字数组");
    }

    private static boolean positiveInteger(Object value) {
        Number n = (Number) value;
        return n.longValue() > 0 && Double.isFinite(n.doubleValue()) && n.doubleValue() == n.longValue();
    }

    private static long integer(Object value) {
        try {
            if (value instanceof Number number) {
                if (!Double.isFinite(number.doubleValue()) || number.doubleValue() != number.longValue())
                    throw response();
                return number.longValue();
            }
            if (value instanceof String text && text.matches("[0-9]+")) return Long.parseLong(text);
        } catch (NumberFormatException e) {
            throw response();
        }
        throw response();
    }

    private static String literal(Object value) {
        try {
            return JSON.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw invalid("向量查询参数无法编码");
        }
    }

    private static Map<?, ?> object(Object value) {
        if (value instanceof Map<?, ?> map) return map;
        throw response();
    }

    private static List<?> array(Object value) {
        if (value instanceof List<?> list) return list;
        throw response();
    }

    private static void dimension(long existing, int expected) {
        if (existing != expected)
            throw new ApiException(409, "VECTOR_DIMENSION_MISMATCH", "已有向量集合维度与当前模型不一致");
    }

    private static ApiException incompatible() {
        return new ApiException(409, "VECTOR_SCHEMA_MISMATCH", "已有向量集合结构与当前索引不一致");
    }

    private static ApiException invalid(String message) {
        return new ApiException(400, "VALIDATION_FAILED", message);
    }

    private static ApiException response() {
        return new ApiException(502, "DOWNSTREAM_INVALID_RESPONSE", "向量服务返回失败或不合法的协议数据");
    }

    /**
     * 每代使用独立集合；已有集合必须具有一致维度，不覆盖其他schema。
     */
    public void create(Map<String, Object> config, String collection, int dimensions) {
        Connection c = connection(config, collection);
        if (dimensions <= 0) throw invalid("向量维度必须为正整数");
        switch (c.type) {
            case PGVECTOR -> postgres(c).create(collection, dimensions);
            case ELASTICSEARCH -> {
                Object existing = call(c, "GET", "/" + collection + "/_mapping", null, true);
                if (existing != null) {
                    Map<?, ?> properties = object(object(object(elasticsearch(existing).get(collection)).get("mappings")).get("properties"));
                    Map<?, ?> vector = object(properties.get("vector"));
                    dimension(integer(vector.get("dims")), dimensions);
                    if (!"dense_vector".equals(vector.get("type")) || !Boolean.TRUE.equals(vector.get("index"))
                            || !"cosine".equals(vector.get("similarity"))
                            || !"keyword".equals(object(properties.get("documentId")).get("type"))
                            || !"long".equals(object(properties.get("sourceVersion")).get("type")))
                        throw incompatible();
                } else {
                    Map<?, ?> result = elasticsearch(call(c, "PUT", "/" + collection, Map.of("mappings", Map.of("properties", Map.of(
                            "vector", Map.of("type", "dense_vector", "dims", dimensions, "index", true, "similarity", "cosine"),
                            "documentId", Map.of("type", "keyword"), "sourceVersion", Map.of("type", "long")))), false));
                    if (!Boolean.TRUE.equals(result.get("acknowledged")) || !Boolean.TRUE.equals(result.get("shards_acknowledged"))
                            || !collection.equals(result.get("index"))) throw response();
                }
            }
            case QDRANT -> {
                Object existing = call(c, "GET", "/collections/" + collection, null, true);
                if (existing != null) {
                    Map<?, ?> vectors = object(object(object(object(qdrant(existing).get("result")).get("config")).get("params")).get("vectors"));
                    dimension(integer(vectors.get("size")), dimensions);
                    if (!"Cosine".equals(vectors.get("distance"))) throw incompatible();
                } else if (!Boolean.TRUE.equals(qdrant(call(c, "PUT", "/collections/" + collection,
                        Map.of("vectors", Map.of("size", dimensions, "distance", "Cosine")), false)).get("result")))
                    throw response();
            }
            case MILVUS -> {
                if (milvusExists(c, collection)) {
                    Map<?, ?> description = object(milvus(call(c, "POST", "/v2/vectordb/collections/describe", Map.of("collectionName", collection), false)));
                    List<?> fields = array(description.get("fields"));
                    Map<?, ?> vector = fields.stream().map(VectorStoreGateway::object)
                            .filter(field -> "vector".equals(field.get("name"))).findFirst().orElseThrow(VectorStoreGateway::response);
                    Map<?, ?> dim = array(vector.get("params")).stream().map(VectorStoreGateway::object)
                            .filter(parameter -> "dim".equals(parameter.get("key"))).findFirst().orElseThrow(VectorStoreGateway::response);
                    dimension(integer(dim.get("value")), dimensions);
                    if (!"FloatVector".equals(vector.get("type"))) throw incompatible();
                } else {
                    Map<String, Object> schema = Map.of("autoID", false, "enableDynamicField", false, "fields", List.of(
                            Map.of("fieldName", "id", "dataType", "VarChar", "isPrimary", true, "elementTypeParams", Map.of("max_length", 36)),
                            Map.of("fieldName", "documentId", "dataType", "VarChar", "elementTypeParams", Map.of("max_length", 128)),
                            Map.of("fieldName", "sourceVersion", "dataType", "Int64"),
                            Map.of("fieldName", "vector", "dataType", "FloatVector", "elementTypeParams", Map.of("dim", dimensions))));
                    milvus(call(c, "POST", "/v2/vectordb/collections/create", Map.of("collectionName", collection, "consistencyLevel", "Strong",
                            "schema", schema, "indexParams", List.of(Map.of("fieldName", "vector", "indexName", "vector_index",
                                    "metricType", "COSINE", "params", Map.of("index_type", "AUTOINDEX")))), false));
                }
                milvus(call(c, "POST", "/v2/vectordb/collections/load", Map.of("collectionName", collection), false));
            }
            case WEAVIATE -> {
                String name = weaviateClass(collection);
                Object existing = call(c, "GET", "/v1/schema/" + name, null, true);
                if (existing != null) {
                    Map<?, ?> schema = weaviate(existing);
                    if (!name.equals(schema.get("class"))) throw response();
                    String description = String.valueOf(schema.get("description"));
                    if (!description.startsWith(WEAVIATE_DIMENSION)) throw incompatible();
                    dimension(integer(description.substring(WEAVIATE_DIMENSION.length())), dimensions);
                    if (!"none".equals(schema.get("vectorizer")) || !"cosine".equals(object(schema.get("vectorIndexConfig")).get("distance")))
                        throw incompatible();
                } else {
                    // Weaviate的schema没有固定维度字段，程序将维度写入自有类元数据以拒绝不兼容重建。
                    weaviate(call(c, "POST", "/v1/schema", Map.of("class", name, "description", WEAVIATE_DIMENSION + dimensions,
                            "vectorizer", "none", "vectorIndexType", "hnsw", "vectorIndexConfig", Map.of("distance", "cosine"),
                            "properties", List.of(Map.of("name", "documentId", "dataType", List.of("text"), "tokenization", "field"),
                                    Map.of("name", "sourceVersion", "dataType", List.of("int")))), false));
                }
            }
        }
    }

    /**
     * 所有批量返回均核验完整成功；调用方只有在此方法成功后才能激活索引。
     */
    public void upsert(Map<String, Object> config, String collection, List<Map<String, Object>> points) {
        Connection c = connection(config, collection);
        if (points == null || points.isEmpty()) throw invalid("向量批次不能为空");
        List<Map<String, Object>> rows = new ArrayList<>();
        Set<String> ids = new HashSet<>();
        int dimensions = -1;
        for (Map<String, Object> point : points) {
            String id = point.get("id") instanceof String value ? value : "";
            if (!uuid(id) || !ids.add(id)) throw invalid("向量点ID必须为互不重复的UUID");
            Object vector = point.get("vector");
            validateVector(vector);
            int size = ((List<?>) vector).size();
            if (dimensions != -1 && dimensions != size) throw invalid("同批向量维度必须一致");
            dimensions = size;
            Map<?, ?> payload = point.get("payload") instanceof Map<?, ?> map ? map : Map.of();
            String documentId = payload.get("documentId") instanceof String value ? value : "";
            Object version = payload.get("sourceVersion");
            if (documentId.isBlank() || documentId.length() > 128 || !(version instanceof Number)
                    || !positiveInteger(version)) throw invalid("向量文档及版本字段不合法");
            if (c.type == Type.WEAVIATE) rows.add(Map.of("class", weaviateClass(collection), "id", id, "vector", vector,
                    "properties", Map.of("documentId", documentId, "sourceVersion", ((Number) version).longValue())));
            else
                rows.add(Map.of("id", id, "vector", vector, "documentId", documentId, "sourceVersion", ((Number) version).longValue()));
        }
        switch (c.type) {
            case PGVECTOR -> postgres(c).upsert(collection, rows);
            case ELASTICSEARCH -> {
                StringBuilder ndjson = new StringBuilder();
                for (Map<String, Object> row : rows) {
                    ndjson.append(literal(Map.of("index", Map.of("_id", row.get("id"))))).append('\n');
                    ndjson.append(literal(Map.of("vector", row.get("vector"), "documentId", row.get("documentId"),
                            "sourceVersion", row.get("sourceVersion")))).append('\n');
                }
                Map<?, ?> result = elasticsearch(call(c, "POST", "/" + collection + "/_bulk?refresh=wait_for", ndjson.toString(), false));
                if (!Boolean.FALSE.equals(result.get("errors"))) throw response();
                List<?> results = array(result.get("items"));
                if (results.size() != rows.size()) throw response();
                Set<String> returned = new HashSet<>();
                for (Object value : results) {
                    Map<?, ?> item = object(value);
                    if (item.size() != 1) throw response();
                    Map<?, ?> index = object(item.get("index"));
                    if (!(index.get("_id") instanceof String id) || !ids.contains(id) || !returned.add(id)
                            || !collection.equals(index.get("_index")) || nonempty(index.get("error")))
                        throw response();
                    long status = integer(index.get("status"));
                    if (status != 200 && status != 201) throw response();
                }
            }
            case QDRANT -> {
                Map<?, ?> result = object(qdrant(call(c, "PUT", "/collections/" + collection + "/points?wait=true", Map.of("points", points), false)).get("result"));
                if (!"completed".equals(result.get("status"))) throw response();
            }
            case MILVUS -> {
                Map<?, ?> result = object(milvus(call(c, "POST", "/v2/vectordb/entities/upsert", Map.of("collectionName", collection, "data", rows), false)));
                if (integer(result.get("upsertCount")) != points.size() || nonempty(result.get("error_index"))
                        || nonempty(result.get("errIndex")) || nonempty(result.get("errors"))) throw response();
            }
            case WEAVIATE -> {
                List<?> results = array(call(c, "POST", "/v1/batch/objects", Map.of("objects", rows), false));
                if (results.size() != rows.size()) throw response();
                Set<String> returned = new HashSet<>();
                for (Object value : results) {
                    Map<?, ?> row = weaviate(value), result = object(row.get("result"));
                    if (!(row.get("id") instanceof String id) || !ids.contains(id) || !returned.add(id)
                            || !"SUCCESS".equals(result.get("status")) || nonempty(result.get("errors")))
                        throw response();
                }
            }
        }
    }

    /**
     * 精确统计指定文档版本的实际点数；缺集合返回0，连接或协议失败不得当作缺索引。
     */
    public long count(Map<String, Object> config, String collection, String documentId, long version) {
        Connection c = connection(config, collection);
        if (documentId == null || documentId.isBlank() || documentId.length() > 128 || version <= 0)
            throw invalid("向量计数文档或版本不合法");
        long count = switch (c.type) {
            case PGVECTOR -> postgres(c).count(collection, documentId, version);
            case QDRANT -> {
                Object value = call(c, "POST", "/collections/" + collection + "/points/count", Map.of(
                        "exact", true, "filter", Map.of("must", List.of(
                                Map.of("key", "documentId", "match", Map.of("value", documentId)),
                                Map.of("key", "sourceVersion", "match", Map.of("value", version))))), true);
                yield value == null ? 0 : integer(object(qdrant(value).get("result")).get("count"));
            }
            case ELASTICSEARCH -> {
                Object value = call(c, "POST", "/" + collection + "/_count", Map.of("query", Map.of("bool", Map.of("filter", List.of(
                        Map.of("term", Map.of("documentId", documentId)), Map.of("term", Map.of("sourceVersion", version)))))), true);
                if (value == null) yield 0;
                Map<?, ?> result = elasticsearch(value);
                if (integer(object(result.get("_shards")).get("failed")) != 0) throw response();
                yield integer(result.get("count"));
            }
            case MILVUS -> {
                if (!milvusExists(c, collection)) yield 0;
                List<?> rows = array(milvus(call(c, "POST", "/v2/vectordb/entities/query", Map.of(
                        "collectionName", collection, "filter", "documentId == " + literal(documentId) + " and sourceVersion == " + version,
                        "outputFields", List.of("count(*)"), "consistencyLevel", "Strong"), false)));
                if (rows.size() != 1) throw response();
                yield integer(object(rows.getFirst()).get("count(*)"));
            }
            case WEAVIATE -> {
                String name = weaviateClass(collection);
                Object schema = call(c, "GET", "/v1/schema/" + name, null, true);
                if (schema == null) yield 0;
                weaviate(schema);
                String query = "{Aggregate{" + name + "(where:{operator:And,operands:[{path:[\"documentId\"],operator:Equal,valueText:"
                        + literal(documentId) + "},{path:[\"sourceVersion\"],operator:Equal,valueInt:" + version + "}]}){meta{count}}}}";
                Map<?, ?> result = weaviate(call(c, "POST", "/v1/graphql", Map.of("query", query), false));
                List<?> rows = array(object(object(result.get("data")).get("Aggregate")).get(name));
                if (rows.size() != 1) throw response();
                yield integer(object(object(rows.getFirst()).get("meta")).get("count"));
            }
        };
        if (count < 0) throw response();
        return count;
    }

    /**
     * 过滤授权文档和冻结版本；仅返回ID/分数，正文始终由知识服务从本地有效切片读取。
     */
    public List<Map<String, Object>> search(Map<String, Object> config, String collection,
                                            List<Double> vector, String documentId, long version, int topK) {
        Connection c = connection(config, collection);
        validateVector(vector);
        if (documentId == null || documentId.isBlank() || documentId.length() > 128 || version <= 0 || topK <= 0)
            throw invalid("向量检索文档、版本或数量不合法");
        List<?> rows;
        switch (c.type) {
            case PGVECTOR -> rows = postgres(c).search(collection, vector, documentId, version, topK);
            case ELASTICSEARCH -> {
                Map<String, Object> filter = Map.of("bool", Map.of("filter", List.of(
                        Map.of("term", Map.of("documentId", documentId)), Map.of("term", Map.of("sourceVersion", version)))));
                Map<String, Object> query = Map.of("script_score", Map.of("query", filter,
                        "script", Map.of("source", "cosineSimilarity(params.queryVector, 'vector') + 1.0", "params", Map.of("queryVector", vector))));
                Map<?, ?> result = elasticsearch(call(c, "POST", "/" + collection + "/_search", Map.of(
                        "size", topK, "_source", false, "track_total_hits", false, "query", query), false));
                if (!Boolean.FALSE.equals(result.get("timed_out")) || integer(object(result.get("_shards")).get("failed")) != 0)
                    throw response();
                rows = array(object(result.get("hits")).get("hits"));
            }
            case QDRANT -> rows = array(qdrant(call(c, "POST", "/collections/" + collection + "/points/search", Map.of(
                    "vector", vector, "limit", topK, "with_payload", false,
                    "filter", Map.of("must", List.of(Map.of("key", "documentId", "match", Map.of("value", documentId)),
                            Map.of("key", "sourceVersion", "match", Map.of("value", version))))), false)).get("result"));
            case MILVUS -> rows = array(milvus(call(c, "POST", "/v2/vectordb/entities/search", Map.of(
                    "collectionName", collection, "data", List.of(vector), "annsField", "vector", "limit", topK,
                    "filter", "documentId == " + literal(documentId) + " and sourceVersion == " + version,
                    "outputFields", List.of("id"), "consistencyLevel", "Strong",
                    "searchParams", Map.of("metricType", "COSINE", "params", Map.of())), false)));
            case WEAVIATE -> {
                String name = weaviateClass(collection);
                String query = "{Get{" + name + "(nearVector:{vector:" + literal(vector) + "},limit:" + topK
                        + ",where:{operator:And,operands:[{path:[\"documentId\"],operator:Equal,valueText:" + literal(documentId)
                        + "},{path:[\"sourceVersion\"],operator:Equal,valueInt:" + version + "}]}){_additional{id distance}}}}";
                Map<?, ?> result = weaviate(call(c, "POST", "/v1/graphql", Map.of("query", query), false));
                rows = array(object(object(result.get("data")).get("Get")).get(name));
            }
            default -> throw new IllegalStateException();
        }
        if (rows.size() > topK) throw response();
        List<Map<String, Object>> hits = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (Object row : rows) {
            Map<?, ?> hit = object(row);
            if (c.type == Type.WEAVIATE) hit = object(hit.get("_additional"));
            if (!(hit.get(c.type == Type.ELASTICSEARCH ? "_id" : "id") instanceof String id) || !uuid(id) || !seen.add(id))
                throw response();
            Object score = hit.get(c.type == Type.ELASTICSEARCH ? "_score" : c.type == Type.QDRANT || c.type == Type.PGVECTOR ? "score" : "distance");
            if (!(score instanceof Number number) || !Double.isFinite(number.doubleValue())) throw response();
            double similarity = c.type == Type.WEAVIATE ? 1 - number.doubleValue()
                    : c.type == Type.ELASTICSEARCH ? number.doubleValue() - 1 : number.doubleValue();
            hits.add(Map.of("id", id, "score", similarity));
        }
        return hits;
    }

    /**
     * 删除不存在的自有集合为幂等成功；权限、业务错误和网络故障仍向上传递。
     */
    public void delete(Map<String, Object> config, String collection) {
        if (collection == null || collection.isBlank()) return;
        Connection c = connection(config, collection);
        switch (c.type) {
            case PGVECTOR -> postgres(c).delete(collection);
            case ELASTICSEARCH -> {
                Object result = call(c, "DELETE", "/" + collection, null, true);
                if (result != null && !Boolean.TRUE.equals(elasticsearch(result).get("acknowledged"))) throw response();
            }
            case QDRANT -> {
                Object result = call(c, "DELETE", "/collections/" + collection, null, true);
                if (result != null) {
                    Object deleted = qdrant(result).get("result");
                    // 部分Qdrant版本以200/false表示集合已不存在，必须再确认404，不能吞掉实际删除失败。
                    if (!Boolean.TRUE.equals(deleted) && (!Boolean.FALSE.equals(deleted)
                            || call(c, "GET", "/collections/" + collection, null, true) != null)) throw response();
                }
            }
            case MILVUS -> {
                if (milvusExists(c, collection))
                    milvus(call(c, "POST", "/v2/vectordb/collections/drop", Map.of("collectionName", collection), false));
            }
            case WEAVIATE -> {
                Object result = call(c, "DELETE", "/v1/schema/" + weaviateClass(collection), null, true);
                if (result != null) weaviate(result);
            }
        }
    }

    private boolean milvusExists(Connection c, String collection) {
        Map<?, ?> result = object(milvus(call(c, "POST", "/v2/vectordb/collections/has", Map.of("collectionName", collection), false)));
        if (!(result.get("has") instanceof Boolean has)) throw response();
        return has;
    }

    private Connection connection(Map<String, Object> config, String collection) {
        if (collection == null || !collection.matches("newplatform_[a-z0-9_]{1,180}"))
            throw invalid("禁止访问非本平台向量集合");
        Type type;
        try {
            type = Type.valueOf(KnowledgeVectorSettings.type(config));
        } catch (IllegalArgumentException e) {
            throw invalid("不支持的向量库类型");
        }
        String url = Values.text(config, "qdrantUrl").strip().replaceAll("/+$", "");
        if (url.isBlank()) throw new ApiException(503, "DEPENDENCY_NOT_CONFIGURED", "知识库未配置向量服务地址");
        KnowledgeVectorSettings.validateEndpoint(type.name(), url);
        // 解析前先校验地址，部署密钥只允许由settings对冻结类型及地址再次配对后提供。
        String credential = settings.credential(config, secrets);
        if (type == Type.PGVECTOR) return new Connection(type, KnowledgeVectorSettings.jdbcUrl(url), null,
                KnowledgeVectorSettings.postgresCredential(credential));
        WebClient.Builder copy = builder.clone().clientConnector(new ReactorClientHttpConnector(
                        HttpClient.create().followRedirect(false).responseTimeout(Duration.ofSeconds(60))))
                // Weaviate批量REST会回显对象向量，正常32条Embedding批次可超过默认256KiB。
                .codecs(codecs -> codecs.defaultCodecs().maxInMemorySize(16 * 1024 * 1024));
        copy.defaultHeaders(headers -> {
            headers.remove("Authorization");
            headers.remove("api-key");
            if (credential != null && !credential.isBlank())
                headers.set(type == Type.QDRANT ? "api-key" : "Authorization", type == Type.QDRANT ? credential
                        : (type == Type.ELASTICSEARCH ? "ApiKey " : "Bearer ") + credential);
        });
        return new Connection(type, url, copy.build(), null);
    }

    private Object call(Connection c, String method, String path, Object body, boolean missingAllowed) {
        try {
            var request = c.client.method(HttpMethod.valueOf(method)).uri(URI.create(c.url + path));
            if (body instanceof String) request.contentType(MediaType.parseMediaType("application/x-ndjson"));
            WebClient.RequestHeadersSpec<?> spec = body == null ? request : request.bodyValue(body);
            return spec.exchangeToMono(reply -> {
                int status = reply.statusCode().value();
                if (missingAllowed && status == 404) return reply.releaseBody().then(Mono.empty());
                if (!reply.statusCode().is2xxSuccessful())
                    return reply.releaseBody().then(Mono.error(new ApiException(502, "DOWNSTREAM_UNAVAILABLE", c.type + " HTTP " + status)));
                // Weaviate DELETE允许空正文，其他成功响应仍由协议层核验必需字段。
                return reply.bodyToMono(Object.class).switchIfEmpty(Mono.just(Map.of()));
            }).block(Duration.ofSeconds(65));
        } catch (ApiException e) {
            throw e;
        } catch (RuntimeException e) {
            // 不记录下游正文、完整URI或异常cause，避免解析/网络异常夹带凭证及文档内容。
            throw new ApiException(502, "DOWNSTREAM_UNAVAILABLE", c.type + " 向量服务调用失败");
        }
    }

    private enum Type {QDRANT, MILVUS, WEAVIATE, PGVECTOR, ELASTICSEARCH}

    private record Connection(Type type, String url, WebClient client,
                              KnowledgeVectorSettings.PostgresCredential postgresCredential) {
    }
}
