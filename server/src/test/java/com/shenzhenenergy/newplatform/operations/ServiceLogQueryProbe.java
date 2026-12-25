package com.shenzhenenergy.newplatform.operations;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.shenzhenenergy.newplatform.core.PersistenceConfiguration;
import com.shenzhenenergy.newplatform.core.PlatformEnvironmentPostProcessor;
import com.shenzhenenergy.newplatform.identity.AuthenticationFilter;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.config.ConfigDataEnvironmentPostProcessor;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.MapPropertySource;
import org.springframework.http.server.reactive.ReactorHttpHandlerAdapter;
import org.springframework.web.reactive.config.EnableWebFlux;
import org.springframework.web.server.adapter.WebHttpHandlerBuilder;
import reactor.netty.DisposableServer;
import reactor.netty.http.server.HttpServer;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * 发布包中的真实 WebFlux 路由、认证过滤器和文件读取，使用临时文件及回环 HTTP。
 */
public final class ServiceLogQueryProbe {
    private static final ObjectMapper JSON = new PersistenceConfiguration().platformObjectMapper();
    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private static final Duration TIMEOUT = Duration.ofSeconds(15);
    private static final String KEY = "synthetic-operations-log-key";
    private static final String KEY_HEADER = "X-Internal-Log-Key";
    private static final String OPS_PATH = "/internal/probe/log";
    private static int checks;

    public static void main(String[] args) throws Exception {
        Path directory = Files.createDirectory(Path.of("log-fixtures")).toAbsolutePath();
        Path log = directory.resolve("service.log");
        var logger = (Logger) LoggerFactory.getLogger("com.shenzhenenergy.newplatform.operations.logquery");
        var capture = new ListAppender<ILoggingEvent>();
        capture.start();
        logger.setLevel(Level.DEBUG);
        logger.setAdditive(false);
        logger.addAppender(capture);
        try {
            authorizationAndQueries(log);
            routeConfiguration(log);
            budgetsAndRotation(log);
            snapshotsAndCredentialFields(log);
            contextContinuation(log);
            List<String> messages = capture.list.stream().map(ILoggingEvent::getFormattedMessage).toList();
            check(messages.stream().anyMatch(s -> s.contains("LOG_QUERY_COMPLETED") && s.contains("requestId=")
                    && s.contains("traceId=") && s.contains("elapsedMs=")), "成功日志及关联字段");
            check(messages.stream().anyMatch(s -> s.contains("LOG_SOURCE_UNAVAILABLE") && s.contains("requestId=")), "失败日志及关联字段");
            check(messages.stream().noneMatch(s -> s.contains(KEY) || s.contains("auth-secret") ||
                    s.contains("DOCLING_POLL") || s.contains(log.toString())), "访问日志过滤密钥、查询、正文和物理路径");
            System.out.println("ServiceLogQueryProbe: " + checks + " checks passed; HTTP=LOOPBACK; log=SYNTHETIC");
        } finally {
            logger.detachAppender(capture);
            capture.stop();
        }
    }

