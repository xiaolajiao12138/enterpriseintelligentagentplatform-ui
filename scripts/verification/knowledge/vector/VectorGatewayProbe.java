package com.shenzhenenergy.newplatform.knowledge;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.shenzhenenergy.newplatform.core.ApiException;
import com.shenzhenenergy.newplatform.core.SecretService;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.springframework.web.reactive.function.client.WebClient;

import java.lang.reflect.InvocationTargetException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.*;

/** 真实生产网关 + 自有 loopback HTTP fixture；不连接业务服务或真实厂商。 */
public final class VectorGatewayProbe {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String COLLECTION = "newplatform_k_gateway_probe";
    private static final String CLASS = "Newplatform_k_gateway_probe";
    private static final String ID = "11111111-2222-3333-4444-555555555555";
    private static final String SECOND_ID = "aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee";
    private static final String DOCUMENT = "doc-\"\\\n";
    private static final String TOKEN = "synthetic-gateway-fixture-key";
    private static int passed, failed;
    private static boolean legacy;

    public static void main(String[] args) throws Exception {
        legacy = args.length > 0 && "legacy".equals(args[0]);
        for (String type : List.of("QDRANT", "MILVUS", "WEAVIATE")) {
            test(type + " create schema/auth", () -> create(type));
            test(type + " existing compatible", () -> existing(type, false));
            test(type + " dimension mismatch", () -> existing(type, true));
            test(type + " upsert/auth", () -> upsert(type, "ok"));
            test(type + " partial batch rejected", () -> upsert(type, "partial"));
            test(type + " batch business error rejected", () -> upsert(type, "business"));
            test(type + " search/filter/projection", () -> search(type, "ok"));
            for (String bad : List.of("business", "missing-score", "bad-id", "not-list", "non-number", "duplicate", "too-many"))
                test(type + " search rejects " + bad, () -> search(type, bad));
            test(type + " create business error", () -> businessCreate(type));
            test(type + " delete missing", () -> delete(type, "missing"));
            test(type + " delete success", () -> delete(type, "ok"));
            test(type + " delete HTTP failure", () -> delete(type, "http"));
            test(type + " delete business failure", () -> delete(type, "business"));
            test(type + " malformed JSON sanitized", () -> malformed(type));
            test(type + " redirect rejected", () -> redirect(type));
            test(type + " generated collection boundary", () -> boundary(type));
            test(type + " deployment credential boundary", () -> credential(type));
        }
        test("WEAVIATE batch vector echo above 256KiB", () -> upsert("WEAVIATE", "large"));
        for (String suffix : List.of("?secret=unsafe", "#fragment", "/?", "/#"))
            test("URL rejects " + suffix.replace("secret=unsafe", "query"), () -> invalidUrl(suffix));
        test("URL rejects embedded credentials", () -> invalidUrl("userinfo"));
        test("URL rejects non HTTP", () -> invalidUrl("scheme"));
        test("historical missing vectorType remains Qdrant", () -> historical(false));
        test("typed global DB reference rejected before HTTP", VectorGatewayProbe::typedGlobalReference);
        test("historical missing vectorType permits bare DB reference", () -> historical(true));
        test("unknown vectorType rejected", VectorGatewayProbe::unknownType);
        System.out.printf("VECTOR_GATEWAY_PROBE passed=%d failed=%d mode=%s%n", passed, failed, legacy ? "legacy" : "green");
        if (failed > 0) System.exit(1);
    }

