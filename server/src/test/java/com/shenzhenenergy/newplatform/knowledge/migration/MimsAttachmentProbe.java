package com.shenzhenenergy.newplatform.knowledge.migration;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.shenzhenenergy.newplatform.core.ApiException;
import com.shenzhenenergy.newplatform.integration.gims.common.context.CallerContext;
import com.shenzhenenergy.newplatform.integration.mims.MimsAttachmentClient;
import com.shenzhenenergy.newplatform.integration.mims.MimsAttachmentProtocol;
import com.shenzhenenergy.newplatform.integration.mims.MimsAttachmentProtocol.Attachment;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.springframework.core.io.buffer.DefaultDataBufferFactory;
import org.springframework.http.HttpStatus;
import org.springframework.web.reactive.function.client.ClientResponse;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.function.Function;

/**
 * 独立 main 探针：仅访问自身随机回环端口，不连接数据库、源系统或模型。
 */
public class MimsAttachmentProbe {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final CallerContext CONTEXT = new CallerContext("tenant-fixture", "user-fixture",
            "trace-fixture", "request-fixture", "run-fixture");
    private static final LocalDateTime INITIAL = LocalDateTime.parse(MimsAttachmentProtocol.INITIAL_DATE,
            MimsAttachmentProtocol.DATE_FORMAT);
    private static int checks;

    public static void main(String[] args) throws Exception {
        paginationAndLazyDownload();
        allDwgWatermarkAndFailure();
        sampleLimitAndInvalidDate();
        repeatedPageAndInvalidLists();
        downloads();
        actualDownloadLimit();
        timeout();
        System.out.println("MIMS_ATTACHMENT_PROBE_PASSED checks=" + checks);
    }

    private static void paginationAndLazyDownload() throws Exception {
        try (Fixture fixture = new Fixture()) {
            fixture.pages = Map.of(1, page(attachment("dwg-1", "图纸.DWG", "", "2026-11-20 09:00:00"),
                            attachment("dwg-2", "图纸", ".DWG", "2026-11-20 09:00:00")),
                    2, page(attachment("000000000000000000001/含 %?#", "管道图.pdf", "pdf", "2026-11-20 10:00:00")));
            RecordingSink sink = new RecordingSink();
            var result = new MimsAttachmentCollector(fixture.client()).scan(null, sink);
            equal(true, result.complete(), "有效空页才标记完整扫描");
            equal("2026-11-20 10:00:00", result.maximumCreatedTime(), "完整批次返回最大源创建时间");
            equal(List.of(1, 2, 3), fixture.pagesRequested, "整页 DWG 和短页均继续到有效空页");
            equal(2, sink.skips.size(), "DWG 单独统计");
            equal(1, sink.sources.size(), "普通原件登记");
            equal(0, fixture.downloadCount, "扫描不下载原件");
            equal(List.of("MIMS||金属监督"), sink.targets, "MIMS 目标独立登记");
            equal(List.of(), sink.failures, "正常扫描无失败");
            AttachmentSource source = sink.sources.getFirst();
            equal("000000000000000000001/含 %?#", source.externalId(), "字符串 ID 原样保留");
            equal("2026-11-20 10:00:00", source.updatedAt(), "源创建时间保留本地语义");
            equal("MIMS", source.kind(), "来源种类");
            check(source.sourcePath().endsWith("000000000000000000001%2F%E5%90%AB%20%25%3F%23"), "来源路径编码为单段");
            for (JsonNode request : fixture.listBodies) {
                equal("1970-01-01 00:00:00", request.path("date").asText(), "全轮固定历史下界");
                equal(20, request.path("size").asInt(), "默认每页 20");
                equal(3, request.size(), "清单正文只有 page/size/date");
            }
            fixture.bytes = "%PDF-1.7 fixture".getBytes(StandardCharsets.UTF_8);
            MigrationDownload downloaded = sink.fetches.getFirst().apply(null);
            check(Arrays.equals(fixture.bytes, downloaded.bytes()), "延迟回调返回原件字节");
            equal(1, fixture.downloadCount, "需要取件时才下载一次");
            check(fixture.downloadPaths.getFirst().endsWith("000000000000000000001%2F%E5%90%AB%20%25%3F%23"),
                    "下载请求保持单个编码路径段且无二次编码");
            equal(null, fixture.requestHeaders.get("Authorization"), "不发送认证头");
            equal(null, fixture.requestHeaders.get("signature"), "不复用 GIMS 签名");
            check(fixture.requestHeaders.get("X-Trace-Id") != null, "迁移清单和下载包含链路头");
        }
    }

