package com.shenzhenenergy.newplatform.knowledge;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.shenzhenenergy.newplatform.core.ApiException;
import com.shenzhenenergy.newplatform.core.SecretService;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.springframework.web.reactive.function.client.WebClient;

import java.lang.reflect.Proxy;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.sql.*;
import java.util.*;
import java.util.logging.Logger;

/** 生产网关的ES loopback协议夹具和PG JDBC契约夹具；不访问业务数据库。 */
public final class PgEsGatewayProbe {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String COLLECTION = "newplatform_" + "long_generation_".repeat(8);
    private static final String ID = "11111111-2222-3333-4444-555555555555";
    private static final String SECOND = "aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee";
    private static final String DOCUMENT = "doc-\"\\\n' OR true --";
    private static final String SECRET = "synthetic-es-pg-password";
    private static final String URL = "jdbc:postgresql://127.0.0.1:1/fixture?sslmode=disable";
    private static int passed, failed;

    public static void main(String[] args) throws Exception {
        test("ES create/auth/dense vector schema", () -> esCreate("new"));
        for (String mode : List.of("existing", "dimensions", "schema", "metric", "unindexed", "business"))
            test("ES create " + mode, () -> esCreate(mode));
        for (String mode : List.of("ok", "errors", "missing-errors", "partial", "duplicate", "bad-id", "wrong-index", "item-error", "item-status", "missing-items"))
            test("ES bulk " + mode, () -> esBulk(mode));
        for (String mode : List.of("ok", "negative", "missing-score", "bad-id", "duplicate", "too-many", "timed-out", "partial-shards", "business"))
            test("ES search " + mode, () -> esSearch(mode));
        for (String mode : List.of("ok", "missing", "business", "http")) test("ES delete " + mode, () -> esDelete(mode));
        test("ES generated name boundary", () -> {
            try (EsFixture f = new EsFixture()) {
                expect(400, () -> f.gateway().delete(f.config(), "foreign_index")); equal(0, f.requests);
            }
        });
        FakePg pg = new FakePg(); DriverManager.registerDriver(pg);
        try {
            test("PG create/schema-qualified bounded deterministic table", () -> pgCreate(pg));
            for (String mode : List.of("existing", "dimensions", "schema", "no-primary", "view", "missing-extension"))
                test("PG create " + mode, () -> pgExisting(pg, mode));
            for (String mode : List.of("ok", "success-no-info", "partial", "missing-count", "zero-count", "exception"))
                test("PG upsert atomic " + mode, () -> pgUpsert(pg, mode));
            for (String mode : List.of("ok", "null-score", "nan-score", "bad-id")) test("PG search " + mode, () -> pgSearch(pg, mode));
            test("PG delete own table idempotent", () -> pgDelete(pg));
            test("PG rejects foreign collection before JDBC", () -> {
                pg.reset("ok"); expect(400, () -> pgGateway().delete(pgConfig(), "business_table")); equal(0, pg.connections);
            });
            test("PG JDBC failures sanitized", () -> {
                pg.reset("connect-fail"); expect(502, () -> pgGateway().create(pgConfig(), COLLECTION, 3));
            });
            test("PG URI normalized before JDBC", () -> {
                pg.reset("ok"); Map<String, Object> config = new HashMap<>(pgConfig()); config.put("qdrantUrl", URL.substring(5));
                pgGateway().delete(config, COLLECTION); equal(URL, pg.url);
            });
        } finally { DriverManager.deregisterDriver(pg); }
        System.out.printf("PG_ES_GATEWAY_PROBE passed=%d failed=%d%n", passed, failed);
        if (failed > 0) System.exit(1);
    }