    private static void create(String type) throws Exception {
        try (Fixture f = new Fixture()) {
            f.responder = r -> {
                if (r.method.equals("GET")) return new Reply(404, Map.of());
                if (r.path.endsWith("/has")) return ok(Map.of("has", false));
                if (r.path.endsWith("/create") || r.path.endsWith("/load")) return ok(Map.of());
                return type.equals("QDRANT") ? qok(true) : new Reply(200, Map.of());
            };
            f.invoke("create", type, COLLECTION, 3);
            for (Request r : f.requests) auth(type, r);
            Request r = f.requests.stream().filter(x -> x.method.equals("PUT") || x.path.endsWith("/create")
                    || x.method.equals("POST") && x.path.endsWith("/schema")).findFirst().orElseThrow();
            if (type.equals("QDRANT")) {
                equal("/proxy/collections/" + COLLECTION, r.path);
                equal(Map.of("size", 3, "distance", "Cosine"), object(r.body).get("vectors"));
            } else if (type.equals("MILVUS")) {
                equal("/proxy/v2/vectordb/collections/create", r.path);
                Map<?, ?> b = object(r.body), schema = object(b.get("schema"));
                equal(false, schema.get("autoID")); equal(false, schema.get("enableDynamicField"));
                List<?> fields = list(schema.get("fields"));
                equal(4, fields.size());
                Map<?, ?> id = field(fields, "id"), vector = field(fields, "vector");
                equal("VarChar", id.get("dataType")); equal(true, id.get("isPrimary"));
                equal(3, object(vector.get("elementTypeParams")).get("dim"));
                equal("Int64", field(fields, "sourceVersion").get("dataType"));
                equal("COSINE", object(list(b.get("indexParams")).getFirst()).get("metricType"));
                check(f.requests.stream().anyMatch(x -> x.path.endsWith("/load")), "collection loaded");
            } else {
                equal("/proxy/v1/schema", r.path);
                Map<?, ?> b = object(r.body);
                equal(CLASS, b.get("class")); equal("none", b.get("vectorizer"));
                equal("cosine", object(b.get("vectorIndexConfig")).get("distance"));
                check(String.valueOf(b.get("description")).contains("3"), "dimension metadata");
                Map<?, ?> document = list(b.get("properties")).stream().map(VectorGatewayProbe::object)
                        .filter(p -> "documentId".equals(p.get("name"))).findFirst().orElseThrow();
                equal("field", document.get("tokenization"));
            }
        }
    }

    private static void existing(String type, boolean mismatch) throws Exception {
        try (Fixture f = new Fixture()) {
            f.responder = r -> {
                if (type.equals("QDRANT")) return qok(Map.of("config", Map.of("params", Map.of("vectors", Map.of("size", 3, "distance", "Cosine")))));
                if (type.equals("MILVUS")) return r.path.endsWith("/has") ? ok(Map.of("has", true))
                        : r.path.endsWith("/load") ? ok(Map.of()) : ok(Map.of("fields", List.of(Map.of("name", "vector", "type", "FloatVector", "params", List.of(Map.of("key", "dim", "value", "3"))))));
                return new Reply(200, Map.of("class", CLASS, "description", "newplatform-vector-dimensions:3", "vectorizer", "none", "vectorIndexConfig", Map.of("distance", "cosine")));
            };
            if (mismatch) expect(409, () -> f.invoke("create", type, COLLECTION, 2));
            else f.invoke("create", type, COLLECTION, 3);
            check(f.requests.stream().noneMatch(r -> r.method.equals("PUT") || r.path.endsWith("/create")
                    || r.method.equals("POST") && r.path.endsWith("/schema")), "existing not recreated");
        }
    }

