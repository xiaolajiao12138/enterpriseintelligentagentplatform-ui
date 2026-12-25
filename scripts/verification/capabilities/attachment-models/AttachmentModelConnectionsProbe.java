package com.shenzhenenergy.newplatform.capabilities;

import com.shenzhenenergy.newplatform.core.ApiException;
import com.shenzhenenergy.newplatform.core.SecretService;
import com.shenzhenenergy.newplatform.identity.AccessService;
import com.shenzhenenergy.newplatform.identity.ExecutionScope;
import com.shenzhenenergy.newplatform.runtime.UsageService;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;

/** 真实附件 HTTP、普通 Spring AI Embedding 与模型 SSE/完整响应，仅使用合成回环提供商。 */
public class AttachmentModelConnectionsProbe {
    private static int checks;
    private static final String EMBEDDING = "system-attachment-embedding";
    private static final String VISION = "system-attachment-vision";
    private static final List<Map<String, Object>> MESSAGES = List.of(Map.of("role", "system", "content", "original system prompt"),
            Map.of("role", "user", "content", List.of(Map.of("type", "text", "text", "original drawing prompt"),
                    Map.of("type", "image_url", "image_url", Map.of("url", "data:image/png;base64,c3ludGhldGlj")))));

    public static void main(String[] args) throws Exception {
        configurationBoundary();
        for (boolean full : List.of(false, true)) for (String key : List.of("", "synthetic-file-key")) {
            try (Fixture fixture = new Fixture(full, key)) {
                fixture.embedding();
                fixture.vision();
                fixture.ordinaryModel();
                fixture.rejectPermissions();
            }
        }
        try (Fixture fixture = new Fixture(true, "synthetic-file-key")) {
            fixture.badFrame = true;
            equal(List.of("complete report [REDACTED_SECRET]"), fixture.visionResult(), "完整响应也清除反射密钥");
            equal(2, fixture.requests.size(), "坏帧只补发一次");
            for (Request request : fixture.requests) {
                equal("Bearer synthetic-file-key", request.authorization(), "补发请求仍带文件密钥");
                equal("/v1/chat/completions", request.path(), "补发使用同一已校验端点");
                equal(MESSAGES, request.body().get("messages"), "原始提示词和图片保持不变");
            }
            equal(Map.of("1", "FAILED", "2", "SUCCEEDED"), fixture.usage.outcomes, "两次真实请求分别计量");
        }
        try (Fixture fixture = new Fixture(false, "synthetic-file-key")) {
            fixture.finish = "length";
            expect("MODEL_OUTPUT_INVALID", fixture::visionResult, "截断报告拒绝入库");
            equal(Map.of("1", "FAILED"), fixture.usage.outcomes, "截断报告记录调用失败");
        }
        invalidEmbeddingResponses();
        neverFollowRedirects();
        crossFrameRedaction();
        usageMetadata();
        streamingCancellation();
        System.out.println("ATTACHMENT_MODEL_CONNECTIONS_PASSED checks=" + checks);
    }