    private static void authorizationAndQueries(Path log) throws Exception {
        List<String> rows = List.of(
                "启动完成",
                "2026-11-23T09:00:00.000+08:00  INFO 17 --- [app] [runner] c.n.RetentionService : DOCLING_POLL ready taskId=job-1",
                "接着是堆栈一行",
                "2026-11-23T09:01:00.000+08:00  WARN 17 --- [app] [runner] c.n.RetentionService : DOCLING_POLL retry taskId=job-2",
                "同一批次之后",
                "Authorization: Bearer auth-secret",
                "Cookie: name=cookie-secret; other=second-cookie-secret",
                "jdbc:postgresql://localhost/db?user=test&password=db-secret",
                "{\"apiKey\":\"quoted secret\",\"requestId\":\"rq-7\"}",
                "环境密钥 " + KEY);
        Files.writeString(log, String.join("\n", rows) + "\n未完成");
        try (var server = new ProbeServer(OPS_PATH, log, true, KEY)) {
            server.expect(401, "?unknown=ignored", null);
            server.expect(401, "", "wrong-key");
            server.expect(401, "", null, "Cookie", "NEWPLATFORM_SESSION=fake");
            server.expect(401, "", null, "Authorization", "Bearer ordinary-fixture");
            server.expect(401, "", KEY, KEY_HEADER, KEY);
            server.expect(400, "?path=/etc/hosts", KEY);
            server.expect(400, "?limit=1001", KEY);
            server.expect(400, "?before=21", KEY);
            server.expect(400, "?mode=range&startLine=6&endLine=5", KEY);
            server.expect(400, "?mode=follow", KEY);
            server.expect(400, "?cursor=invalid", KEY);
            server.expect(404, "/internal/other/log", KEY);

            JsonNode tail = server.expect(200, "?limit=2", KEY);
            equal(2, tail.path("matchedCount").asInt(), "尾部条数");
            check(texts(tail).getFirst().contains("rq-7") && texts(tail).getLast().contains("环境密钥"), "尾部文件顺序及未结束行");
            String tailCursor = cursor(tail, "nextCursor");
            equal(2, server.expect(200, "?limit=2&cursor=" + tailCursor, KEY).path("matchedCount").asInt(), "向前翻页");
            server.expect(400, "?q=changed&cursor=" + tailCursor, KEY);

            JsonNode head = server.expect(200, "?mode=head&limit=1", KEY);
            equal(List.of(rows.getFirst()), texts(head), "从文件头读取");
            equal(List.of(rows.get(1)), texts(server.expect(200, "?mode=head&limit=1&cursor=" + cursor(head, "nextCursor"), KEY)), "从文件头向后翻页");
            equal(rows.subList(1, 4), texts(server.expect(200, "?mode=range&startLine=2&endLine=4", KEY)), "按物理行号查闭区间");
            equal(List.of(rows.get(1)), texts(server.expect(200, "?q=docling_poll&q=ready&ignoreCase=true", KEY)), "关键词交集和忽略大小写");
            equal(List.of(rows.get(1), rows.get(3)), texts(server.expect(200, "?q=ready&q=retry&match=any", KEY)), "多个关键词的并集");
            equal(List.of(rows.get(1)), texts(server.expect(200, "?q=DOCLING_POLL&exclude=retry", KEY)), "排除词");

            JsonNode context = server.expect(200, "?q=DOCLING_POLL&before=1&after=1", KEY);
            equal(rows.subList(0, 5), texts(context), "重叠上下文合并并保留顺序");
            check(!context.path("lines").get(0).path("matched").asBoolean()
                    && context.path("lines").get(1).path("matched").asBoolean(), "上下文命中标记");
            JsonNode tailContext = server.expect(200, "?q=DOCLING_POLL&before=1&after=1&limit=1", KEY);
            equal(rows.subList(2, 5), texts(tailContext), "尾部模式先倒序匹配并补齐上下文");
            equal(rows.subList(0, 3), texts(server.expect(200,
                    "?q=DOCLING_POLL&before=1&after=1&limit=1&cursor=" + cursor(tailContext, "nextCursor"), KEY)), "尾部下一页仍带上下文");

            equal(List.of(rows.get(3)), texts(server.expect(200,
                    "?since=2026-11-23T01:01:00Z&until=2026-11-23T01:02:00Z&level=ERROR&level=WARN&logger=RetentionService&taskId=job-2", KEY)), "组合时间级别日志器和任务标识");
            equal(1, server.expect(200, "?requestId=rq-7", KEY).path("matchedCount").asInt(), "识别 JSON 请求标识");
            var count = server.expect(200, "?format=count&q=DOCLING_POLL", KEY);
            equal(2, count.path("matchedCount").asInt(), "关键词计数");
            check(!count.has("lines"), "计数响应省略正文");

            JsonNode sanitized = server.expect(200, "?limit=10", KEY);
            String raw = sanitized.toString();
            for (String secret : List.of(KEY, "auth-secret", "cookie-secret", "second-cookie-secret", "db-secret", "quoted secret")) {
                check(!raw.contains(secret), "回包凭据脱敏");
                equal(0, server.expect(200, "?format=count&q=" + encoded(secret), KEY).path("matchedCount").asInt(), "脱敏在匹配前");
            }
            Files.writeString(log, "结束\n后续 α\n还没写完", StandardOpenOption.APPEND);
            var appended = server.expect(200, "?mode=follow&cursor=" + cursor(tail, "followCursor"), KEY);
            equal(List.of("未完成结束", "后续 α"), texts(appended), "追读含原未换行的完整行");
            var empty = server.expect(200, "?mode=follow&cursor=" + cursor(appended, "followCursor"), KEY);
            equal(List.of(), texts(empty), "未完成行不重复输出");
            Files.writeString(log, "了\n", StandardOpenOption.APPEND);
            equal(List.of("还没写完了"), texts(server.expect(200, "?mode=follow&cursor=" + cursor(empty, "followCursor"), KEY)), "追加换行后输出完整行");
        }
    }