    private static void upsert(String type, String mode) throws Exception {
        try (Fixture f = new Fixture()) {
            f.responder = r -> {
                auth(type, r);
                if (mode.equals("business")) return type.equals("QDRANT") ? new Reply(200, Map.of("status", Map.of("error", "private-downstream-text")))
                        : type.equals("MILVUS") ? new Reply(200, Map.of("code", 65535, "message", "private-downstream-text"))
                        : new Reply(200, List.of(Map.of("id", ID, "result", Map.of("status", "SUCCESS", "errors", Map.of("error", List.of(Map.of("message", "private-downstream-text")))))));
                if (type.equals("QDRANT")) {
                    equal("/proxy/collections/" + COLLECTION + "/points", r.path); equal("wait=true", r.query);
                    equal(ID, object(list(object(r.body).get("points")).getFirst()).get("id"));
                    return qok(Map.of("status", mode.equals("partial") ? "acknowledged" : "completed"));
                }
                if (type.equals("MILVUS")) {
                    equal("/proxy/v2/vectordb/entities/upsert", r.path);
                    Map<?, ?> row = object(list(object(r.body).get("data")).getFirst());
                    equal(ID, row.get("id")); equal(DOCUMENT, row.get("documentId")); equal(7, row.get("sourceVersion"));
                    return ok(Map.of("upsertCount", 1));
                }
                equal("/proxy/v1/batch/objects", r.path);
                Map<?, ?> row = object(list(object(r.body).get("objects")).getFirst());
                equal(CLASS, row.get("class")); equal(ID, row.get("id"));
                equal(DOCUMENT, object(row.get("properties")).get("documentId"));
                Map<String, Object> success = Map.of("id", ID, "result", Map.of("status", "SUCCESS"),
                        "properties", Map.of("text", mode.equals("large") ? "x".repeat(300_000) : "synthetic"));
                return new Reply(200, mode.equals("partial") ? List.of(success, Map.of("id", SECOND_ID, "result", Map.of("status", "FAILED",
                        "errors", Map.of("error", List.of(Map.of("message", "private-downstream-text")))))) : List.of(success));
            };
            List<Map<String, Object>> points = new ArrayList<>();
            for (String id : mode.equals("partial") ? List.of(ID, SECOND_ID) : List.of(ID)) points.add(Map.of("id", id, "vector", List.of(0.1, 0.2, 0.3),
                    "payload", Map.of("documentId", DOCUMENT, "sourceVersion", 7L, "text", "must-not-return")));
            Throwing call = () -> f.invoke("upsert", type, COLLECTION, points);
            if (mode.equals("ok") || mode.equals("large")) call.run(); else expect(502, call);
        }
    }

    private static void search(String type, String mode) throws Exception {
        try (Fixture f = new Fixture()) {
            f.responder = r -> {
                auth(type, r); Map<?, ?> b = object(r.body);
                if (type.equals("QDRANT")) {
                    equal("/proxy/collections/" + COLLECTION + "/points/search", r.path);
                    List<?> filters = list(object(b.get("filter")).get("must"));
                    equal(DOCUMENT, object(object(filters.getFirst()).get("match")).get("value"));
                    equal(7, object(object(filters.get(1)).get("match")).get("value"));
                } else if (type.equals("MILVUS")) {
                    equal("/proxy/v2/vectordb/entities/search", r.path);
                    equal("Strong", b.get("consistencyLevel")); equal("vector", b.get("annsField"));
                    String filter = String.valueOf(b.get("filter"));
                    check(filter.contains(JSON.writeValueAsString(DOCUMENT)) && filter.contains("sourceVersion == 7"), "safe exact Milvus filter");
                } else {
                    equal("/proxy/v1/graphql", r.path);
                    String q = String.valueOf(b.get("query"));
                    check(q.contains(CLASS) && q.contains("nearVector") && q.contains("valueInt:7")
                            && q.contains("valueText:" + JSON.writeValueAsString(DOCUMENT)), "safe exact GraphQL filters");
                }
                if (mode.equals("business")) return type.equals("QDRANT") ? new Reply(200, Map.of("status", Map.of("error", "private-downstream-text")))
                        : type.equals("MILVUS") ? new Reply(200, Map.of("code", 1800, "message", "private-downstream-text"))
                        : new Reply(200, Map.of("errors", List.of(Map.of("message", "private-downstream-text")), "data", Map.of()));
                Map<String, Object> hit = new LinkedHashMap<>();
                hit.put("id", mode.equals("bad-id") ? "../foreign" : ID);
                if (!mode.equals("missing-score")) hit.put(type.equals("QDRANT") ? "score" : "distance", mode.equals("non-number") ? "NaN" : type.equals("WEAVIATE") ? 0.25 : 0.75);
                hit.put("text", "untrusted-private-body");
                Object rows = mode.equals("not-list") ? Map.of() : mode.equals("duplicate") || mode.equals("too-many") ? List.of(hit, hit) : List.of(hit);
                if (type.equals("QDRANT")) return qok(rows);
                if (type.equals("MILVUS")) return ok(rows);
                if (rows instanceof List<?> list) rows = list.stream().map(x -> Map.of("_additional", x, "text", "untrusted-private-body")).toList();
                return new Reply(200, Map.of("data", Map.of("Get", Map.of(CLASS, rows))));
            };
            Throwing call = () -> {
                @SuppressWarnings("unchecked") List<Map<String, Object>> result = (List<Map<String, Object>>) f.invoke("search", type, COLLECTION, List.of(0.1, 0.2, 0.3), DOCUMENT, 7L, mode.equals("too-many") ? 1 : 2);
                equal(List.of(Map.of("id", ID, "score", 0.75)), result);
            };
            if (mode.equals("ok")) call.run(); else expect(502, call);
        }
    }