    private static void configurationBoundary() {
        equal(EMBEDDING, AttachmentModelConnections.EMBEDDING_ID, "固定 Embedding ID");
        equal(VISION, AttachmentModelConnections.VISION_ID, "固定视觉 ID");
        var empty = new AttachmentModelConnections("", "", "", "", "", "", 16384);
        equal(false, empty.configured(EMBEDDING), "全空 Embedding 不配置");
        equal(false, empty.configured(VISION), "仅默认 token 数不构成视觉连接");
        var missingEmbedding = expect("ATTACHMENT_EMBEDDING_CONFIG_MISSING", () -> empty.resourceConfig(EMBEDDING), "未配置不能生成 Embedding 模型");
        equal(true, missingEmbedding.getMessage().contains("platform.knowledge.attachment-automation.embedding"), "缺失错误指向 Embedding 配置路径");
        var missingVision = expect("ATTACHMENT_VISION_CONFIG_MISSING", () -> empty.resourceConfig(VISION), "未配置不能生成视觉模型");
        equal(true, missingVision.getMessage().contains("platform.knowledge.attachment-automation.vision"), "缺失错误指向视觉配置路径");
        for (String url : List.of("ftp://example.invalid/v1", "https://user:password@example.invalid/v1",
                "https://example.invalid/v1?key=value", "https://example.invalid/v1#key"))
            expect("ATTACHMENT_EMBEDDING_CONFIG_INVALID", () -> new AttachmentModelConnections(url, "model", "", "", "", "", 16384).resourceConfig(EMBEDDING), "禁止含凭证或非 HTTP 地址");
        expect("ATTACHMENT_EMBEDDING_CONFIG_INVALID", () -> new AttachmentModelConnections("http://example.invalid/v1", "", "", "", "", "", 16384).resourceConfig(EMBEDDING), "地址与模型须成组");
        expect("ATTACHMENT_EMBEDDING_CONFIG_INVALID", () -> new AttachmentModelConnections("", "", "key-only", "", "", "", 16384).resourceConfig(EMBEDDING), "单独密钥不能启用连接");
        expect("ATTACHMENT_VISION_CONFIG_INVALID", () -> new AttachmentModelConnections("", "", "", "http://example.invalid/v1", "model", "", 0).resourceConfig(VISION), "输出上限为正数");
        var invalidVision = expect("ATTACHMENT_VISION_CONFIG_INVALID", () -> new AttachmentModelConnections("", "", "", "https://user:secret@example.invalid/v1?key=private", "model", "file-key", 16384)
                .resourceConfig(VISION), "视觉非法 URL 使用专属错误码");
        equal(true, invalidVision.getMessage().contains("platform.knowledge.attachment-automation.vision"), "无效错误指向视觉配置路径");
        equal(false, invalidVision.getMessage().contains("secret"), "非法 URL 用户信息不回显");
        equal(false, invalidVision.getMessage().contains("private"), "非法 URL 查询信息不回显");
        equal(false, invalidVision.getMessage().contains("file-key"), "配置密钥不回显");
        var partial = new AttachmentModelConnections("http://example.invalid/v1", "model", "", "invalid-vision", "", "", 16384);
        equal(true, partial.configured(VISION), "不完整组仍被识别为已填写");
        equal("model", partial.resourceConfig(EMBEDDING).get("model"), "不完整视觉组不阻止投资使用 Embedding");
        equal("http://embeddings", new AttachmentModelConnections("http://embeddings", "model", "", "", "", "", 16384)
                .resourceConfig(EMBEDDING).get("baseUrl"), "端点规范化只匹配路径，不匹配主机名");
        equal("http://example.invalid", new AttachmentModelConnections("http://example.invalid/embeddings/", "model", "", "", "", "", 16384)
                .resourceConfig(EMBEDDING).get("baseUrl"), "无 v1 的完整端点同样支持");
    }

    private static void invalidEmbeddingResponses() throws Exception {
        try (Fixture fixture = new Fixture(false, "synthetic-file-key")) {
            for (String data : List.of("[]", "[{\"index\":0,\"embedding\":[1]}]",
                    "[{\"index\":0,\"embedding\":[1]},{\"index\":0,\"embedding\":[2]}]",
                    "[{\"index\":0,\"embedding\":[1]},{\"index\":2,\"embedding\":[2]}]",
                    "[{\"index\":0,\"embedding\":[1]},{\"index\":1,\"embedding\":[2,3]}]",
                    "[{\"index\":0,\"embedding\":[]},{\"index\":1,\"embedding\":[]}]",
                    "[{\"index\":0.5,\"embedding\":[1]},{\"index\":1,\"embedding\":[2]}]",
                    "[{\"index\":0,\"embedding\":[\"text\"]},{\"index\":1,\"embedding\":[2]}]",
                    "[{\"index\":0,\"embedding\":[1e99]},{\"index\":1,\"embedding\":[2]}]")) {
                fixture.embeddingResponse = "{\"data\":" + data + "}";
                expect("MODEL_OUTPUT_INVALID", () -> fixture.models.embed(fixture.scope(EMBEDDING, fixture.connections.resourceConfig(EMBEDDING)),
                        EMBEDDING, List.of("first", "second")), "拒绝异常向量数量、索引、维度和数值");
            }
            equal(9, fixture.requests.size(), "每个异常返回恰好一次真实调用");
            equal(true, fixture.usage.outcomes.values().stream().allMatch("FAILED"::equals), "异常向量均按失败计量");
        }
    }

