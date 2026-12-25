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

/** 合成回环 HTTP 验证真实 ModelService、HTTP 客户端与 SSE 消费，不访问外部模型。 */
public class ModelServiceSseProbe {
    private static int checks;
    private static final List<Map<String, Object>> MESSAGES = List.of(Map.of("role", "system", "content", "synthetic system"),
            Map.of("role", "user", "content", List.of(Map.of("type", "text", "text", "synthetic drawing task"),
                    Map.of("type", "image_url", "image_url", Map.of("url", "data:image/png;base64,c3ludGhldGlj")))));

    public static void main(String[] args) throws Exception {
        malformedMetalFrameUsesCompleteRequestOnce();
        standardMultilineKeepsUsage();
        normalChatRemainsStrict();
        invalidFinishNeverFallsBack();
        fallbackStillRequiresStop();
        failedStrictStreamKeepsKnownUsage();
        failedCompleteResponseKeepsKnownUsage();
        normalChatKeepsExistingFailureUsageContract();
        System.out.println("MODEL_SERVICE_SSE_PASSED checks=" + checks);
    }

    private static void malformedMetalFrameUsesCompleteRequestOnce() throws Exception {
        try (Fixture fixture = new Fixture("bad-json")) {
            var output = fixture.models.chat(fixture.scope, "model", MESSAGES, true).collectList().block(Duration.ofSeconds(5));
            equal(List.of("complete report"), output, "坏帧前的部分内容不能混入完整报告");
            equal(2, fixture.requests.size(), "同一输入只补发一次完整请求");
            Map<String, Object> first = fixture.requests.get(0), second = fixture.requests.get(1);
            equal(true, first.get("stream"), "先走流式协议");
            equal(false, second.get("stream"), "补发完整 JSON 请求");
            equal(false, second.containsKey("stream_options"), "非流式请求不携带流式选项");
            equal(Map.of("thinking", true), first.get("chat_template_kwargs"), "视觉生成请求默认开启深度思考");
            for (String field : List.of("model", "messages", "max_tokens", "temperature", "chat_template_kwargs"))
                equal(first.get(field), second.get(field), "同一模型、提示词、图像与生成配置：" + field);
            equal(Map.of("1", "FAILED", "2", "SUCCEEDED"), fixture.usage.outcomes, "两个真实请求分别结算");
            equal(4, fixture.usage.lastUsage.get("total_tokens"), "完整响应保留 usage");
        }
    }

    private static void standardMultilineKeepsUsage() throws Exception {
        try (Fixture fixture = new Fixture("multiline")) {
            equal(List.of("firstsecond"), fixture.models.chat(fixture.scope, "model", MESSAGES, true)
                    .collectList().block(Duration.ofSeconds(5)), "标准多行事件与心跳正确读取");
            equal(1, fixture.requests.size(), "合法流不补发请求");
            equal(Map.of("1", "SUCCEEDED"), fixture.usage.outcomes, "合法流只结算一次");
            equal(4, fixture.usage.lastUsage.get("total_tokens"), "独立 usage 事件保留");
        }
    }

    private static void normalChatRemainsStrict() throws Exception {
        try (Fixture fixture = new Fixture("bad-json")) {
            expect("MODEL_OUTPUT_INVALID", () -> fixture.models.chat(fixture.scope, "model", MESSAGES)
                    .collectList().block(Duration.ofSeconds(5)), "普通聊天拒绝坏 JSON");
            equal(1, fixture.requests.size(), "普通聊天不转成完整请求");
            equal(Map.of("1", "FAILED"), fixture.usage.outcomes, "普通聊天失败保留");
        }
    }