    private static void allDwgWatermarkAndFailure() throws Exception {
        try (Fixture fixture = new Fixture()) {
            fixture.pages = Map.of(1, page(attachment("dwg", "only.dwg", "dwg", "2026-11-21 10:00:00")));
            RecordingSink sink = new RecordingSink();
            var allDwg = new MimsAttachmentCollector(fixture.client()).scan(null, sink);
            equal(true, allDwg.complete(), "全 DWG 批次到合法空页仍完成");
            equal("2026-11-21 10:00:00", allDwg.maximumCreatedTime(), "DWG 推进本轮观察到的最大创建时间");
            equal(0, fixture.downloadCount, "全 DWG 不触发任何下载");
            fixture.pages = Map.of(1, page(attachment("dwg", "only.dwg", "dwg", "2026-11-21 10:00:00")),
                    2, "{\"code\":\"500\",\"data\":[]}");
            var failed = new MimsAttachmentCollector(fixture.client()).scan(null, new RecordingSink());
            equal(false, failed.complete(), "后续页失败不能提交游标");
            equal("2026-11-21 10:00:00", failed.maximumCreatedTime(), "失败保留已观察最大时间供诊断");
            fixture.pages = Map.of();
            var empty = new MimsAttachmentCollector(fixture.client()).scan(null, new RecordingSink());
            equal(true, empty.complete(), "首个合法空页表示完整零件扫描");
            equal(null, empty.maximumCreatedTime(), "零件扫描不伪造创建时间");
        }
    }

    private static void sampleLimitAndInvalidDate() throws Exception {
        try (Fixture fixture = new Fixture()) {
            fixture.pages = Map.of(1, page(attachment("one", "one.txt", "txt", "2026-11-20 10:00:00"),
                    attachment("two", "two.txt", "txt", "2026-11-20 10:00:00")));
            RecordingSink sink = new RecordingSink();
            sink.limit = 1;
            var limited = new MimsAttachmentCollector(fixture.client()).scan("2026-11-01 12:30:00", sink);
            equal(false, limited.complete(), "样本上限不报告完整扫描");
            equal(1, sink.sources.size(), "样本只登记限定件数");
            equal(List.of(1), fixture.pagesRequested, "样本满后不再翻页");
            equal("2026-11-01 12:30:00", fixture.listBodies.getFirst().path("date").asText(), "显式起点原样发送");
            equal(0, fixture.downloadCount, "样本发现也不下载");
            RecordingSink invalid = new RecordingSink();
            equal(false, new MimsAttachmentCollector(fixture.client()).scan("2026-02-30 00:00:00", invalid).complete(),
                    "非法起点不报告完整扫描");
            equal(1, invalid.failures.size(), "非法起点报告失败");
            equal(1, fixture.pagesRequested.size(), "非法起点不发送请求");
            RecordingSink full = new RecordingSink();
            full.limit = 0;
            new MimsAttachmentCollector(fixture.client()).scan("", full);
            equal(1, fixture.pagesRequested.size(), "已满样本不请求清单");
        }
    }