    private static void routeConfiguration(Path log) throws Exception {
        try (var server = new ProbeServer("/ops/custom-log", log, true, KEY)) {
            server.expect(200, "?limit=1", KEY);
            server.expect(404, OPS_PATH, KEY);
        }
        try (var server = new ProbeServer(OPS_PATH, log, false, KEY)) {
            server.expect(404, "", KEY);
        }
        try (var server = new ProbeServer(OPS_PATH, log, true, "")) {
            server.expect(404, "", null);
        }
        try (var server = new ProbeServer(OPS_PATH, log.getParent().resolve("missing.log"), true, KEY)) {
            server.expect(401, "", "wrong");
            equal("LOG_SOURCE_UNAVAILABLE", server.expect(503, "", KEY).path("code").asText(), "仅正确密钥观察到日志源失败");
        }
        Path link = log.resolveSibling("link.log");
        Files.createSymbolicLink(link, log);
        try (var server = new ProbeServer(OPS_PATH, link, true, KEY)) {
            server.expect(503, "", KEY);
        }
    }

    private static void budgetsAndRotation(Path log) throws Exception {
        Files.writeString(log, "older-match\n" + ("z".repeat(255) + "\n").repeat(36_000));
        try (var server = new ProbeServer(OPS_PATH, log, true, KEY)) {
            var first = server.expect(200, "?q=older-match", KEY);
            equal(0, first.path("matchedCount").asInt(), "大文件首轮可零命中");
            equal("SCAN_BYTES", first.path("limitedBy").asText(), "扫描预算");
            check(first.path("hasMore").asBoolean(), "大文件仍可续查");
            var older = server.expect(200, "?q=older-match&cursor=" + cursor(first, "nextCursor"), KEY);
            equal(List.of("older-match"), texts(older), "跨扫描窗口继续找到较早行");
            String follow = cursor(first, "followCursor");
            Files.move(log, log.resolveSibling("previous.log"));
            Files.writeString(log, "轮转之后\n");
            equal("LOG_CURSOR_STALE", server.expect(409, "?mode=follow&q=older-match&cursor=" + follow, KEY).path("code").asText(), "轮转返回过期游标");
            equal(List.of("轮转之后"), texts(server.expect(200, "", KEY)), "轮转后打开当前文件");

            Files.writeString(log, "safe\n" + "x".repeat(100_000) + "\nother\n");
            var longLine = server.expect(200, "", KEY);
            check(longLine.path("lines").get(1).path("truncated").asBoolean(), "长行标记截断");
            Files.writeString(log, ("\u0001".repeat(50_000) + "\n").repeat(11));
            var sizeLimited = server.expect(200, "?mode=head", KEY);
            equal("RESPONSE_BYTES", sizeLimited.path("limitedBy").asText(), "JSON 转义计入响应预算");
            int total = sizeLimited.path("matchedCount").asInt();
            while (sizeLimited.path("hasMore").asBoolean()) {
                sizeLimited = server.expect(200, "?mode=head&cursor=" + cursor(sizeLimited, "nextCursor"), KEY);
                total += sizeLimited.path("matchedCount").asInt();
            }
            equal(11, total, "响应限额保留未返回的匹配行");
        }
    }