    private static void invalidFinishNeverFallsBack() throws Exception {
        for (String mode : List.of("length", "missing-stop", "early-eof", "error-event")) {
            try (Fixture fixture = new Fixture(mode)) {
                expect("error-event".equals(mode) ? "DOWNSTREAM_UNAVAILABLE" : "MODEL_OUTPUT_INVALID",
                        () -> fixture.models.chat(fixture.scope, "model", MESSAGES, true)
                                .collectList().block(Duration.ofSeconds(5)), "保持结束与业务错误拒绝：" + mode);
                equal(1, fixture.requests.size(), "结束或业务错误不补发：" + mode);
                equal(Map.of("1", "FAILED"), fixture.usage.outcomes, "错误单独结算：" + mode);
            }
        }
    }

    private static void fallbackStillRequiresStop() throws Exception {
        try (Fixture fixture = new Fixture("bad-json")) {
            fixture.completeFinish = "length";
            expect("MODEL_OUTPUT_INVALID", () -> fixture.models.chat(fixture.scope, "model", MESSAGES, true)
                    .collectList().block(Duration.ofSeconds(5)), "完整响应截断仍拒绝");
            equal(2, fixture.requests.size(), "完整响应失败不再循环重试");
            equal(Map.of("1", "FAILED", "2", "FAILED"), fixture.usage.outcomes, "完整响应失败也单独结算");
        }
    }

    private static void failedStrictStreamKeepsKnownUsage() throws Exception {
        try (Fixture fixture = new Fixture("bad-json-with-usage")) {
            equal(List.of("complete report"), fixture.models.chat(fixture.scope, "model", MESSAGES, true)
                    .collectList().block(Duration.ofSeconds(5)), "已收用量的坏帧仍只补发一次");
            equal(Map.of("prompt_tokens", 3, "completion_tokens", 1, "total_tokens", 4),
                    fixture.usage.recordedUsage.get("1"), "流式失败保留已收到的用量");
            equal(Map.of("1", "FAILED", "2", "SUCCEEDED"), fixture.usage.outcomes, "流式与补发请求分别保留结果");
            equal(1, fixture.usage.settledFailures.get(), "流式已知用量通过 settle 记失败");
        }
    }

    private static void failedCompleteResponseKeepsKnownUsage() throws Exception {
        for (String invalid : List.of("finish", "content")) {
            try (Fixture fixture = new Fixture("bad-json")) {
                if (invalid.equals("finish")) fixture.completeFinish = "length";
                else fixture.completeContent = "";
                expect("MODEL_OUTPUT_INVALID", () -> fixture.models.chat(fixture.scope, "model", MESSAGES, true)
                        .collectList().block(Duration.ofSeconds(5)), "完整响应校验失败仍拒绝：" + invalid);
                equal(Map.of("prompt_tokens", 3, "completion_tokens", 1, "total_tokens", 4),
                        fixture.usage.recordedUsage.get("2"), "完整响应校验失败保留用量：" + invalid);
                equal(Map.of(), fixture.usage.recordedUsage.get("1"), "未收到用量的流保留未知路径");
                equal(Map.of("1", "FAILED", "2", "FAILED"), fixture.usage.outcomes, "两次失败分别结算");
                equal(1, fixture.usage.settledFailures.get(), "完整响应已知用量通过 settle 记失败");
            }
        }
    }

    private static void normalChatKeepsExistingFailureUsageContract() throws Exception {
        try (Fixture fixture = new Fixture("bad-json-with-usage")) {
            expect("MODEL_OUTPUT_INVALID", () -> fixture.models.chat(fixture.scope, "model", MESSAGES)
                    .collectList().block(Duration.ofSeconds(5)), "普通聊天坏帧继续失败");
            equal(Map.of(), fixture.usage.recordedUsage.get("1"), "普通聊天保持原失败用量路径");
            equal(0, fixture.usage.settledFailures.get(), "普通聊天不进入完整报告结算分支");
        }
    }

    private static void expect(String code, Runnable call, String label) {
        try { call.run(); throw new AssertionError(label + "：没有拒绝"); }
        catch (ApiException error) { equal(code, error.code(), label); }
    }