    private static void businessCreate(String type) throws Exception {
        try (Fixture f = new Fixture()) {
            f.responder = r -> type.equals("QDRANT") ? new Reply(200, Map.of("status", Map.of("error", "private-downstream-text")))
                    : type.equals("MILVUS") ? new Reply(200, Map.of("code", 1100, "message", "private-downstream-text"))
                    : new Reply(200, Map.of("error", List.of(Map.of("message", "private-downstream-text"))));
            expect(502, () -> f.invoke("create", type, COLLECTION, 3));
        }
    }

    private static void delete(String type, String mode) throws Exception {
        try (Fixture f = new Fixture()) {
            f.responder = r -> {
                auth(type, r);
                if (type.equals("MILVUS") && r.path.endsWith("/has")) return ok(Map.of("has", !mode.equals("missing")));
                if (mode.equals("missing")) return new Reply(404, Map.of("error", "private-downstream-text"));
                if (mode.equals("http")) return new Reply(403, Map.of("error", "private-downstream-text"));
                if (mode.equals("business")) return new Reply(200, type.equals("MILVUS") ? Map.of("code", 65535, "message", "private-downstream-text")
                        : type.equals("QDRANT") ? Map.of("status", Map.of("error", "private-downstream-text")) : Map.of("error", List.of(Map.of("message", "private-downstream-text"))));
                return type.equals("QDRANT") ? qok(true) : type.equals("MILVUS") ? ok(Map.of()) : new Reply(200, Map.of());
            };
            Throwing call = () -> f.invoke("delete", type, COLLECTION);
            if (mode.equals("http") || mode.equals("business")) expect(502, call); else call.run();
        }
    }

    private static void malformed(String type) throws Exception {
        try (Fixture f = new Fixture()) {
            f.responder = r -> new Reply(200, "{private-downstream-text-not-json");
            expect(502, () -> f.invoke("search", type, COLLECTION, List.of(0.1), DOCUMENT, 7L, 1));
        }
    }

    private static void redirect(String type) throws Exception {
        try (Fixture f = new Fixture()) {
            f.responder = r -> new Reply(307, Map.of());
            expect(502, () -> f.invoke("search", type, COLLECTION, List.of(0.1), DOCUMENT, 7L, 1));
            equal(1, f.requests.size());
        }
    }

    private static void boundary(String type) throws Exception {
        try (Fixture f = new Fixture()) {
            for (String c : List.of("foreign", "newplatform_", "newplatform_../bad", "newplatform_Upper"))
                expect(400, () -> f.invoke("delete", type, c));
            equal(0, f.requests.size());
        }
    }