    private static String cursor(JsonNode result, String key) {
        String token = result.path(key).asText();
        check(!token.isBlank(), "应返回 " + key);
        return encoded(token);
    }

    private static void snapshotsAndCredentialFields(Path log) throws Exception {
        Files.writeString(log, "一\n二\n三\n");
        try (var server = new ProbeServer(OPS_PATH, log, true, KEY)) {
            var first = server.expect(200, "?mode=head&limit=1", KEY);
            String next = cursor(first, "nextCursor");
            Files.writeString(log, "后来写入\n", StandardOpenOption.APPEND);
            equal(List.of("二", "三"), texts(server.expect(200, "?mode=head&cursor=" + next, KEY)), "普通游标固定初始文件范围");
            try (var other = new ProbeServer(OPS_PATH, log, true, KEY)) {
                other.expect(409, "?mode=head&cursor=" + next, KEY);
            }
            Files.writeString(log, "小\n");
            server.expect(409, "?mode=head&cursor=" + next, KEY);
        }
        Files.writeString(log, "Cookie: name=synthetic-cookie-value\n");
        try (var server = new ProbeServer(OPS_PATH, log, true, "Cookie")) {
            equal(0, server.expect(200, "?format=count&q=synthetic-cookie-value", "Cookie").path("matchedCount").asInt(),
                    "脱敏不会被同名专用密钥破坏");
        }
    }