    private static void neverFollowRedirects() throws Exception {
        try (Fixture fixture = new Fixture(false, "synthetic-file-key")) {
            fixture.redirect = true;
            expect("DOWNSTREAM_UNAVAILABLE", () -> fixture.models.embed(fixture.scope(EMBEDDING, fixture.connections.resourceConfig(EMBEDDING)),
                    EMBEDDING, List.of("first", "second")), "Embedding 拒绝重定向");
            expect("DOWNSTREAM_UNAVAILABLE", fixture::visionResult, "视觉请求拒绝重定向");
            equal(2, fixture.requests.size(), "两个请求都没有转向密钥接收端");
            equal(true, fixture.requests.stream().noneMatch(request -> request.path().equals("/redirected")), "重定向地址未收到请求或密钥");
            equal(Map.of("1", "FAILED", "2", "FAILED"), fixture.usage.outcomes, "重定向失败保留计量");
        }
    }

    private static void crossFrameRedaction() throws Exception {
        for (String key : List.of("synthetic-file-key", "synthetic-\"file\\key")) {
            for (boolean requireStop : List.of(false, true)) for (int split = 1; split < key.length(); split++) {
                try (Fixture fixture = new Fixture(false, key)) {
                    fixture.splitAt = split;
                    var output = fixture.models.chat(fixture.scope(VISION, fixture.connections.resourceConfig(VISION)),
                            VISION, MESSAGES, requireStop).collectList().block(Duration.ofSeconds(5));
                    equal("report [REDACTED_SECRET] tail", String.join("", output), "任意跨帧位置均脱敏：完整报告或普通文件视觉出口");
                    if (!requireStop) equal("report ", output.getFirst(), "首帧立即输出安全前缀");
                    equal("Bearer " + key, fixture.requests.getFirst().authorization(), "原文件凭证仍真实到达");
                    equal(MESSAGES, fixture.requests.getFirst().body().get("messages"), "跨帧处理不改提示词或图片");
                    equal(16384, fixture.requests.getFirst().body().get("max_tokens"), "输出参数不变");
                    equal(1, fixture.access.checked, "保持逐次权限检查");
                    equal(Map.of("1", "SUCCEEDED"), fixture.usage.outcomes, "跨帧脱敏保留成功计量");
                }
            }
        }
    }

    private static void usageMetadata() throws Exception {
        try (Fixture fixture = new Fixture(false, "synthetic-\"file\\key")) {
            fixture.echoUsage = true;
            fixture.embedding();
            equal(Map.of("prompt_tokens", 3, "completion_tokens", 0, "total_tokens", 3), fixture.usage.recordedUsage.get("1"),
                    "文件 Embedding 只向持久化边界传递数值用量");
            fixture.visionResult();
            var expected = Map.of("prompt_tokens", 3, "completion_tokens", 1, "total_tokens", 4);
            equal(expected, fixture.usage.recordedUsage.get("2"), "文件视觉成功计量剔除任意字符串、字段名及嵌套元数据");
            fixture.badFrame = true;
            fixture.visionResult();
            equal(expected, fixture.usage.recordedUsage.get("3"), "失败流的已知用量同样净化");
            equal(expected, fixture.usage.recordedUsage.get("4"), "完整补发响应同样净化用量");
            equal(Map.of("1", "SUCCEEDED", "2", "SUCCEEDED", "3", "FAILED", "4", "SUCCEEDED"), fixture.usage.outcomes,
                    "净化用量不改变逐次成功或失败结算");
            fixture.badFrame = false;
            var ordinary = Map.<String, Object>of("baseUrl", fixture.base, "model", "ordinary", "capabilities", List.of("VISION"),
                    "credentialRef", "DB:ordinary", "maxTokens", 17);
            var output = fixture.models.chat(fixture.scope("ordinary", ordinary), "ordinary", MESSAGES)
                    .collectList().block(Duration.ofSeconds(5));
            equal("report " + fixture.key, String.join("", output), "非文件模型不改变正文或流式行为");
            equal(fixture.key, fixture.usage.recordedUsage.get("5").get("debug"), "非文件模型保持既有原始用量契约");
            equal("Bearer ordinary-database-key", fixture.requests.getLast().authorization(), "非文件模型凭证来源不变");
        }
    }

