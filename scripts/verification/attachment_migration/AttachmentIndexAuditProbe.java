package com.shenzhenenergy.newplatform.knowledge.migration;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.shenzhenenergy.newplatform.core.ApiException;
import com.shenzhenenergy.newplatform.core.Values;
import com.shenzhenenergy.newplatform.knowledge.KnowledgeVectorSettings;
import com.shenzhenenergy.newplatform.knowledge.VectorStoreGateway;
import com.shenzhenenergy.newplatform.persistence.knowledge.KnowledgeData;
import com.shenzhenenergy.newplatform.persistence.knowledge.KnowledgeMapper;
import com.shenzhenenergy.newplatform.persistence.knowledge.KnowledgeRows.*;
import com.shenzhenenergy.newplatform.persistence.shared.DomainRow;
import com.shenzhenenergy.newplatform.persistence.shared.PersistenceSupport;
import com.sun.net.httpserver.HttpServer;
import java.lang.reflect.Proxy;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.*;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.reactive.function.client.WebClient;

/** 精确计数协议、真实KnowledgeData投影及可选任务专属Qdrant集合实测。 */
public final class AttachmentIndexAuditProbe {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String DOCUMENT = "attachment-audit-document", RESOURCE = "attachment-audit-resource", GENERATION = "attachment-audit-generation";
    private static int checks;

    public static void main(String[] args) throws Exception {
        if (args.length > 0 && "live".equals(args[0])) live();
        else { protocols(); postgres(); audit(); }
        System.out.println("ATTACHMENT_INDEX_AUDIT_PASSED checks=" + checks + " mode=" + (args.length > 0 ? args[0] : "offline"));
    }

    private static void protocols() throws Exception {
        for (String type : List.of("QDRANT", "MILVUS", "WEAVIATE", "ELASTICSEARCH")) {
            try (var fixture = new HttpFixture(type)) {
                equal(2L, fixture.gateway.count(fixture.config, fixture.collection, DOCUMENT, 7), type + " 精确文档版本计数");
                equal(true, fixture.filtered, type + " 请求包含文档和版本过滤");
                fixture.mode = "missing";
                equal(0L, fixture.gateway.count(fixture.config, fixture.collection, DOCUMENT, 7), type + " 缺集合返回0");
                fixture.mode = "unavailable";
                rejects("DOWNSTREAM_UNAVAILABLE", () -> fixture.gateway.count(fixture.config, fixture.collection, DOCUMENT, 7));
                fixture.mode = "invalid";
                rejects("DOWNSTREAM_INVALID_RESPONSE", () -> fixture.gateway.count(fixture.config, fixture.collection, DOCUMENT, 7));
            }
        }
        try (var fixture = new HttpFixture("QDRANT")) {
            fixture.mode = "delete-missing";
            fixture.gateway.delete(fixture.config, fixture.collection);
            equal(1, fixture.confirmations, "QDRANT delete false后确认集合404才幂等成功");
            fixture.mode = "delete-existing";
            rejects("DOWNSTREAM_INVALID_RESPONSE", () -> fixture.gateway.delete(fixture.config, fixture.collection));
            equal(2, fixture.confirmations, "QDRANT delete false但集合仍在时明确失败");
        }
    }

    private static void postgres() throws Exception {
        var priorDrivers = Collections.list(DriverManager.getDrivers());
        for (var driver : priorDrivers) DriverManager.deregisterDriver(driver);
        var driver = new PgFixture();DriverManager.registerDriver(driver);
        try {
            String url = "postgresql://127.0.0.1:1/attachment_audit_fixture";
            var settings = new KnowledgeVectorSettings("PGVECTOR", url, "", "", "fixture", "", null);
            var gateway = new VectorStoreGateway(WebClient.builder(), null, settings);
            var config = Map.<String, Object>of("vectorType", "PGVECTOR", "qdrantUrl", url, "qdrantCredentialRef", "CONFIG:knowledge.vector");
            equal(2L, gateway.count(config, "newplatform_attachment_audit_fixture", DOCUMENT, 7), "PGVECTOR 精确count");
            equal(Map.of(1, DOCUMENT, 2, 7L), driver.parameters, "PGVECTOR 文档版本参数化");
            equal(true, driver.sql.contains("WHERE document_id = ? AND source_version = ?"), "PGVECTOR 精确过滤SQL");
            driver.sqlState = "42P01";
            equal(0L, gateway.count(config, "newplatform_attachment_audit_fixture", DOCUMENT, 7), "PGVECTOR 缺表为0");
            driver.sqlState = "28000";
            rejects("DOWNSTREAM_UNAVAILABLE", () -> gateway.count(config, "newplatform_attachment_audit_fixture", DOCUMENT, 7));
        } finally {
            DriverManager.deregisterDriver(driver);
            for (var previous : priorDrivers) DriverManager.registerDriver(previous);
        }
    }

