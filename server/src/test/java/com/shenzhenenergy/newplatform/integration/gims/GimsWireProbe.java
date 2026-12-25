package com.shenzhenenergy.newplatform.integration.gims;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.shenzhenenergy.newplatform.core.ApiException;
import com.shenzhenenergy.newplatform.core.NetworkConfiguration;
import com.shenzhenenergy.newplatform.core.PersistenceConfiguration;
import com.shenzhenenergy.newplatform.integration.gims.agent.model.dto.ExternalApiRequestContext;
import com.shenzhenenergy.newplatform.integration.gims.common.investment.GetAttachmentCollectionRequest;
import com.shenzhenenergy.newplatform.integration.gims.common.investment.PermissionLogicParamStructure;
import com.shenzhenenergy.newplatform.knowledge.InvestmentProjectAuthorizationClient;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.springframework.core.io.buffer.DataBufferUtils;

import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * 实际项目 WebClient 与回环 HTTP 服务验证；不覆盖客户端方法，不连接业务服务。
 */
public final class GimsWireProbe {
    private static final Duration TIMEOUT = Duration.ofSeconds(10);
    private static final ExternalApiRequestContext CONTEXT = ExternalApiRequestContext.empty();
    private static final byte[] CONTENT = "回环原件正文".getBytes(StandardCharsets.UTF_8);
    private static final String ETAG = "\"wire-v1\"";
    private static final ObjectMapper JSON = new PersistenceConfiguration().platformObjectMapper();
    private static final List<String> failures = new ArrayList<>();
    private static int checks;

    public static void main(String[] args) throws Exception {
        try (var upstream = new Upstream()) {
            var client = upstream.client(JSON);
            httpSigning(client, upstream);
            projectCatalog(client, upstream);
            attachments(client, upstream);
            permissions(client, upstream);
            globals(client, upstream);
            downloads(client, upstream);
            for (var request : upstream.requests) check(request.signatureValid(), "实际出站请求符合既有头签名契约");
            if (!failures.isEmpty()) throw new AssertionError(String.join("; ", failures));
            System.out.println("GimsWireProbe: " + checks + " checks passed; requests=" + upstream.requests.size()
                    + "; upstream=LOOPBACK; client=REAL_PLATFORM_WEBCLIENT; credentials=GENERATED_NOT_LOGGED");
        }
    }

    private static void httpSigning(AgentExternalApiClient client, Upstream upstream) throws Exception {
        var transport = HttpClient.newHttpClient();
        for (String path : List.of("/gims/rest/getPermissionLogic", "/gims/rest/getProjectCodeAll",
                "/gims/rest/getOverseasProjectFundsNew", "/gims/rest/getcontractTotalData", "/future/query")) {
            var target = URI.create(upstream.baseUrl() + path + "?code=DEMO-001");
            var request = HttpRequest.newBuilder(target).timeout(TIMEOUT).GET();
            client.httpRequestHeaders(target).forEach(request::header);
            equal(200, transport.send(request.build(), HttpResponse.BodyHandlers.discarding()).statusCode(),
                    "同源业务路径可携带服务端签名访问 " + path);
            equal(path, upstream.last().path(), "签名保留调用方选择的接口路径");
            check(upstream.last().signatureValid(), "更换路径后的实际请求使用有效动态签名");
        }
        for (String target : List.of(upstream.baseUrl().replace("127.0.0.1", "localhost") + "/future/query",
                upstream.baseUrl().replace("http:", "https:") + "/future/query",
                "http://127.0.0.1:1/future/query")) {
            try {
                client.httpRequestHeaders(URI.create(target));
                throw new AssertionError("不同源不应获得签名");
            } catch (ApiException error) {
                equal("HTTP_GIMS_TARGET_INVALID", error.code(), "域名、协议或端口不同仍拒绝签名");
            }
        }
        var canonical = new AgentExternalApiClient(new NetworkConfiguration().platformWebClientBuilder(),
                "https://GIMS.example:443", UUID.randomUUID().toString(), UUID.randomUUID().toString(), JSON);
        check(canonical.httpRequestHeaders(URI.create("https://gims.example/other/query")).containsKey("signature"),
                "默认端口与域名大小写按同源规则归一");
        try {
            canonical.httpRequestHeaders(URI.create("https://sub.gims.example/other/query"));
            throw new AssertionError("子域名不应获得签名");
        } catch (ApiException error) {
            equal("HTTP_GIMS_TARGET_INVALID", error.code(), "子域名仍拒绝签名");
        }
    }