    private static String encoded(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    private static void contextContinuation(Path log) throws Exception {
        String filler = ("z".repeat(1023) + "\n").repeat(8191);
        try (var server = new ProbeServer(OPS_PATH, log, true, KEY)) {
            Files.writeString(log, filler + "x".repeat(1016) + "\nmarker\n后置一\n后置二\n");
            String head = "?mode=head&q=marker&after=2";
            JsonNode hit = server.expect(200, head, KEY);
            equal(List.of("marker"), texts(hit), "预算边界的匹配行");
            JsonNode remainder = server.expect(200, head + "&cursor=" + cursor(hit, "nextCursor"), KEY);
            equal(List.of("后置一", "后置二"), texts(remainder), "正向分页补回上一页的上下文");
            equal(0, remainder.path("matchedCount").asInt(), "续查上下文不计为命中");

            Files.writeString(log, "前置一\n前置二\nmarker\n" + "x".repeat(1015) + "\n" + filler);
            String tail = "?q=marker&before=2";
            JsonNode latest = server.expect(200, tail, KEY);
            equal(List.of("marker"), texts(latest), "反向扫描的预算边界");
            equal(List.of("前置一", "前置二"), texts(server.expect(200, tail + "&cursor=" + cursor(latest, "nextCursor"), KEY)),
                    "反向分页补回上一页的上下文");

            Files.writeString(log, "服务就绪\n");
            JsonNode baseline = server.expect(200, "?q=marker&after=2", KEY);
            String follow = "?mode=follow&q=marker&after=2&cursor=";
            Files.writeString(log, "marker\n追加一\n", StandardOpenOption.APPEND);
            JsonNode increment = server.expect(200, follow + cursor(baseline, "followCursor"), KEY);
            equal(List.of("marker", "追加一"), texts(increment), "追读立即返回可用部分");
            Files.writeString(log, "追加二\n", StandardOpenOption.APPEND);
            equal(List.of("追加二"), texts(server.expect(200, follow + cursor(increment, "followCursor"), KEY)), "下一次追加保留未完成的上下文");

            Files.writeString(log, "marker one\nmarker two\nmarker three\n");
            String adjacent = "?mode=head&q=marker&after=2&limit=1";
            var page = server.expect(200, adjacent, KEY);
            List<String> matches = new ArrayList<>();
            while (true) {
                equal(1, page.path("matchedCount").asInt(), "上下文内的额外命中留到下一页计数");
                page.path("lines").forEach(line -> {
                    if (line.path("matched").asBoolean()) matches.add(line.path("text").asText());
                });
                if (!page.path("hasMore").asBoolean()) break;
                check(matches.size() < 3, "连续命中的续查游标可推进");
                page = server.expect(200, adjacent + "&cursor=" + cursor(page, "nextCursor"), KEY);
            }
            equal(List.of("marker one", "marker two", "marker three"), matches, "按页返回所有连续命中");
        }
    }

    private static List<String> texts(JsonNode result) {
        var lines = new ArrayList<String>();
        result.path("lines").forEach(line -> lines.add(line.path("text").asText()));
        return lines;
    }

    private static void equal(Object expected, Object actual, String context) {
        check(Objects.equals(expected, actual), context + " 实际值与预期不符");
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
        checks++;
    }

    @Configuration(proxyBeanMethods = false)
    @EnableWebFlux
    @ComponentScan("com.shenzhenenergy.newplatform.operations.logquery")
    public static class ProbeWeb {
        @Bean
        public ObjectMapper probeJson() {
            return JSON;
        }

        @Bean
        public AuthenticationFilter probeAuthentication() {
            // 日志查询请求独立于用户目录和业务 Key 存储。
            return new AuthenticationFilter(null, JSON, null, null);
        }
    }

    private static final class ProbeServer implements AutoCloseable {
        private final AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext();
        private final DisposableServer server;
        private final String route;

        ProbeServer(String route, Path log, boolean enabled, String key) {
            this.route = route;
            var env = context.getEnvironment();
            env.getPropertySources().addFirst(new MapPropertySource("log-probe", Map.of(
                    "NEWPLATFORM_LOG_QUERY_ENABLED", Boolean.toString(enabled),
                    "NEWPLATFORM_LOG_QUERY_FILE", log.toString(),
                    "NEWPLATFORM_LOG_QUERY_PATH", route,
                    "NEWPLATFORM_LOG_QUERY_KEY", key)));
            ConfigDataEnvironmentPostProcessor.applyTo(env);
            new PlatformEnvironmentPostProcessor().postProcessEnvironment(env, null);
            context.register(ProbeWeb.class);
            context.refresh();
            server = HttpServer.create().host("127.0.0.1").port(0)
                    .handle(new ReactorHttpHandlerAdapter(WebHttpHandlerBuilder.applicationContext(context).build()))
                    .bindNow(TIMEOUT);
        }

        JsonNode expect(int status, String target, String key, String... extraHeaders) throws Exception {
            String path = target.startsWith("/") ? target : route + target;
            var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + path)).timeout(TIMEOUT);
            if (key != null) request.header(KEY_HEADER, key);
            if (extraHeaders.length > 0) request.headers(extraHeaders);
            var response = HTTP.send(request.GET().build(), HttpResponse.BodyHandlers.ofByteArray());
            check(response.statusCode() == status, path.split("\\?", 2)[0] + " expected HTTP " + status + ", got " + response.statusCode());
            if (status == 404) return JSON.createObjectNode();
            equal("no-store", response.headers().firstValue("Cache-Control").orElse(""), "禁止缓存");
            check(response.body().length <= 1024 * 1024, "线上响应字节上限");
            return JSON.readTree(response.body());
        }

        @Override
        public void close() {
            server.disposeNow(TIMEOUT);
            context.close();
        }
    }
}