    private static void esCreate(String mode) throws Exception {
        try (EsFixture f = new EsFixture()) {
            f.responder = (method, path, query, body, contentType) -> {
                if (method.equals("GET")) {
                    equal("/proxy/" + COLLECTION + "/_mapping", path);
                    if (mode.equals("new")) return new Reply(404, Map.of());
                    if (mode.equals("business")) return new Reply(200, Map.of("error", Map.of("reason", SECRET)));
                    Map<String, Object> vector = new LinkedHashMap<>(Map.of("type", "dense_vector", "dims", mode.equals("dimensions") ? 2 : 3,
                            "index", !mode.equals("unindexed"), "similarity", mode.equals("metric") ? "dot_product" : "cosine"));
                    return new Reply(200, Map.of(COLLECTION, Map.of("mappings", Map.of("properties", Map.of("vector", vector,
                            "documentId", Map.of("type", mode.equals("schema") ? "text" : "keyword"), "sourceVersion", Map.of("type", "long"))))));
                }
                equal("PUT", method); equal("/proxy/" + COLLECTION, path);
                Map<?, ?> properties = map(map(map(body).get("mappings")).get("properties"));
                equal(Map.of("type", "dense_vector", "dims", 3, "index", true, "similarity", "cosine"), properties.get("vector"));
                equal(Map.of("type", "keyword"), properties.get("documentId")); equal(Map.of("type", "long"), properties.get("sourceVersion"));
                return new Reply(200, Map.of("acknowledged", true, "shards_acknowledged", true, "index", COLLECTION));
            };
            if (Set.of("dimensions", "schema", "metric", "unindexed").contains(mode)) expect(409, () -> f.gateway().create(f.config(), COLLECTION, 3));
            else if (mode.equals("business")) expect(502, () -> f.gateway().create(f.config(), COLLECTION, 3));
            else f.gateway().create(f.config(), COLLECTION, 3);
            f.verify(); equal(mode.equals("new") ? 2 : 1, f.requests);
        }
    }

    private static void esBulk(String mode) throws Exception {
        try (EsFixture f = new EsFixture()) {
            f.responder = (method, path, query, body, contentType) -> {
                equal("POST", method); equal("/proxy/" + COLLECTION + "/_bulk", path); equal("refresh=wait_for", query);
                check(contentType.startsWith("application/x-ndjson"), "NDJSON content type");
                String raw = (String) body; check(raw.endsWith("\n"), "NDJSON trailing newline");
                String[] lines = raw.split("\n"); equal(4, lines.length);
                for (int i = 0; i < 2; i++) {
                    Map<?, ?> action = map(JSON.readValue(lines[i * 2], Map.class)), data = map(JSON.readValue(lines[i * 2 + 1], Map.class));
                    equal(i == 0 ? ID : SECOND, map(action.get("index")).get("_id"));
                    equal(DOCUMENT, data.get("documentId")); equal(7, data.get("sourceVersion"));
                    equal(List.of(1.0, 0.0, 0.0), data.get("vector")); check(!data.containsKey("text") && !data.containsKey("payload"), "no downstream body");
                }
                Map<String, Object> first = new LinkedHashMap<>(Map.of("_id", mode.equals("bad-id") ? "foreign" : ID,
                        "_index", mode.equals("wrong-index") ? "foreign" : COLLECTION, "status", mode.equals("item-status") ? 400 : 201));
                if (mode.equals("item-error")) first.put("error", Map.of("reason", SECRET));
                List<?> items = List.of(Map.of("index", first), Map.of("index", Map.of("_id", mode.equals("duplicate") ? ID : SECOND, "_index", COLLECTION, "status", 200)));
                if (mode.equals("partial")) items = List.of(items.getFirst());
                Map<String, Object> result = new LinkedHashMap<>();
                if (!mode.equals("missing-errors")) result.put("errors", mode.equals("errors"));
                if (!mode.equals("missing-items")) result.put("items", items);
                return new Reply(200, result);
            };
            if (mode.equals("ok")) f.gateway().upsert(f.config(), COLLECTION, points());
            else expect(502, () -> f.gateway().upsert(f.config(), COLLECTION, points()));
            f.verify(); equal(1, f.requests);
        }
    }