    private static void projectCatalog(AgentExternalApiClient client, Upstream upstream) {
        var catalog = client.getProjectCodeAll(List.of(), 1, TIMEOUT, CONTEXT).block(TIMEOUT);
        check(catalog != null && Long.valueOf(200).equals(catalog.code), "项目目录响应解码");
        var request = upstream.last();
        equal("GET", request.method(), "目录请求方法");
        equal("/gims/rest/getProjectCodeAll", request.path(), "目录请求路径");
        equal("code=&type=1", request.query(), "国外全量目录保留空编码参数");
        equal(0, request.body().length, "目录 GET 无正文");
    }

    private static void attachments(AgentExternalApiClient client, Upstream upstream) throws Exception {
        for (int stage = 0; stage <= 4; stage++) {
            var input = new GetAttachmentCollectionRequest();
            input.code = "OV-A中文+";
            input.type = stage;
            var response = client.getAttachmentCollection(input, TIMEOUT, CONTEXT).block(TIMEOUT);
            check(response != null && Long.valueOf(200).equals(response.code), "附件响应解码阶段 " + stage);
            var wire = upstream.last();
            equal("POST", wire.method(), "附件 POST 阶段 " + stage);
            check(wire.contentType() != null && wire.contentType().startsWith("application/json"), "附件 Content-Type 阶段 " + stage);
            var json = JSON.readTree(wire.body());
            equal(input.code, json.path("code").asText(), "真实正文包含项目编码阶段 " + stage);
            check(json.has("type") && json.path("type").isIntegralNumber()
                    && json.path("type").intValue() == stage, "真实正文包含整数阶段 " + stage);
            check(!json.has("nodeType") && !json.has("containerNode"), "不发送 Jackson2 树的 bean 属性阶段 " + stage);
            check(Arrays.equals(JSON.writeValueAsBytes(input), wire.body()), "发送已序列化的原始 UTF-8 字节阶段 " + stage);
        }
        var omitted = new GetAttachmentCollectionRequest();
        omitted.code = "OV-A";
        client.getAttachmentCollection(omitted, TIMEOUT).block(TIMEOUT);
        var omittedJson = JSON.readTree(upstream.last().body());
        check(omittedJson.has("type") && omittedJson.path("type").isNull(), "缺省阶段显式发送 JSON null");
        equal("OV-A", omittedJson.path("code").asText(), "缺省阶段保留项目编码");

        var excludesNulls = JSON.copy().setSerializationInclusion(JsonInclude.Include.NON_NULL);
        var explicit = new GetAttachmentCollectionRequest();
        explicit.code = "OV-A";
        explicit.type = null;
        upstream.client(excludesNulls).getAttachmentCollection(explicit, TIMEOUT, CONTEXT).block(TIMEOUT);
        var explicitJson = JSON.readTree(upstream.last().body());
        check(explicitJson.has("type") && explicitJson.path("type").isNull(), "NON_NULL 配置下仍显式发送全阶段 null");
        int before = upstream.requests.size();
        try {
            client.getAttachmentCollection(null, TIMEOUT).block(TIMEOUT);
            check(false, "空请求对象应被拒绝");
        } catch (IllegalArgumentException expected) {
            check(true, "空请求对象被拒绝");
        }
        equal(before, upstream.requests.size(), "拒绝空请求时不发 HTTP");
    }