    private static void credential(String type) throws Exception {
        try (Fixture f = new Fixture()) {
            Map<String, Object> config = new HashMap<>(f.config(type));
            config.put("qdrantCredentialRef", "CONFIG:knowledge.vector");
            f.responder = r -> { auth(type, r); return type.equals("MILVUS") ? ok(Map.of("has", false)) : new Reply(404, Map.of()); };
            f.invokeConfig("delete", type, config, COLLECTION);
            equal(1, f.requests.size());
            config.put("qdrantUrl", f.base() + "/foreign");
            expect(409, () -> f.invokeConfig("delete", type, config, COLLECTION));
            equal(1, f.requests.size());
        }
    }

    private static void invalidUrl(String suffix) throws Exception {
        try (Fixture f = new Fixture()) {
            Map<String, Object> config = new HashMap<>(f.config("QDRANT"));
            config.put("qdrantUrl", suffix.equals("userinfo") ? "http://name:private@127.0.0.1:" + f.server.getAddress().getPort()
                    : suffix.equals("scheme") ? "ftp://127.0.0.1" : f.base() + suffix);
            expect(400, () -> f.invokeConfig("delete", "QDRANT", config, COLLECTION));
            equal(0, f.requests.size());
        }
    }

    private static void historical(boolean bareReference) throws Exception {
        try (Fixture f = new Fixture()) {
            f.responder = r -> { auth("QDRANT", r); return qok(true); };
            Map<String, Object> config = new HashMap<>(f.config("QDRANT")); config.remove("vectorType");
            if (bareReference) config.put("qdrantCredentialRef", "DB:fixture");
            f.invokeConfig("delete", "QDRANT", config, COLLECTION);
            equal("/proxy/collections/" + COLLECTION, f.requests.getFirst().path);
        }
    }

    private static void typedGlobalReference() throws Exception {
        try (Fixture f = new Fixture()) {
            for (String type : List.of("QDRANT", "MILVUS", "WEAVIATE")) {
                Map<String, Object> config = new HashMap<>(f.config(type));
                config.put("qdrantCredentialRef", "DB:fixture");
                expect(400, () -> f.invokeConfig("delete", type, config, COLLECTION));
            }
            equal(0, f.requests.size());
        }
    }

    private static void unknownType() throws Exception {
        try (Fixture f = new Fixture()) {
            expect(400, () -> f.invoke("delete", "OTHER", COLLECTION)); equal(0, f.requests.size());
        }
    }

    private static void auth(String type, Request r) {
        equal(type.equals("QDRANT") ? TOKEN : null, r.apiKey);
        equal(type.equals("QDRANT") ? null : "Bearer " + TOKEN, r.authorization);
    }
    private static Reply qok(Object result) { return new Reply(200, Map.of("status", "ok", "result", result)); }
    private static Reply ok(Object data) { return new Reply(200, Map.of("code", 0, "data", data)); }
    private static Map<?, ?> field(List<?> fields, String name) { return fields.stream().map(VectorGatewayProbe::object).filter(f -> name.equals(f.get("fieldName"))).findFirst().orElseThrow(); }
    private static Map<?, ?> object(Object value) { if (!(value instanceof Map<?, ?> m)) throw new AssertionError("expected object"); return m; }
    private static List<?> list(Object value) { if (!(value instanceof List<?> l)) throw new AssertionError("expected list"); return l; }
    private static void equal(Object expected, Object actual) { if (!Objects.equals(expected, actual)) throw new AssertionError("protocol value mismatch"); }
    private static void check(boolean condition, String message) { if (!condition) throw new AssertionError(message); }
    private static void expect(int status, Throwing task) throws Exception {
        try { task.run(); } catch (ApiException e) {
            equal(status, e.status());
            check(!e.getMessage().contains(TOKEN) && !e.getMessage().contains("private-downstream-text")
                    && !e.getMessage().contains("untrusted-private-body"), "error sanitized");
            return;
        }
        throw new AssertionError("expected ApiException " + status);
    }
    private static void test(String name, Throwing body) {
        try { body.run(); passed++; System.out.println("PASS " + name); }
        catch (Throwable e) { failed++; System.out.println("FAIL " + name + " " + e.getClass().getSimpleName() + (e instanceof AssertionError ? " " + e.getMessage() : "")); }
    }
    @FunctionalInterface private interface Throwing { void run() throws Exception; }
    @FunctionalInterface private interface Responder { Reply respond(Request request) throws Exception; }
    private record Reply(int status, Object body) {}
    private record Request(String method, String path, String query, String apiKey, String authorization, Object body) {}