    private static void audit() {
        var spy = new VectorStoreGateway(null, null, null) {
            @Override public long count(Map<String, Object> config, String collection, String documentId, long version) {
                equal("frozen-endpoint", config.get("qdrantUrl"), "审计使用冻结连接");
                equal("newplatform_attachment_audit_fixture", collection, "审计使用活动代集合");
                equal(DOCUMENT, documentId, "审计文档范围");equal(1L, version, "审计来源版本范围");
                return 2;
            }
        };
        var fixture = new DocumentFixture("frozen-endpoint", "newplatform_attachment_audit_fixture");
        var audit = new AttachmentIndexAudit(fixture.data, spy);
        equal(false, audit.incomplete(RESOURCE, DOCUMENT, 1), "两个子片加父片只要求两点");
        equal(false, audit.incomplete(RESOURCE, DOCUMENT, 2), "其他来源版本不审计");
        equal(false, audit.incomplete("other-resource", DOCUMENT, 1), "其他资源不审计");
        for (String status : List.of("QUEUED", "RUNNING", "FAILED", "INTERRUPTED", "NO_FACTS")) {
            fixture.document.documentStatus = status;
            equal(false, audit.incomplete(RESOURCE, DOCUMENT, 1), status + " 不触发修复");
        }
        fixture.document.documentStatus = "INDEXED";
        fixture.chunks.removeLast();
        equal(true, audit.incomplete(RESOURCE, DOCUMENT, 1), "实际点数与SQL切片数不符需修复");
        fixture.chunks.clear();
        equal(true, audit.incomplete(RESOURCE, DOCUMENT, 1), "INDEXED缺有效切片需修复");
        fixture.resetChunks();
        TransactionSynchronizationManager.setActualTransactionActive(true);
        try { rejects("ATTACHMENT_INDEX_AUDIT_IN_TRANSACTION", () -> audit.incomplete(RESOURCE, DOCUMENT, 1)); }
        finally { TransactionSynchronizationManager.setActualTransactionActive(false); }
        var failed = new AttachmentIndexAudit(fixture.data, new VectorStoreGateway(null, null, null) {
            @Override public long count(Map<String, Object> config, String collection, String documentId, long version) {
                throw new ApiException(502, "DOWNSTREAM_UNAVAILABLE", "合成失败");
            }
        });
        rejects("DOWNSTREAM_UNAVAILABLE", () -> failed.incomplete(RESOURCE, DOCUMENT, 1));
    }