    private static void esSearch(String mode) throws Exception {
        try (EsFixture f = new EsFixture()) {
            f.responder = (method, path, query, body, contentType) -> {
                equal("POST", method); equal("/proxy/" + COLLECTION + "/_search", path);
                Map<?, ?> b = map(body), scriptScore = map(map(b.get("query")).get("script_score"));
                equal(false, b.get("_source"));
                equal(List.of(Map.of("term", Map.of("documentId", DOCUMENT)), Map.of("term", Map.of("sourceVersion", 7))),
                        map(map(scriptScore.get("query")).get("bool")).get("filter"));
                Map<?, ?> script = map(scriptScore.get("script"));
                equal("cosineSimilarity(params.queryVector, 'vector') + 1.0", script.get("source"));
                equal(List.of(1.0, 0.0, 0.0), map(script.get("params")).get("queryVector"));
                if (mode.equals("business")) return new Reply(200, Map.of("error", Map.of("reason", SECRET)));
                Map<String, Object> hit = new LinkedHashMap<>(Map.of("_id", mode.equals("bad-id") ? "foreign" : ID, "_source", Map.of("text", SECRET)));
                if (!mode.equals("missing-score")) hit.put("_score", mode.equals("negative") ? 0.25 : 1.75);
                Object hits = mode.equals("duplicate") || mode.equals("too-many") ? List.of(hit, hit) : List.of(hit);
                return new Reply(200, Map.of("timed_out", mode.equals("timed-out"), "_shards", Map.of("failed", mode.equals("partial-shards") ? 1 : 0), "hits", Map.of("hits", hits)));
            };
            if (mode.equals("ok") || mode.equals("negative")) equal(List.of(Map.of("id", ID, "score", mode.equals("negative") ? -0.75 : 0.75)),
                    f.gateway().search(f.config(), COLLECTION, List.of(1.0, 0.0, 0.0), DOCUMENT, 7, 2));
            else expect(502, () -> f.gateway().search(f.config(), COLLECTION, List.of(1.0, 0.0, 0.0), DOCUMENT, 7, mode.equals("too-many") ? 1 : 2));
            f.verify(); equal(1, f.requests);
        }
    }

    private static void esDelete(String mode) throws Exception {
        try (EsFixture f = new EsFixture()) {
            f.responder = (method, path, query, body, contentType) -> {
                equal("DELETE", method); equal("/proxy/" + COLLECTION, path);
                return new Reply(mode.equals("missing") ? 404 : mode.equals("http") ? 403 : 200,
                        mode.equals("business") ? Map.of("acknowledged", false, "error", SECRET) : Map.of("acknowledged", true));
            };
            if (mode.equals("business") || mode.equals("http")) expect(502, () -> f.gateway().delete(f.config(), COLLECTION));
            else f.gateway().delete(f.config(), COLLECTION);
            f.verify(); equal(1, f.requests);
        }
    }

    private static void pgCreate(FakePg pg) throws Exception {
        pg.reset("ok"); pgGateway().create(pgConfig(), COLLECTION, 3);
        equal("probe_user", pg.properties.getProperty("user")); equal(SECRET, pg.properties.getProperty("password"));
        equal(URL, pg.url); equal(1, pg.commits); equal(0, pg.rollbacks);
        String sql = pg.sql.stream().filter(x -> x.startsWith("CREATE TABLE")).findFirst().orElseThrow();
        String table = sql.split("\"")[3]; check(table.matches("newplatform_[a-z0-9_]+") && table.length() <= 63, "safe table name");
        check(sql.contains("\"public\".\"vector\"(3)") && sql.contains("PRIMARY KEY"), "qualified vector type and PK");
        pg.reset("ok"); pgGateway().create(pgConfig(), COLLECTION, 3);
        check(pg.sql.stream().anyMatch(x -> x.contains("\"" + table + "\"")), "stable table mapping");
        pg.reset("ok"); pgGateway().create(pgConfig(), COLLECTION + "x", 3);
        check(pg.sql.stream().noneMatch(x -> x.contains("\"" + table + "\"")), "full collection name distinguishes table");
    }

    private static void pgExisting(FakePg pg, String mode) throws Exception {
        pg.reset(mode);
        if (mode.equals("existing")) pgGateway().create(pgConfig(), COLLECTION, 3);
        else expect(mode.equals("missing-extension") ? 503 : 409, () -> pgGateway().create(pgConfig(), COLLECTION, 3));
        check(pg.sql.stream().noneMatch(x -> x.startsWith("CREATE")), "existing objects not overwritten and extension never installed");
    }