    private static void repeatedPageAndInvalidLists() throws Exception {
        try (Fixture fixture = new Fixture()) {
            String repeated = page(attachment("same", "same.txt", "txt", "2026-11-20 10:00:00"));
            fixture.pages = Map.of(1, repeated, 2, repeated);
            RecordingSink sink = new RecordingSink();
            equal(false, new MimsAttachmentCollector(fixture.client()).scan(null, sink).complete(),
                    "重复页不报告完整扫描");
            equal(1, sink.sources.size(), "重复整页不重复登记");
            equal(1, sink.failures.size(), "重复整页报告失败");
            equal(List.of(1, 2), fixture.pagesRequested, "重复整页终止，防止永远翻页");
            for (String invalid : List.of("", "<html>failure</html>", "null", "{}",
                    "{\"code\":\"500\",\"data\":[]}", "{\"code\":\"200\",\"data\":null}",
                    "{\"code\":\"200\",\"data\":[null]}",
                    page(attachment("", "name.txt", "txt", "2026-11-20 10:00:00")),
                    page(attachment("id", "name.txt", "txt", "2026-02-30 10:00:00")))) {
                fixture.pages = Map.of(1, invalid);
                expect("DOWNSTREAM_UNAVAILABLE", () -> fixture.client().list(1, INITIAL, CONTEXT).block(),
                        "无效清单不能降级为空页");
            }
            fixture.pages = Map.of(1, "{\"code\":200,\"unused\":true,\"data\":[]}");
            equal(List.of(), fixture.client().list(1, INITIAL, CONTEXT).block(), "业务码数值兼容，未知字段不影响合法空页");
            fixture.status = 503;
            expect("DOWNSTREAM_UNAVAILABLE", () -> fixture.client().list(1, INITIAL, CONTEXT).block(), "HTTP 失败可见");
            fixture.status = 200;
            fixture.pages = Map.of(1, "{\"code\":\"500\",\"data\":[]}");
            RecordingSink failed = new RecordingSink();
            new MimsAttachmentCollector(fixture.client()).scan(null, failed);
            equal(1, failed.failures.size(), "采集器将列表失败交给 sink");
            equal(List.of(), failed.sources, "业务失败不登记原件");
            fixture.pages = Map.of(1, page(attachment("id", "ok.txt", "txt", "2026-11-20 10:00:00")));
            fixture.client().list(1, INITIAL, CONTEXT).block();
            equal("trace-fixture", fixture.requestHeaders.get("X-Trace-Id"), "保留调用链 trace");
            equal("tenant-fixture", fixture.requestHeaders.get("X-Tenant-Id"), "保留可信租户头");
            equal("user-fixture", fixture.requestHeaders.get("X-User-Id"), "保留可信用户头");
        }
    }

    private static void downloads() throws Exception {
        try (Fixture fixture = new Fixture()) {
            MimsAttachmentClient client = fixture.client();
            Attachment pdf = attachment("id", "原件.pdf", "pdf", "2026-11-20 10:00:00");
            Attachment txt = attachment("id", "原件.txt", "txt", "2026-11-20 10:00:00");
            fixture.bytes = "%PDF-1.7 fixture".getBytes(StandardCharsets.UTF_8);
            fixture.etag = "\"v1\"";
            var first = client.download(pdf, null, CONTEXT).block();
            equal("\"v1\"", first.etag(), "下载保留 ETag");
            equal(false, first.notModified(), "200 有原件");
            fixture.status = 304;
            fixture.etag = null;
            var same = client.download(pdf, "\"v1\"", CONTEXT).block();
            equal(true, same.notModified(), "有条件头才允许 304");
            equal("\"v1\"", same.etag(), "304 不带 ETag 时复用请求值");
            equal(null, same.bytes(), "304 不返回原件正文");
            equal("\"v1\"", fixture.requestHeaders.get("If-None-Match"), "真实发送条件头");
            expect("DOWNSTREAM_UNAVAILABLE", () -> client.download(pdf, null, CONTEXT).block(), "无条件 304 必须失败");
            fixture.status = 200;
            equal(null, client.download(pdf, "\"old\"", CONTEXT).block().etag(), "200 未带 ETag 时清空旧值");
            for (int status : List.of(204, 206, 302, 404, 500)) {
                fixture.status = status;
                expect("DOWNSTREAM_UNAVAILABLE", () -> client.download(pdf, null, CONTEXT).block(),
                        "非 200/合法 304 不当原件：" + status);
            }
            for (var failure : Map.of(400, "VALIDATION_FAILED", 401, "PERMISSION_DENIED",
                    403, "PERMISSION_DENIED", 408, "TIMEOUT", 429, "RATE_LIMITED").entrySet()) {
                fixture.status = failure.getKey();
                expect(failure.getValue(), () -> client.download(pdf, null, CONTEXT).block(), "保留上游 HTTP 失败类型");
            }
            fixture.status = 200;
            for (byte[] invalid : List.of(new byte[0], "not a pdf".getBytes(StandardCharsets.UTF_8),
                    "\uFEFF  <!doctype html><html>proxy failure</html>".getBytes(StandardCharsets.UTF_8))) {
                fixture.bytes = invalid;
                expect("DOWNSTREAM_UNAVAILABLE", () -> client.download(pdf, null, CONTEXT).block(), "空件/坏 PDF/伪装 HTML 拒绝");
            }
            fixture.bytes = "{\"code\":500,\"msg\":\"upstream failure\"}".getBytes(StandardCharsets.UTF_8);
            expect("DOWNSTREAM_UNAVAILABLE", () -> client.download(txt, null, CONTEXT).block(), "octet-stream 错误信封拒绝");
            fixture.type = "application/json";
            expect("DOWNSTREAM_UNAVAILABLE", () -> client.download(txt, null, CONTEXT).block(), "MIME 与原件不符拒绝");
            Attachment json = attachment("json", "原件.json", "application/json", "2026-11-20 10:00:00");
            check(Arrays.equals(fixture.bytes, client.download(json, null, CONTEXT).block().bytes()), "真实 JSON 原件按原类型保留");
            fixture.type = "text/html";
            fixture.bytes = "<!doctype html><html>原件</html>".getBytes(StandardCharsets.UTF_8);
            Attachment html = attachment("html", "原件.html", "text/html", "2026-11-20 10:00:00");
            check(Arrays.equals(fixture.bytes, client.download(html, null, CONTEXT).block().bytes()), "真实 HTML 原件按原类型保留");
            fixture.type = "application/octet-stream";
            fixture.length = 100L * 1024 * 1024 + 1;
            expect("PAYLOAD_TOO_LARGE", () -> client.download(txt, null, CONTEXT).block(), "超过 100 MiB 声明大小拒绝");
        }
    }