    private static void permissions(AgentExternalApiClient client, Upstream upstream) throws Exception {
        var input = new PermissionLogicParamStructure();
        input.userName = "回环合成人员+";
        var response = client.getPermissionLogic(input, TIMEOUT).block(TIMEOUT);
        equal(List.of("OV-A"), response.result, "权限 result 字符串转换为编码集合");
        var wire = upstream.last();
        equal("/gims/rest/getPermissionLogic", wire.path(), "权限请求路径");
        var body = JSON.readTree(wire.body());
        equal("0", body.path("enumItem").asText(), "权限正文默认国外枚举");
        equal(input.userName, body.path("userName").asText(), "权限正文包含真实字段而非树属性");
        check(Arrays.equals(JSON.writeValueAsBytes(input), wire.body()), "权限正文与 Jackson2 序列化字节完全一致");
        input.enumItem = "1";
        client.getPermissionLogic(input, TIMEOUT).block(TIMEOUT);
        equal("1", JSON.readTree(upstream.last().body()).path("enumItem").asText(), "权限显式枚举不被默认覆盖");
        var scheduled = new InvestmentProjectAuthorizationClient(client, null, "0", "1");
        check(scheduled.listForScheduledInvestment().allows("OV-A"), "固定计划沿用实际 GIMS 授权适配器");
        var scheduledBody = JSON.readTree(upstream.last().body());
        equal("v_liyu", scheduledBody.path("userName").asText(), "计划查询发送指定 GIMS 用户名");
        equal("0", scheduledBody.path("enumItem").asText(), "计划查询沿用境外项目权限枚举");
    }

    private static void globals(AgentExternalApiClient client, Upstream upstream) {
        for (String category : List.of("POLICY_DOCUMENT", "ANALYSIS_MATERIAL", "INSTITUTIONAL_DOCUMENT")) {
            equal(List.of(), client.getLoadDocData(category, TIMEOUT, CONTEXT).block(TIMEOUT), "全局数组响应 " + category);
            var wire = upstream.last();
            equal("GET", wire.method(), "全局目录 GET " + category);
            equal("type=" + category, wire.query(), "全局类别查询参数 " + category);
            equal(0, wire.body().length, "全局目录无正文 " + category);
        }
    }

    private static void downloads(AgentExternalApiClient client, Upstream upstream) throws Exception {
        var buffer = DataBufferUtils.join(client.downloadAttachment("/upload/项目.pdf", TIMEOUT, CONTEXT)).block(TIMEOUT);
        try {
            byte[] bytes = new byte[buffer.readableByteCount()];
            buffer.read(bytes);
            check(Arrays.equals(CONTENT, bytes), "项目下载读取原始字节");
        } finally {
            DataBufferUtils.release(buffer);
        }
        equal("/gims/upload/%E9%A1%B9%E7%9B%AE.pdf", upstream.last().path(), "项目中文路径编码");
        String query = "fileName=%E5%8E%9F+%E5%90%8D.pdf&version=a%2Bb";
        String url = upstream.baseUrl() + "/gims/upload/%E5%85%A8%E5%B1%80.pdf?" + query;
        Path target = Files.createTempFile("gims-wire-probe-", ".tmp");
        try {
            var fresh = client.downloadKnowledgeDocumentToFile(url, null, target, TIMEOUT, CONTEXT).block(TIMEOUT);
            check(!fresh.notModified(), "全局首次下载为 200");
            equal(ETAG, fresh.etag(), "200 保存 ETag");
            check(Arrays.equals(CONTENT, Files.readAllBytes(target)), "全局 200 正文原字节");
            equal(query, upstream.last().query(), "全局完整原 URL 保留查询编码及参数顺序");
            var cached = client.downloadKnowledgeDocumentToFile(url, fresh.etag(), target, TIMEOUT, CONTEXT).block(TIMEOUT);
            check(cached.notModified(), "带有效条件头获取 304");
            equal(ETAG, upstream.last().ifNoneMatch(), "If-None-Match 原样发送");
            equal(ETAG, cached.etag(), "304 无响应 ETag 时沿用请求值");
            check(Arrays.equals(CONTENT, Files.readAllBytes(target)), "304 不修改原目标正文");
            var changed = client.downloadKnowledgeDocumentToFile(url + "&fresh=1", fresh.etag(), target, TIMEOUT, CONTEXT).block(TIMEOUT);
            check(!changed.notModified() && changed.etag() == null, "200 缺验证值时不保留旧 ETag");
        } finally {
            Files.deleteIfExists(target);
        }
    }