    private static final class Fixture implements AutoCloseable {
        final HttpServer server;
        final List<Request> requests = new ArrayList<>();
        volatile Responder responder = r -> new Reply(500, Map.of());
        volatile Throwable handlerFailure;
        Fixture() throws Exception {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/", this::handle); server.start();
        }
        String base() { return "http://127.0.0.1:" + server.getAddress().getPort() + "/proxy"; }
        Map<String, Object> config(String type) { return Map.of("vectorType", type, "qdrantUrl", base(), "qdrantCredentialRef", "CONFIG:knowledge.vector:DB:fixture"); }
        Object invoke(String method, String type, Object... args) throws Exception { return invokeConfig(method, type, config(type), args); }
        Object invokeConfig(String method, String type, Map<String, Object> config, Object... args) throws Exception {
            SecretService secrets = new SecretService(null, "") { @Override public String resolve(String reference) { return "DB:fixture".equals(reference) ? TOKEN : ""; } };
            Class<?> gateway = Class.forName("com.shenzhenenergy.newplatform.knowledge." + (legacy ? "QdrantGateway" : "VectorStoreGateway"));
            WebClient.Builder builder = WebClient.builder().defaultHeader("Authorization", "must-be-cleared").defaultHeader("api-key", "must-be-cleared");
            Object target = legacy ? gateway.getConstructor(WebClient.Builder.class, SecretService.class).newInstance(builder, secrets)
                    : gateway.getConstructor(WebClient.Builder.class, SecretService.class, KnowledgeVectorSettings.class)
                    .newInstance(builder, secrets, new KnowledgeVectorSettings(type, base(), TOKEN, "", "", "", null));
            Object[] parameters = new Object[args.length + 1]; parameters[0] = config; System.arraycopy(args, 0, parameters, 1, args.length);
            try {
                return Arrays.stream(gateway.getMethods()).filter(m -> m.getName().equals(method)).findFirst().orElseThrow().invoke(target, parameters);
            } catch (InvocationTargetException e) {
                if (handlerFailure != null) throw new AssertionError("HTTP fixture assertion: " + handlerFailure.getMessage());
                if (e.getCause() instanceof Exception ex) throw ex;
                throw e;
            } finally { if (handlerFailure != null) throw new AssertionError("HTTP fixture assertion: " + handlerFailure.getMessage()); }
        }
        void handle(HttpExchange exchange) {
            try (exchange) {
                byte[] bytes = exchange.getRequestBody().readAllBytes();
                Request r = new Request(exchange.getRequestMethod(), exchange.getRequestURI().getPath(), exchange.getRequestURI().getQuery(),
                        exchange.getRequestHeaders().getFirst("api-key"), exchange.getRequestHeaders().getFirst("Authorization"),
                        bytes.length == 0 ? null : JSON.readValue(bytes, Object.class));
                requests.add(r);
                Reply reply;
                try { reply = responder.respond(r); } catch (Throwable e) { handlerFailure = e; reply = new Reply(500, Map.of()); }
                byte[] out = reply.body instanceof String text ? text.getBytes(StandardCharsets.UTF_8) : JSON.writeValueAsBytes(reply.body);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                if (reply.status == 307) exchange.getResponseHeaders().set("Location", base() + "/redirect-target");
                exchange.sendResponseHeaders(reply.status, out.length); exchange.getResponseBody().write(out);
            } catch (Exception e) { handlerFailure = e; }
        }
        @Override public void close() { server.stop(0); }
    }

}