    private static void streamingCancellation() throws Exception {
        try (Fixture fixture = new Fixture(false, "synthetic-file-key")) {
            fixture.splitAt = 7;
            fixture.pauseAfterFirst = true;
            var output = fixture.models.chat(fixture.scope(VISION, fixture.connections.resourceConfig(VISION)), VISION, MESSAGES)
                    .take(1).collectList().block(Duration.ofSeconds(3));
            equal(List.of("report "), output, "取消前只发安全前缀，保留可能的密钥片段");
            equal(1L, fixture.releaseResponse.getCount(), "未等待第二帧或 DONE 即返回首段");
            equal(Map.of("1", "FAILED"), fixture.usage.outcomes, "取消仍沿原路径计为失败");
            equal(1, fixture.requests.size(), "取消不重试或补发");
        }
    }

    private record Request(String path, String authorization, Map<String, Object> body) {}

    private static final class Fixture implements AutoCloseable {
        final HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        final java.util.concurrent.ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
        final List<Request> requests = new CopyOnWriteArrayList<>();
        final UsageService usage = new UsageService();
        final Guard access = new Guard();
        final ModelService models;
        final AttachmentModelConnections connections;
        final String key;
        final String base;
        volatile boolean badFrame;
        volatile boolean redirect;
        volatile String embeddingResponse;
        volatile String finish = "stop";
        volatile int splitAt;
        volatile boolean echoUsage;
        volatile boolean pauseAfterFirst;
        final java.util.concurrent.CountDownLatch releaseResponse = new java.util.concurrent.CountDownLatch(1);