    private static void pgUpsert(FakePg pg, String mode) throws Exception {
        pg.reset(mode);
        boolean success = mode.equals("ok") || mode.equals("success-no-info");
        if (success) pgGateway().upsert(pgConfig(), COLLECTION, points());
        else expect(502, () -> pgGateway().upsert(pgConfig(), COLLECTION, points()));
        equal(success ? 1 : 0, pg.commits); equal(success ? 0 : 1, pg.rollbacks);
        String sql = pg.sql.stream().filter(x -> x.startsWith("INSERT")).findFirst().orElseThrow();
        check(sql.contains("ON CONFLICT") && !sql.contains(DOCUMENT) && !sql.contains(SECRET), "parameterized UUID upsert");
        equal(2, pg.batches.size()); equal(DOCUMENT, pg.batches.getFirst().get(2)); equal(7L, pg.batches.getFirst().get(3));
        check(pg.batches.getFirst().get(1) instanceof UUID, "typed UUID parameter"); equal("[1.0,0.0,0.0]", pg.batches.getFirst().get(4));
    }

    private static void pgSearch(FakePg pg, String mode) throws Exception {
        pg.reset(mode);
        if (mode.equals("ok")) equal(List.of(Map.of("id", ID, "score", 0.75)), pgGateway().search(pgConfig(), COLLECTION, List.of(1.0, 0.0, 0.0), DOCUMENT, 7, 2));
        else expect(502, () -> pgGateway().search(pgConfig(), COLLECTION, List.of(1.0, 0.0, 0.0), DOCUMENT, 7, 2));
        String sql = pg.sql.stream().filter(x -> x.startsWith("SELECT id")).findFirst().orElseThrow();
        check(sql.contains("OPERATOR(\"public\".<=>)") && sql.contains("document_id = ?") && sql.contains("source_version = ?") && sql.contains("LIMIT ?"), "qualified filtered cosine SQL");
        check(!sql.contains(DOCUMENT) && !sql.contains(SECRET), "parameterized search");
        equal(DOCUMENT, pg.searchParameters.get(2)); equal(7L, pg.searchParameters.get(3)); equal(2, pg.searchParameters.get(4));
    }

    private static void pgDelete(FakePg pg) throws Exception {
        pg.reset("ok"); pgGateway().delete(pgConfig(), COLLECTION); pgGateway().delete(pgConfig(), COLLECTION);
        equal(2L, pg.sql.stream().filter(x -> x.startsWith("DROP TABLE IF EXISTS \"public\".\"newplatform_")).count());
        check(pg.sql.stream().noneMatch(x -> x.contains("CASCADE")), "drop does not cascade outside owned index");
    }

    private static List<Map<String, Object>> points() {
        return List.of(ID, SECOND).stream().map(id -> Map.<String, Object>of("id", id, "vector", List.of(1.0, 0.0, 0.0),
                "payload", Map.of("documentId", DOCUMENT, "sourceVersion", 7L, "text", SECRET))).toList();
    }
    private static Map<String, Object> pgConfig() { return Map.of("vectorType", "PGVECTOR", "qdrantUrl", URL, "qdrantCredentialRef", "CONFIG:knowledge.vector"); }
    private static VectorStoreGateway pgGateway() throws Exception { return gateway("PGVECTOR", URL); }
    private static VectorStoreGateway gateway(String type, String url) throws Exception {
        KnowledgeVectorSettings settings = new KnowledgeVectorSettings(type, url, SECRET, "", "probe_user", SECRET, null);
        return new VectorStoreGateway(WebClient.builder().defaultHeader("Authorization", "must-clear").defaultHeader("api-key", "must-clear"), new SecretService(null, ""), settings);
    }