    private static void check(boolean value, String label) {
        checks++;
        if (!value) failures.add(label);
    }

    private static void equal(Object expected, Object actual, String label) {
        check(Objects.equals(expected, actual), label);
    }

    private record Request(String method, String path, String query, byte[] body, String contentType,
                           String ifNoneMatch, boolean signatureValid) {
    }

    private static final class Upstream implements AutoCloseable {
        final List<Request> requests = new CopyOnWriteArrayList<>();
        // 回环测试运行时生成合成凭证；不读取配置，不输出头值或签名。
        private final String access = UUID.randomUUID().toString();
        private final String secret = UUID.randomUUID().toString();
        private final HttpServer server;

        Upstream() throws Exception {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/", this::respond);
            server.start();
        }

        String baseUrl() {
            return "http://127.0.0.1:" + server.getAddress().getPort();
        }

        Request last() {
            return requests.getLast();
        }

        AgentExternalApiClient client(ObjectMapper mapper) {
            return new AgentExternalApiClient(new NetworkConfiguration().platformWebClientBuilder(), baseUrl(), access, secret, mapper);
        }

        private void respond(HttpExchange exchange) throws java.io.IOException {
            var headers = exchange.getRequestHeaders();
            String timestamp = headers.getFirst("timestamp");
            boolean valid;
            try {
                String expected = HexFormat.of().formatHex(MessageDigest.getInstance("MD5")
                        .digest((access + secret + timestamp).getBytes(StandardCharsets.UTF_8)));
                valid = access.equals(headers.getFirst("ak")) && expected.equals(headers.getFirst("signature"))
                        && timestamp != null && Math.abs(System.currentTimeMillis() - Long.parseLong(timestamp)) < 30000;
            } catch (Exception error) {
                valid = false;
            }
            String path = exchange.getRequestURI().getRawPath();
            String query = exchange.getRequestURI().getRawQuery();
            String conditional = headers.getFirst("If-None-Match");
            requests.add(new Request(exchange.getRequestMethod(), path, query, exchange.getRequestBody().readAllBytes(),
                    headers.getFirst("Content-Type"), conditional, valid));
            byte[] body;
            if (path.startsWith("/gims/upload/")) {
                if (ETAG.equals(conditional) && (query == null || !query.contains("fresh=1"))) {
                    exchange.sendResponseHeaders(304, -1);
                    exchange.close();
                    return;
                }
                if (query == null || !query.contains("fresh=1")) exchange.getResponseHeaders().add("ETag", ETAG);
                body = CONTENT;
                exchange.getResponseHeaders().add("Content-Type", "application/octet-stream");
            } else {
                String json = switch (path) {
                    case "/gims/rest/getPermissionLogic" ->
                            "{\"code\":200,\"msg\":\"ok\",\"result\":\"[\\\"OV-A\\\"]\"}";
                    case "/gims/rest/getProjectCodeAll", "/gims/rest/getAttachmentCollection" ->
                            "{\"code\":200,\"list\":[]}";
                    case "/gims/rest/getLoadDocData" -> "[]";
                    default -> "{}";
                };
                body = json.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "application/json");
            }
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        }

        @Override
        public void close() {
            server.stop(0);
        }
    }
}