        Fixture(boolean full, String key) throws Exception {
            this.key = key;
            server.setExecutor(executor);
            server.createContext("/", exchange -> {
                try (exchange) {
                    Map<String, Object> request = CapabilitySupport.JSON.readValue(exchange.getRequestBody(), Map.class);
                    String path = exchange.getRequestURI().getPath();
                    requests.add(new Request(path, Objects.toString(exchange.getRequestHeaders().getFirst("Authorization"), ""), request));
                    if (redirect) {
                        exchange.getResponseHeaders().set("Location", "/redirected");
                        exchange.sendResponseHeaders(307, -1);
                        return;
                    }
                    boolean stream = Boolean.TRUE.equals(request.get("stream"));
                    String response;
                    if (path.equals("/v1/embeddings")) {
                        response = embeddingResponse != null ? embeddingResponse : CapabilitySupport.json(Map.of("object", "list", "model", "file-embedding", "data",
                                List.of(Map.of("object", "embedding", "index", 1, "embedding", List.of(0.3, 0.4)),
                                        Map.of("object", "embedding", "index", 0, "embedding", List.of(0.1, 0.2))),
                                "usage", responseUsage(true)));
                    } else if (stream && badFrame) {
                        response = (echoUsage ? usageEvent() : "") + event("{broken json}");
                    } else if (stream && splitAt > 0) {
                        String first = event(CapabilitySupport.json(Map.of("choices", List.of(Map.of("delta", Map.of("content", "report " + key.substring(0, splitAt)))))));
                        String rest = event(CapabilitySupport.json(Map.of("choices", List.of(Map.of("delta", Map.of("content", key.substring(splitAt) + " tail"), "finish_reason", finish)))))
                                + usageEvent() + event("[DONE]");
                        if (pauseAfterFirst) {
                            exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
                            exchange.sendResponseHeaders(200, 0);
                            exchange.getResponseBody().write(first.getBytes(StandardCharsets.UTF_8));
                            exchange.getResponseBody().flush();
                            try { releaseResponse.await(5, java.util.concurrent.TimeUnit.SECONDS); }
                            catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); return; }
                            exchange.getResponseBody().write(rest.getBytes(StandardCharsets.UTF_8));
                            return;
                        }
                        response = first + rest;
                    } else if (stream) {
                        response = event(CapabilitySupport.json(Map.of("choices", List.of(Map.of("delta", Map.of("content", "report " + key), "finish_reason", finish)))))
                                + usageEvent() + event("[DONE]");
                    } else {
                        response = CapabilitySupport.json(Map.of("choices", List.of(Map.of("message", Map.of("content", "complete report " + key), "finish_reason", finish)),
                                "usage", responseUsage(false)));
                    }
                    byte[] bytes = response.getBytes(StandardCharsets.UTF_8);
                    exchange.getResponseHeaders().set("Content-Type", stream ? "text/event-stream" : "application/json");
                    exchange.sendResponseHeaders(200, bytes.length);
                    exchange.getResponseBody().write(bytes);
                }
            });
            server.start();
            base = "http://127.0.0.1:" + server.getAddress().getPort() + "/v1";
            connections = new AttachmentModelConnections(base + (full ? "/embeddings" : ""), "file-embedding", key,
                    base + (full ? "/chat/completions" : ""), "file-vision", key, 16384);
            var secrets = new SecretService();
            models = new ModelService(access, secrets, new CapabilityHttpClient(secrets), usage, null, connections);
        }

        void embedding() {
            Map<String, Object> config = connections.resourceConfig(EMBEDDING);
            equal(false, config.containsKey("apiKey"), "资源不保存密钥");
            equal(false, config.containsKey("credentialRef"), "文件连接不伪造凭证引用");
            equal(false, CapabilitySupport.json(config).contains("synthetic-file-key"), "资源与快照 JSON 不携带文件密钥");
            equal(base, config.get("baseUrl"), "完整端点规范化为 SDK 基址");
            List<List<Double>> vectors = models.embed(scope(EMBEDDING, config), EMBEDDING, List.of("first", "second"));
            equal(2, vectors.size(), "真实 SDK 返回向量数");
            equal(true, Math.abs(vectors.getFirst().getFirst() - 0.1) < 0.00001, "向量按输入索引重排");
            Request request = requests.getLast();
            equal("/v1/embeddings", request.path(), "完整/基址只拼一次 Embedding 路径");
            equal(key.isEmpty() ? "" : "Bearer " + key, request.authorization(), "Embedding 密钥真实到达或无鉴权");
            equal("file-embedding", request.body().get("model"), "使用文件 Embedding 模型");
            equal(Map.of("1", "SUCCEEDED"), usage.outcomes, "Embedding 保留逐次计量");
            equal(3, ((Number) usage.lastUsage.get("total_tokens")).intValue(), "Embedding 保留真实用量");
        }

        List<String> visionResult() {
            return models.chat(scope(VISION, connections.resourceConfig(VISION)), VISION, MESSAGES, true)
                    .collectList().block(Duration.ofSeconds(10));
        }

        void vision() {
            equal(List.of(key.isEmpty() ? "report " : "report [REDACTED_SECRET]"), visionResult(), "视觉输出不反射文件密钥");
            Request request = requests.getLast();
            equal("/v1/chat/completions", request.path(), "完整/基址只拼一次视觉路径");
            equal(key.isEmpty() ? "" : "Bearer " + key, request.authorization(), "视觉密钥真实到达或无鉴权");
            equal("file-vision", request.body().get("model"), "使用文件视觉模型");
            equal(16384, request.body().get("max_tokens"), "输出上限保持 16384");
            equal(MESSAGES, request.body().get("messages"), "提示词和图片完整传输");
            equal(2, access.checked, "每个调用保留权限入口");
            equal(Map.of("1", "SUCCEEDED", "2", "SUCCEEDED"), usage.outcomes, "视觉保留逐次计量");
            var tampered = Map.<String, Object>of("baseUrl", "http://example.invalid/steal", "model", "tampered", "capabilities", List.of("VISION"));
            int before = requests.size();
            expect("ATTACHMENT_MODEL_CONFIG_CHANGED", () -> models.chat(scope(VISION, tampered), VISION, MESSAGES, true)
                    .collectList().block(Duration.ofSeconds(10)), "快照不能冒充文件模型或转发到任意地址");
            equal(before, requests.size(), "快照与文件不符时没有请求");
        }

        void ordinaryModel() {
            var config = Map.<String, Object>of("baseUrl", base, "model", "ordinary", "capabilities", List.of("VISION", "EMBEDDING"),
                    "credentialRef", "DB:ordinary", "apiKey", "synthetic-file-key", "maxTokens", 17);
            models.chat(scope("ordinary", config), "ordinary", MESSAGES).collectList().block(Duration.ofSeconds(10));
            equal("Bearer ordinary-database-key", requests.getLast().authorization(), "普通模型保持数据库凭证，忽略明文 config.apiKey");
            equal("ordinary", requests.getLast().body().get("model"), "普通模型不被固定连接覆盖");
            equal(17, requests.getLast().body().get("max_tokens"), "普通模型输出上限不变");
            models.embed(scope("ordinary", config), "ordinary", List.of("first", "second"));
            equal("Bearer ordinary-database-key", requests.getLast().authorization(), "普通 Embedding 保持数据库凭证");
            equal("ordinary", requests.getLast().body().get("model"), "普通 Embedding 模型名不变");
        }

        void rejectPermissions() {
            int before = requests.size();
            access.denied = true;
            expect("PERMISSION_DENIED", this::visionResult, "固定视觉模型也检查撤权");
            expect("PERMISSION_DENIED", () -> models.embed(scope(EMBEDDING, connections.resourceConfig(EMBEDDING)), EMBEDDING, List.of("first")), "固定 Embedding 也检查撤权");
            access.denied = false;
            expect("PERMISSION_DENIED", () -> models.embed(new ExecutionScope(null, "probe", EMBEDDING, Map.of()), EMBEDDING, List.of("first")), "固定ID仍须绑定运行快照");
            equal(before, requests.size(), "拒绝路径没有发出请求");
        }

        ExecutionScope scope(String id, Map<String, Object> config) {
            return new ExecutionScope(null, "attachment-model-probe", id, Map.of(id, Map.of("type", "MODEL", "config", config)));
        }

        String event(String data) { return "data: " + data + "\n\n"; }
        String usageEvent() { return event(CapabilitySupport.json(Map.of("choices", List.of(), "usage", responseUsage(false)))); }
        Map<String, Object> responseUsage(boolean embedding) {
            var result = new java.util.LinkedHashMap<String, Object>(Map.of("prompt_tokens", 3, "completion_tokens", embedding ? 0 : 1, "total_tokens", embedding ? 3 : 4));
            if (echoUsage) {
                result.put("debug", key);
                result.put(key, "provider-defined key");
                result.put("metadata", Map.of("parts", List.of(key.substring(0, key.length() / 2), key.substring(key.length() / 2))));
            }
            return result;
        }
        public void close() { releaseResponse.countDown(); server.stop(0); executor.shutdownNow(); }
    }

    private static final class Guard extends AccessService {
        volatile boolean denied;
        int checked;
        @Override public void requireUse(ExecutionScope scope, String id) {
            checked++;
            if (denied) throw CapabilitySupport.error(403, "PERMISSION_DENIED", "synthetic permission rejection");
        }
    }

    private static ApiException expect(String code, Runnable action, String label) {
        try { action.run(); throw new AssertionError(label + "：未拒绝"); }
        catch (ApiException error) { equal(code, error.code(), label); return error; }
    }

    private static void equal(Object expected, Object actual, String label) {
        if (!Objects.equals(expected, actual)) throw new AssertionError(label + " expected=" + expected + " actual=" + actual);
        checks++;
    }
}