    private static void actualDownloadLimit() {
        byte[] block = new byte[1024 * 1024];
        // 复用同一块合成字节，汇合前即按实际累计大小拒绝，不需要分配 101 MiB 的测试数据。
        WebClient.Builder builder = WebClient.builder().exchangeFunction(request -> Mono.just(
                ClientResponse.create(HttpStatus.OK).body(Flux.range(0, 101)
                        .map(index -> DefaultDataBufferFactory.sharedInstance.wrap(block))).build()));
        MimsAttachmentClient client = new MimsAttachmentClient(builder, JSON, "http://127.0.0.1:1", 20,
                Duration.ofSeconds(3), Duration.ofSeconds(3));
        expect("PAYLOAD_TOO_LARGE", () -> client.download(attachment("limit", "limit.txt", "txt",
                "2026-11-20 10:00:00"), null, CONTEXT).block(), "无 Content-Length 时仍按实际正文限制 100 MiB");
    }

    private static void timeout() throws Exception {
        try (Fixture fixture = new Fixture()) {
            fixture.delayMillis = 200;
            MimsAttachmentClient client = new MimsAttachmentClient(WebClient.builder(), JSON, fixture.url(),
                    20, Duration.ofMillis(25), Duration.ofMillis(25));
            expect("TIMEOUT", () -> client.list(1, INITIAL, CONTEXT).block(), "清单有总超时");
            expect("TIMEOUT", () -> client.download(attachment("id", "file.txt", "txt", "2026-11-20 10:00:00"),
                    null, CONTEXT).block(), "下载有总超时");
        }
    }

    private static Attachment attachment(String id, String name, String type, String date) {
        return new Attachment(id, name, type, "", "", "", date);
    }

    private static String page(Attachment... items) throws Exception {
        return JSON.writeValueAsString(Map.of("code", "200", "data", List.of(items)));
    }

    private static void expect(String code, Runnable call, String label) {
        try {
            call.run();
            throw new AssertionError(label + "：未拒绝");
        } catch (ApiException error) {
            if (!Objects.equals(code, error.code())) {
                throw new AssertionError(label + " expected=" + code + " actual=" + error.code(), error);
            }
            equal(code, error.code(), label);
        }
    }

    private static void equal(Object expected, Object actual, String label) {
        check(Objects.equals(expected, actual), label + " expected=" + expected + " actual=" + actual);
    }