    private static void live() throws Exception {
        String url = Objects.requireNonNull(System.getenv("ATTACHMENT_INDEX_QDRANT_URL"), "需指定任务Qdrant地址");
        String key = Objects.requireNonNullElse(System.getenv("ATTACHMENT_INDEX_QDRANT_KEY"), "");
        String collection = "newplatform_attachment_audit_" + UUID.randomUUID().toString().replace('-', '_');
        var gateway = new VectorStoreGateway(WebClient.builder(), null, new KnowledgeVectorSettings("QDRANT", url, key, "", "", "", null));
        var config = Map.<String, Object>of("vectorType", "QDRANT", "qdrantUrl", url, "qdrantCredentialRef", key.isBlank() ? "" : "CONFIG:knowledge.vector");
        var fixture = new DocumentFixture(url, collection);
        fixture.generation.vectorCredentialRef = Values.text(config, "qdrantCredentialRef");
        var audit = new AttachmentIndexAudit(fixture.data, gateway);
        List<Map<String, Object>> points = List.of(point(DOCUMENT, 1), point(DOCUMENT, 1), point(DOCUMENT, 2), point(DOCUMENT + "-other", 1));
        boolean created = false;
        try {
            gateway.create(config, collection, 3);created = true;
            gateway.upsert(config, collection, points);
            equal(2L, gateway.count(config, collection, DOCUMENT, 1), "真实Qdrant精确计数排除其他文档和版本");
            equal(false, audit.incomplete(RESOURCE, DOCUMENT, 1), "真实Qdrant完整索引不修复");
            var request = HttpRequest.newBuilder(URI.create(url.replaceAll("/+$", "") + "/collections/" + collection + "/points/delete?wait=true"))
                    .timeout(Duration.ofSeconds(30)).header("Content-Type", "application/json");
            if (!key.isBlank()) request.header("api-key", key);
            var response = HttpClient.newHttpClient().send(request.POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(Map.of("points", List.of(points.getFirst().get("id")))))).build(), HttpResponse.BodyHandlers.ofString());
            equal(200, response.statusCode(), "真实Qdrant删除本任务单点");
            equal(1L, gateway.count(config, collection, DOCUMENT, 1), "真实Qdrant删除后精确计数");
            equal("INDEXED", fixture.document.documentStatus, "SQL状态仍为INDEXED");
            equal(true, audit.incomplete(RESOURCE, DOCUMENT, 1), "真实Qdrant缺点触发修复判定");
            gateway.upsert(config, collection, List.of(points.getFirst()));
            equal(false, audit.incomplete(RESOURCE, DOCUMENT, 1), "真实Qdrant补点后判定完整");
            gateway.delete(config, collection);created = false;
            equal(0L, gateway.count(config, collection, DOCUMENT, 1), "真实Qdrant404集合为0");
            equal(true, audit.incomplete(RESOURCE, DOCUMENT, 1), "真实Qdrant缺集合触发修复判定");
            var repeated = HttpRequest.newBuilder(URI.create(url.replaceAll("/+$", "") + "/collections/" + collection)).timeout(Duration.ofSeconds(30));
            if (!key.isBlank()) repeated.header("api-key", key);
            var rawDelete = HttpClient.newHttpClient().send(repeated.DELETE().build(), HttpResponse.BodyHandlers.ofString());
            equal(200, rawDelete.statusCode(), "真实Qdrant重复删除返回HTTP200");
            equal(false, JSON.readValue(rawDelete.body(), Map.class).get("result"), "真实Qdrant重复删除结果false");
            equal(404, HttpClient.newHttpClient().send(repeated.GET().build(), HttpResponse.BodyHandlers.discarding()).statusCode(), "真实Qdrant集合GET确认404");
            gateway.delete(config, collection);
            equal(0L, gateway.count(config, collection, DOCUMENT, 1), "真实Qdrant网关重复删除幂等成功");
        } finally { if (created) gateway.delete(config, collection); }
        System.out.println("LIVE_QDRANT_SYNTHETIC_COLLECTION_CLEANED " + collection);
    }

    private static Map<String, Object> point(String document, long version) {
        return Map.of("id", UUID.randomUUID().toString(), "vector", List.of(.2, .4, .6), "payload", Map.of("documentId", document, "sourceVersion", version));
    }

    private static final class DocumentFixture {
        final DocumentRow document = row(new DocumentRow(), DOCUMENT);
        final DocumentVersionRow version = row(new DocumentVersionRow(), DOCUMENT + ":1");
        final GenerationRow generation = row(new GenerationRow(), "generation-db-id");
        final List<ChunkRow> chunks = new ArrayList<>();
        final KnowledgeData data;
        DocumentFixture(String endpoint, String collection) {
            document.knowledgeResourceId = RESOURCE;document.ownerPrincipalId = "fixture";document.sourceVersion = 1L;document.documentStatus = "INDEXED";
            document.currentIndexActive = true;document.activeGenerationId = generation.id;
            version.documentId = DOCUMENT;version.knowledgeResourceId = RESOURCE;version.sourceVersion = 1L;
            generation.documentId = DOCUMENT;generation.sourceVersion = 1L;generation.originalGenerationId = GENERATION;
            generation.vectorType = "QDRANT";generation.vectorEndpoint = endpoint;generation.collectionName = collection;generation.chunkCount = 3;
            var mapper = (KnowledgeMapper) Proxy.newProxyInstance(KnowledgeMapper.class.getClassLoader(), new Class<?>[]{KnowledgeMapper.class}, (proxy, method, args) -> switch (method.getName()) {
                case "findDocument" -> DOCUMENT.equals(args[0]) ? document : null;
                case "findDocumentVersionByNumber" -> version;
                case "findGeneration" -> generation;
                case "listChunks" -> chunks;
                default -> throw new UnsupportedOperationException(method.getName());
            });
            data = new KnowledgeData(mapper, new PersistenceSupport(JSON, null, null), null);
            resetChunks();
        }
        void resetChunks() {
            chunks.clear();
            for (String role : List.of("PARENT", "CHILD", "CHILD")) {
                var chunk = row(new ChunkRow(), UUID.randomUUID().toString());
                chunk.documentId = DOCUMENT;chunk.documentVersion = 1L;chunk.knowledgeResourceId = RESOURCE;chunk.generationId = generation.id;chunk.chunkRole = role;
                chunks.add(chunk);
            }
        }
    }

    private static <T extends DomainRow> T row(T row, String id) {
        row.id = id;row.statusCd = "VALID";row.createdAt = Timestamp.from(Instant.now());row.updatedAt = row.createdAt;return row;
    }

    private static final class HttpFixture implements AutoCloseable {
        final String collection = "newplatform_attachment_audit_fixture";
        final HttpServer server;
        final Map<String, Object> config;
        final VectorStoreGateway gateway;
        String mode = "valid";boolean filtered;int confirmations;
        HttpFixture(String type) throws Exception {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/", exchange -> {
                Object result;
                int status = mode.equals("unavailable") ? 503 : 200;
                var body = exchange.getRequestBody().readAllBytes();
                String path = exchange.getRequestURI().getPath();
                if (mode.startsWith("delete-")) {
                    if (exchange.getRequestMethod().equals("DELETE")) result = Map.of("status", "ok", "result", false);
                    else { confirmations++;status = mode.equals("delete-missing") ? 404 : 200;result = Map.of("status", "ok", "result", Map.of()); }
                } else if (mode.equals("missing")) {
                    if (type.equals("MILVUS")) result = Map.of("code", 0, "data", Map.of("has", false));
                    else { status = 404;result = Map.of(); }
                } else if (path.endsWith("/has")) result = Map.of("code", 0, "data", Map.of("has", true));
                else if (path.startsWith("/v1/schema/")) result = Map.of("class", "N" + collection.substring(1));
                else {
                    var request = JSON.readValue(body, Map.class);
                    String raw = JSON.writeValueAsString(request);
                    filtered = raw.contains(DOCUMENT) && raw.contains("sourceVersion") && raw.contains("7");
                    if (type.equals("QDRANT")) filtered &= Boolean.TRUE.equals(request.get("exact"));
                    if (type.equals("MILVUS")) filtered &= "Strong".equals(request.get("consistencyLevel")) && List.of("count(*)").equals(request.get("outputFields"));
                    long count = mode.equals("invalid") ? -1 : 2;
                    result = switch (type) {
                        case "QDRANT" -> Map.of("status", "ok", "result", Map.of("count", count));
                        case "ELASTICSEARCH" -> Map.of("count", count, "_shards", Map.of("failed", 0));
                        case "MILVUS" -> Map.of("code", 0, "data", List.of(Map.of("count(*)", count)));
                        default -> Map.of("data", Map.of("Aggregate", Map.of("N" + collection.substring(1), List.of(Map.of("meta", Map.of("count", count))))));
                    };
                }
                byte[] response = JSON.writeValueAsBytes(result);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(status, response.length);exchange.getResponseBody().write(response);exchange.close();
            });server.start();
            String url = "http://127.0.0.1:" + server.getAddress().getPort();
            config = Map.of("vectorType", type, "qdrantUrl", url, "qdrantCredentialRef", "");
            gateway = new VectorStoreGateway(WebClient.builder(), null, new KnowledgeVectorSettings(type, url, "", "", "", "", null));
        }
        @Override public void close() { server.stop(0); }
    }

    private static final class PgFixture implements Driver {
        String sql, sqlState;final Map<Integer, Object> parameters = new LinkedHashMap<>();
        @Override public Connection connect(String url, Properties properties) {
            return proxy(Connection.class, (method, args) -> switch (method) {
                case "prepareStatement" -> { sql = (String) args[0];yield proxy(PreparedStatement.class, (operation, values) -> switch (operation) {
                    case "setString", "setLong" -> { parameters.put((Integer) values[0], values[1]);yield null; }
                    case "executeQuery" -> {
                        if (sqlState != null) throw new SQLException("fixture", sqlState);
                        yield proxy(ResultSet.class, (read, unused) -> switch (read) { case "next" -> true;case "getLong" -> 2L;case "wasNull", "isClosed" -> false;case "close" -> null;default -> throw new UnsupportedOperationException(read); });
                    }
                    case "close" -> null;default -> throw new UnsupportedOperationException(operation);
                }); }
                case "close" -> null;default -> throw new UnsupportedOperationException(method);
            });
        }
        @Override public boolean acceptsURL(String url) { return true; }
        @Override public DriverPropertyInfo[] getPropertyInfo(String url, Properties properties) { return new DriverPropertyInfo[0]; }
        @Override public int getMajorVersion() { return 1; } @Override public int getMinorVersion() { return 0; }
        @Override public boolean jdbcCompliant() { return false; } @Override public java.util.logging.Logger getParentLogger() { return java.util.logging.Logger.getGlobal(); }
    }

    @FunctionalInterface private interface Invocation { Object invoke(String method, Object[] args) throws Throwable; }
    private static <T> T proxy(Class<T> type, Invocation invocation) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, (proxy, method, args) -> invocation.invoke(method.getName(), args)));
    }
    private static void equal(Object expected, Object actual, String label) {
        if (!Objects.equals(expected, actual)) throw new AssertionError(label + " expected=" + expected + " actual=" + actual);
        checks++;System.out.println("PASS " + label);
    }
    private static void rejects(String code, Runnable action) {
        try { action.run(); } catch (ApiException error) { equal(code, error.code(), "明确失败 " + code);return; }
        throw new AssertionError("应拒绝 " + code);
    }
}