    private static void equal(Object expected, Object actual, String label) {
        if (!Objects.equals(expected, actual)) throw new AssertionError(label + " expected=" + expected + " actual=" + actual);
        checks++;
    }

    private static final class Fixture implements AutoCloseable {
        final HttpServer server;
        final java.util.concurrent.ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
        final List<Map<String, Object>> requests = new CopyOnWriteArrayList<>();
        final UsageService usage = new UsageService();
        final ModelService models;
        final ExecutionScope scope;
        volatile String completeFinish = "stop";
        volatile String completeContent = "complete report";

        Fixture(String mode) throws Exception {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.setExecutor(executor);
            server.createContext("/v1/chat/completions", exchange -> {
                try (exchange) {
                    Map<String, Object> request = CapabilitySupport.JSON.readValue(exchange.getRequestBody(), Map.class);
                    requests.add(request);
                    boolean stream = Boolean.TRUE.equals(request.get("stream"));
                    String response;
                    if (!stream) {
                        response = CapabilitySupport.json(Map.of("choices", List.of(Map.of("index", 0,
                                "message", Map.of("role", "assistant", "content", completeContent), "finish_reason", completeFinish)),
                                "usage", Map.of("prompt_tokens", 3, "completion_tokens", 1, "total_tokens", 4)));
                    } else if (mode.startsWith("bad-json")) {
                        // 对应真实供应方单帧中的未转义控制字符，不能通过改写工程正文修复。
                        response = event("{\"choices\":[{\"delta\":{\"content\":\"discarded partial\"},\"finish_reason\":null}]}")
                                + (mode.equals("bad-json-with-usage") ? event("{\"choices\":[],\"usage\":{\"prompt_tokens\":3,\"completion_tokens\":1,\"total_tokens\":4}}") : "")
                                + event("{\"choices\":[{\"delta\":{\"content\":\"" + '\t' + "\"},\"finish_reason\":null}]}");
                    } else if ("multiline".equals(mode)) {
                        response = ": heartbeat\r\nevent: completion\r\ndata: {\"choices\": [\r\n"
                                + "data: {\"delta\": {\"content\": \"first\"}, \"finish_reason\": null}]}\r\n\r\n"
                                + event("{\"choices\":[{\"delta\":{\"content\":\"second\"},\"finish_reason\":\"stop\"}]}")
                                + event("{\"choices\":[],\"usage\":{\"prompt_tokens\":3,\"completion_tokens\":1,\"total_tokens\":4}}") + event("[DONE]");
                    } else if ("error-event".equals(mode)) {
                        response = event("{\"error\":{\"type\":\"synthetic\"}}");
                    } else {
                        String finish = "length".equals(mode) ? "\"length\"" : "null";
                        response = event("{\"choices\":[{\"delta\":{\"content\":\"partial\"},\"finish_reason\":" + finish + "}]}")
                                + ("early-eof".equals(mode) ? "" : event("[DONE]"));
                    }
                    byte[] bytes = response.getBytes(StandardCharsets.UTF_8);
                    exchange.getResponseHeaders().set("Content-Type", stream ? "text/event-stream" : "application/json");
                    exchange.sendResponseHeaders(200, bytes.length);
                    exchange.getResponseBody().write(bytes);
                }
            });
            server.start();
            models = new ModelService(new AccessService(), new SecretService(), new CapabilityHttpClient(new SecretService()), usage, null);
            scope = new ExecutionScope(null, "synthetic-model-sse", "model", Map.of("model", Map.of("type", "MODEL",
                    "config", Map.of("model", "synthetic", "baseUrl", "http://127.0.0.1:" + server.getAddress().getPort() + "/v1",
                            "credentialRef", "DB:fixture", "capabilities", List.of("CHAT", "VISION"),
                            "maxTokens", 16384, "temperature", 0, "timeoutSeconds", 5))));
        }

        private String event(String payload) { return "data: " + payload + "\n\n"; }
        public void close() { server.stop(0); executor.shutdownNow(); }
    }
}