    private static void check(boolean passed, String label) {
        if (!passed) throw new AssertionError(label);
        checks++;
    }

    private static final class RecordingSink implements MigrationSink {
        final List<AttachmentSource> sources = new ArrayList<>();
        final List<Function<String, MigrationDownload>> fetches = new ArrayList<>();
        final List<String> skips = new ArrayList<>();
        final List<String> failures = new ArrayList<>();
        final List<String> targets = new ArrayList<>();
        int limit = Integer.MAX_VALUE;

        public void target(String kind, String projectId, String projectName) {
            targets.add(kind + "|" + projectId + "|" + projectName);
        }

        public void accept(AttachmentSource source, Function<String, MigrationDownload> fetch) {
            sources.add(source);
            fetches.add(fetch);
        }

        public void withdraw(AttachmentSource source) {
            throw new AssertionError("MIMS 扫描不能撤回既有来源");
        }

        public void skipped(String kind, String scope, String name, String reason) {
            skips.add(scope);
        }

        public void failure(String kind, String scope, String message) {
            failures.add(scope + ":" + message);
        }

        public boolean full(String kind) {
            return sources.size() >= limit;
        }
    }

    private static final class Fixture implements AutoCloseable {
        final List<Integer> pagesRequested = new CopyOnWriteArrayList<>();
        final List<JsonNode> listBodies = new CopyOnWriteArrayList<>();
        final List<String> downloadPaths = new CopyOnWriteArrayList<>();
        private final HttpServer server;
        private final java.util.concurrent.ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
        volatile Map<Integer, String> pages = Map.of();
        volatile Map<String, String> requestHeaders = Map.of();
        volatile int downloadCount;
        volatile int status = 200;
        volatile String type = "application/octet-stream";
        volatile byte[] bytes = "fixture".getBytes(StandardCharsets.UTF_8);
        volatile String etag;
        volatile long length;
        volatile long delayMillis;

        Fixture() throws IOException {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.setExecutor(executor);
            server.createContext("/mims/rest/open/attachments/", this::handle);
            server.start();
        }

        String url() {
            return "http://127.0.0.1:" + server.getAddress().getPort();
        }

        MimsAttachmentClient client() {
            return new MimsAttachmentClient(WebClient.builder(), JSON, url(), 20,
                    Duration.ofSeconds(3), Duration.ofSeconds(3));
        }

        void handle(HttpExchange exchange) throws IOException {
            try (exchange) {
                Map<String, String> headers = new java.util.TreeMap<>(String.CASE_INSENSITIVE_ORDER);
                exchange.getRequestHeaders().forEach((name, value) -> headers.put(name, value.getFirst()));
                requestHeaders = headers;
                if (delayMillis > 0) {
                    try {
                        Thread.sleep(delayMillis);
                    } catch (InterruptedException error) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                }
                byte[] body;
                String responseType;
                if (exchange.getRequestURI().getPath().endsWith("/list")) {
                    if (!"POST".equals(exchange.getRequestMethod())) throw new AssertionError("清单必须 POST");
                    JsonNode request = JSON.readTree(exchange.getRequestBody());
                    listBodies.add(request);
                    int page = request.path("page").asInt();
                    pagesRequested.add(page);
                    body = pages.getOrDefault(page, "{\"code\":\"200\",\"data\":[]}").getBytes(StandardCharsets.UTF_8);
                    responseType = "application/json";
                } else {
                    if (!"GET".equals(exchange.getRequestMethod())) throw new AssertionError("下载必须 GET");
                    downloadCount++;
                    downloadPaths.add(exchange.getRequestURI().getRawPath());
                    body = bytes;
                    responseType = type;
                }
                exchange.getResponseHeaders().set("Content-Type", responseType);
                if (etag != null) exchange.getResponseHeaders().set("ETag", etag);
                boolean noBody = status == 204 || status == 304 || body.length == 0;
                exchange.sendResponseHeaders(status, noBody ? -1 : length > 0 ? length : body.length);
                if (!noBody) exchange.getResponseBody().write(body);
            } catch (IOException ignored) {
                // 超时和超限用例会由客户端主动取消，服务端因此不能再写正文。
            }
        }

        public void close() {
            server.stop(0);
            executor.shutdownNow();
        }
    }
}