    private static Map<?, ?> map(Object v) { if (v instanceof Map<?, ?> m) return m; throw new AssertionError("expected object"); }
    private static void equal(Object expected, Object actual) { if (!Objects.equals(expected, actual)) throw new AssertionError("expected protocol or JDBC value mismatch"); }
    private static void check(boolean value, String message) { if (!value) throw new AssertionError(message); }
    private static void expect(int status, Throwing body) throws Exception {
        try { body.run(); } catch (ApiException e) {
            equal(status, e.status()); check(!e.getMessage().contains(SECRET) && !e.getMessage().contains(DOCUMENT)
                    && !e.getMessage().contains("127.0.0.1") && e.getCause() == null, "sanitized error"); return;
        }
        throw new AssertionError("expected ApiException " + status);
    }
    private static void test(String name, Throwing body) {
        try { body.run(); passed++; System.out.println("PASS " + name); }
        catch (Throwable e) { failed++; System.out.println("FAIL " + name + " " + e.getClass().getSimpleName() + (e instanceof AssertionError ? " " + e.getMessage() : "")); }
    }
    @FunctionalInterface private interface Throwing { void run() throws Exception; }
    @FunctionalInterface private interface Responder { Reply reply(String method, String path, String query, Object body, String contentType) throws Exception; }
    private record Reply(int status, Object body) {}
    private static final class EsFixture implements AutoCloseable {
        final HttpServer server;
        int requests;
        Throwable failure;
        Responder responder;
        EsFixture() throws Exception {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0); server.createContext("/", this::handle); server.start();
        }
        String base() { return "http://127.0.0.1:" + server.getAddress().getPort() + "/proxy"; }
        Map<String, Object> config() { return Map.of("vectorType", "ELASTICSEARCH", "qdrantUrl", base(), "qdrantCredentialRef", "CONFIG:knowledge.vector"); }
        VectorStoreGateway gateway() throws Exception { return PgEsGatewayProbe.gateway("ELASTICSEARCH", base()); }
        void verify() { if (failure != null) throw new AssertionError("HTTP fixture assertion: " + failure.getMessage()); }
        void handle(HttpExchange exchange) {
            try (exchange) {
                requests++; Reply reply;
                try {
                    equal("ApiKey " + SECRET, exchange.getRequestHeaders().getFirst("Authorization")); equal(null, exchange.getRequestHeaders().getFirst("api-key"));
                    String contentType = Objects.toString(exchange.getRequestHeaders().getFirst("Content-Type"), "");
                    String text = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                    Object body = text.isEmpty() ? null : contentType.startsWith("application/x-ndjson") ? text : JSON.readValue(text, Object.class);
                    reply = responder.reply(exchange.getRequestMethod(), exchange.getRequestURI().getPath(), exchange.getRequestURI().getQuery(), body, contentType);
                } catch (Throwable e) { failure = e; reply = new Reply(500, Map.of()); }
                byte[] bytes = JSON.writeValueAsBytes(reply.body); exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(reply.status, bytes.length); exchange.getResponseBody().write(bytes);
            } catch (Exception e) { failure = e; }
        }
        public void close() { server.stop(0); }
    }

    /** JDBC接口替身：验证实际SQL、参数、提交和失败回滚；不声称证明数据库语法兼容性。 */
    private static final class FakePg implements Driver {
        String mode, url;
        Properties properties;
        int connections, commits, rollbacks;
        boolean transaction;
        final List<String> sql = new ArrayList<>();
        final List<Map<Integer, Object>> batches = new ArrayList<>();
        Map<Integer, Object> searchParameters;
        void reset(String value) { mode = value; sql.clear(); batches.clear(); connections = commits = rollbacks = 0; transaction = false; }
        public Connection connect(String jdbc, Properties info) throws SQLException {
            if (!acceptsURL(jdbc)) return null;
            connections++; url = jdbc; properties = info;
            if (mode.equals("connect-fail")) throw new SQLException(SECRET + DOCUMENT + jdbc);
            return proxy(Connection.class, (name, args) -> switch (name) {
                case "prepareStatement" -> statement((String) args[0]);
                case "setAutoCommit" -> { transaction = !(Boolean) args[0]; yield null; }
                case "commit" -> { check(transaction, "explicit transaction before commit"); commits++; yield null; }
                case "rollback" -> { check(transaction, "explicit transaction before rollback"); rollbacks++; yield null; }
                case "getAutoCommit" -> true;
                default -> null;
            });
        }
        private PreparedStatement statement(String text) {
            sql.add(text); Map<Integer, Object> parameters = new HashMap<>();
            return proxy(PreparedStatement.class, (name, args) -> {
                if (name.startsWith("set") && args != null && args.length >= 2 && args[0] instanceof Integer index) { parameters.put(index, args[1]); return null; }
                return switch (name) {
                    case "executeQuery" -> {
                        if (text.startsWith("SELECT id")) searchParameters = new HashMap<>(parameters);
                        yield result(rows(text));
                    }
                    case "executeUpdate" -> 1;
                    case "addBatch" -> { batches.add(new HashMap<>(parameters)); yield null; }
                    case "executeBatch" -> {
                        check(transaction, "batch autoCommit disabled");
                        if (mode.equals("exception")) throw new BatchUpdateException(SECRET + DOCUMENT, new int[]{1});
                        yield switch (mode) {
                            case "partial" -> new int[]{1, Statement.EXECUTE_FAILED};
                            case "missing-count" -> new int[]{1};
                            case "zero-count" -> new int[]{1, 0};
                            case "success-no-info" -> new int[]{Statement.SUCCESS_NO_INFO, Statement.SUCCESS_NO_INFO};
                            default -> new int[]{1, 1};
                        };
                    }
                    default -> null;
                };
            });
        }
        private List<Map<String, Object>> rows(String text) {
            if (text.contains("pg_extension")) return mode.equals("missing-extension") ? List.of() : List.of(Map.of("nspname", "public"));
            if (text.contains("pg_index")) return List.of(Map.of("primary_key", !mode.equals("no-primary")));
            if (text.contains("pg_attribute")) return List.of(
                    Map.of("attname", "id", "typname", "uuid", "nspname", "pg_catalog", "atttypmod", -1, "attnotnull", true),
                    Map.of("attname", "document_id", "typname", mode.equals("schema") ? "text" : "varchar", "nspname", "pg_catalog", "atttypmod", 132, "attnotnull", true),
                    Map.of("attname", "source_version", "typname", "int8", "nspname", "pg_catalog", "atttypmod", -1, "attnotnull", true),
                    Map.of("attname", "vector", "typname", "vector", "nspname", "public", "atttypmod", mode.equals("dimensions") ? 2 : 3, "attnotnull", true));
            if (text.contains("pg_class")) return Set.of("existing", "dimensions", "schema", "no-primary", "view").contains(mode) ? List.of(Map.of("relkind", mode.equals("view") ? "v" : "r")) : List.of();
            if (text.startsWith("SELECT id")) {
                Map<String, Object> hit = new HashMap<>(Map.of("id", mode.equals("bad-id") ? "foreign" : ID));
                hit.put("score", mode.equals("null-score") ? null : mode.equals("nan-score") ? Double.NaN : 0.75);
                return List.of(hit);
            }
            throw new AssertionError("unrecognized JDBC query");
        }
        private ResultSet result(List<Map<String, Object>> rows) {
            int[] cursor = {-1}; boolean[] wasNull = {false};
            return proxy(ResultSet.class, (name, args) -> {
                if (name.equals("next")) return ++cursor[0] < rows.size();
                if (name.equals("wasNull")) return wasNull[0];
                if (name.startsWith("get")) {
                    Map<String, Object> row = rows.get(cursor[0]);
                    Object value = row.get(args[0] instanceof Integer ? row.keySet().iterator().next() : args[0]); wasNull[0] = value == null;
                    return switch (name) {
                        case "getString" -> value == null ? null : String.valueOf(value);
                        case "getInt" -> value == null ? 0 : ((Number) value).intValue();
                        case "getDouble" -> value == null ? 0.0 : ((Number) value).doubleValue();
                        case "getBoolean" -> value != null && (Boolean) value;
                        default -> value;
                    };
                }
                return null;
            });
        }
        public boolean acceptsURL(String url) { return url.equals(URL); }
        public DriverPropertyInfo[] getPropertyInfo(String url, Properties info) { return new DriverPropertyInfo[0]; }
        public int getMajorVersion() { return 1; }
        public int getMinorVersion() { return 0; }
        public boolean jdbcCompliant() { return false; }
        public Logger getParentLogger() { return Logger.getGlobal(); }
    }
    @FunctionalInterface private interface Invocation { Object call(String name, Object[] args) throws Throwable; }
    @SuppressWarnings("unchecked")
    private static <T> T proxy(Class<T> type, Invocation invocation) {
        return (T) Proxy.newProxyInstance(PgEsGatewayProbe.class.getClassLoader(), new Class<?>[]{type}, (object, method, args) -> invocation.call(method.getName(), args));
    }
}
