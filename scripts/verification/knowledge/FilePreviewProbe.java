package com.shenzhenenergy.newplatform.knowledge;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.shenzhenenergy.newplatform.core.ApiErrorHandler;
import com.shenzhenenergy.newplatform.core.ApiException;
import com.shenzhenenergy.newplatform.identity.Actor;
import com.shenzhenenergy.newplatform.identity.IdentityService;
import com.shenzhenenergy.newplatform.knowledge.storage.FileStorageService;
import com.shenzhenenergy.newplatform.knowledge.storage.MaterializedFile;
import com.shenzhenenergy.newplatform.knowledge.storage.StorageReference;
import com.shenzhenenergy.newplatform.operations.ManagementAudit;
import com.shenzhenenergy.newplatform.persistence.knowledge.KnowledgeData;
import com.shenzhenenergy.newplatform.persistence.knowledge.KnowledgeMapper;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.server.reactive.ReactorHttpHandlerAdapter;
import org.springframework.web.reactive.config.EnableWebFlux;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.adapter.WebHttpHandlerBuilder;
import reactor.netty.http.server.HttpServer;

import java.lang.reflect.Proxy;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** 实际预览路由、文件归属规则与临时句柄；使用合成文件及元数据，不连接业务库。 */
public final class FilePreviewProbe {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final HttpClient HTTP = HttpClient.newHttpClient();
    private static final Map<String, byte[]> BODIES = Map.of(
            "html", html().getBytes(StandardCharsets.UTF_8),
            "charset", html().getBytes(StandardCharsets.UTF_8),
            "fragment", "<main>合成HTML片段</main>".getBytes(StandardCharsets.UTF_8),
            "uppercase", html().replace("</body>", "</BODY>").getBytes(StandardCharsets.UTF_8),
            "gbk", html().replace("UTF-8", "GBK").getBytes(java.nio.charset.Charset.forName("GBK")),
            "utf16", html().getBytes(StandardCharsets.UTF_16),
            "text", "合成文本附件\n保留文字预览".getBytes(StandardCharsets.UTF_8),
            "pdf", "%PDF-1.4\nsynthetic-preview\n%%EOF".getBytes(StandardCharsets.UTF_8),
            "video", new byte[]{0, 1, 2, 3, 4, 5},
            "svg", "<svg xmlns=\"http://www.w3.org/2000/svg\"><text>合成SVG</text></svg>".getBytes(StandardCharsets.UTF_8));
    private static final Map<String, String> MIMES = Map.of("html", "text/html", "charset", "text/html; charset=UTF-8",
            "fragment", "text/html", "uppercase", "text/html", "gbk", "text/html", "utf16", "text/html",
            "text", "text/plain", "pdf", "application/pdf", "video", "video/mp4", "svg", "image/svg+xml");
    private static final List<Path> OPENED = new ArrayList<>();
    private static final List<Map<String, Object>> TIMINGS = new ArrayList<>();
    private static Path output;
    private static int checks;

    private static void check(boolean condition, String label) {
        if (!condition) throw new AssertionError(label);
        checks++;
        System.out.println("PASS " + label);
    }

    static String html() {
        return """
                <!doctype html><html lang="zh-CN"><head><meta charset="UTF-8">
                <meta name="viewport" content="width=device-width,initial-scale=1">
                <title>合成项目资金报表</title><style>
                body{margin:0;background:#eef3f8;font:16px/1.6 sans-serif;color:#153452}
                main{max-width:800px;margin:24px auto;padding:24px;background:white;border-radius:12px}
                h1{color:rgb(24,74,122);font-size:26px}button{padding:12px;background:#184a7a;color:white}
                .amount{display:grid;grid-template-columns:1fr 1fr;gap:16px}.amount p{padding:16px;background:#eef3f8}
                @media(max-width:600px){main{margin:8px;padding:16px}.amount{grid-template-columns:1fr}h1{font-size:22px}}
                </style></head><body><main><h1>合成项目资金报表</h1><p>仅用于预览验证 · 2026 年 10 月</p>
                <div class="amount"><p>合同金额 120.00 万元</p><p>已支付 80.00 万元</p></div>
                <button id="toggle">查看合同</button><p id="detail" hidden>合成合同明细</p>
                <img alt="内嵌标记" width="1" height="1" src="data:image/gif;base64,R0lGODlhAQABAIAAAAAAAP///ywAAAAAAQABAAACAUwAOw==">
                </main><script>
                window.previewChecks={scriptRan:true};
                document.getElementById('toggle').onclick=()=>{const d=document.getElementById('detail');d.hidden=!d.hidden};
                try{document.cookie;previewChecks.cookieBlocked=false}catch(e){previewChecks.cookieBlocked=true}
                try{parent.document.body;previewChecks.parentBlocked=false}catch(e){previewChecks.parentBlocked=true}
                fetch('/__preview_network_probe').then(()=>previewChecks.networkBlocked=false).catch(()=>previewChecks.networkBlocked=true);
                </script></body></html>
                """;
    }

    static final class Storage extends FileStorageService {
        Storage() { super(new com.shenzhenenergy.newplatform.persistence.storage.ContentData(null, null),
                null, output.toString(), "database", "", "", "", "", false, "", ""); }
        @Override public MaterializedFile open(StorageReference reference, long size, String hash) {
            try {
                Path path = Files.createTempFile(output, "file-read-", ".tmp");
                Files.write(path, BODIES.get(reference.key()));
                synchronized (OPENED) { OPENED.add(path); }
                return new MaterializedFile(path, true);
            } catch (java.io.IOException error) { throw new IllegalStateException(error); }
        }
    }

    static final class Fixtures extends FileService {
        Fixtures() { super(null, null, null, output.toString(), 1024 * 1024, new Storage(), null, knowledge()); }
        @Override public KnowledgeTypes.FileEntry entry(String id) {
            if (!BODIES.containsKey(id)) throw new ApiException(404, "NOT_FOUND", "合成文件不存在");
            return new KnowledgeTypes.FileEntry(id, "合成报表." + (id.equals("charset") ? "html" : id),
                    BODIES.get(id).length, MIMES.get(id), "", "owner", "", "ARTIFACT", "", StorageReference.database(id));
        }
        @Override public Map<String, Object> publicEntry(KnowledgeTypes.FileEntry entry) { return Map.of("name", entry.name()); }
        static KnowledgeData knowledge() {
            var mapper = (KnowledgeMapper) Proxy.newProxyInstance(KnowledgeMapper.class.getClassLoader(), new Class<?>[]{KnowledgeMapper.class},
                    (proxy, method, args) -> {
                        if (method.getName().equals("listDocuments") || method.getName().equals("listDocumentVersions")) return List.of();
                        throw new AssertionError("意外的知识查询 " + method.getName());
                    });
            return new KnowledgeData(mapper, null, null);
        }
    }

    @Configuration @EnableWebFlux
    static class Config {
        @Bean KnowledgeController controller() {
            // 审计存储不在夹具范围；ManagementAudit仍经过生产处理链，写入失败仅记录告警。
            return new KnowledgeController(new IdentityService(null, null, null, null, "disabled", ""),
                    new Fixtures(), null, null, new DocumentParser(100000), null, new ManagementAudit(null));
        }
        @Bean ApiErrorHandler errors() { return new ApiErrorHandler(); }
        @Bean WebFilter actor() {
            return (exchange, chain) -> {
                String id = exchange.getRequest().getHeaders().getFirst("X-Preview-Actor");
                if (id != null) exchange.getAttributes().put("newplatform.actor",
                        new Actor(id, "合成用户<&>", List.of(), List.of(), List.of(), id.equals("admin"), Map.of(), "", ""));
                return chain.filter(exchange);
            };
        }
    }

    private static HttpResponse<byte[]> get(String base, String path, String actor, String range) throws Exception {
        var request = HttpRequest.newBuilder(URI.create(base + path)).timeout(Duration.ofSeconds(10));
        if (actor != null) request.header("X-Preview-Actor", actor);
        if (range != null) request.header("Range", range);
        long start = System.nanoTime();
        var response = HTTP.send(request.GET().build(), HttpResponse.BodyHandlers.ofByteArray());
        TIMINGS.add(Map.of("path", path, "status", response.statusCode(), "elapsedMs", (System.nanoTime() - start) / 1_000_000.0));
        return response;
    }

    public static void main(String[] args) throws Exception {
        output = Path.of(args[0]).toAbsolutePath();
        Files.createDirectories(output);
        try (var context = new AnnotationConfigApplicationContext(Config.class)) {
            var server = HttpServer.create().host("127.0.0.1").port(0)
                    .handle(new ReactorHttpHandlerAdapter(WebHttpHandlerBuilder.applicationContext(context).build())).bindNow();
            try {
                String base = "http://127.0.0.1:" + server.port();
                long start = System.nanoTime();
                for (String id : List.of("html", "charset", "fragment", "uppercase", "gbk", "utf16")) {
                    for (String action : List.of("preview", "download")) {
                        var result = get(base, "/api/files/" + id + "/" + action + "?displayName=forged", "owner", null);
                        check(result.statusCode() == 200, id + action + "成功");
                        var type = org.springframework.http.MediaType.parseMediaType(result.headers().firstValue("Content-Type").orElseThrow());
                        var charset = type.getCharset();
                        check(type.isCompatibleWith(org.springframework.http.MediaType.TEXT_HTML) && charset != null, id + action + "返回明确HTML编码");
                        String marked = new String(result.body(), charset);
                        String original = new String(BODIES.get(id), charset);
                        String stripped = marked.replaceAll("(?s)<style id=\"newplatform-html-watermark-style\">.*?</div>", "");
                        check(stripped.equals(original), id + action + "仅追加水印，不改写原HTML/CSS/JS");
                        check(marked.contains("合成用户&lt;&amp;&gt;") && !marked.contains("forged"), id + action + "姓名来自身份且正确转义");
                        check(marked.split("<span>", -1).length - 1 == 64, id + action + "重复水印覆盖");
                        var time = java.util.regex.Pattern.compile("\\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}:\\d{2}").matcher(marked);
                        check(time.find() && java.time.Duration.between(java.time.LocalDateTime.parse(time.group(),
                                java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")),
                                java.time.LocalDateTime.now(java.time.ZoneId.of("Asia/Shanghai"))).abs().toSeconds() < 30,
                                id + action + "时间为本次响应的北京时间");
                        check(result.headers().firstValueAsLong("Content-Length").orElse(-1) == result.body().length, id + action + "响应长度与注入后字节一致");
                        String csp = result.headers().firstValue("Content-Security-Policy").orElse("");
                        check(action.equals("preview") ? csp.contains("sandbox allow-scripts;") && !csp.contains("allow-same-origin")
                                && csp.contains("default-src 'none'") && csp.contains("style-src 'unsafe-inline'")
                                : csp.equals("sandbox; default-src 'none'"), id + action + "保留原CSP边界");
                        check(result.headers().firstValue("Cache-Control").orElse("").contains("no-store"), id + action + "不缓存私人报表");
                        check(result.headers().firstValue("Content-Disposition").orElse("").startsWith(action.equals("preview") ? "inline;" : "attachment;"), id + action + "保留打开方式");
                        if (id.equals("html")) {
                            Files.write(output.resolve(action + ".html"), result.body());
                            Files.writeString(output.resolve(action + "-headers.json"), JSON.writeValueAsString(result.headers().map()));
                        }
                    }
                }
                var repeated = get(base, "/api/files/html/preview", "owner", null);
                check(new String(repeated.body(), StandardCharsets.UTF_8).split("id=\"newplatform-html-watermark\"", -1).length == 2, "重复预览不累加水印");
                check(!html().contains("newplatform-html-watermark"), "合成存储原件未注入水印");
                var htmlRange = get(base, "/api/files/html/download", "owner", "bytes=1-3");
                check(htmlRange.statusCode() == 200 && htmlRange.body().length > BODIES.get("html").length, "HTML忽略Range并交付完整水印文件");
                var text = get(base, "/api/files/text/preview", "owner", null);
                check(text.statusCode() == 200 && new String(text.body(), StandardCharsets.UTF_8).contains("合成文本附件"), "文本附件继续解析");
                check(text.headers().firstValue("Content-Type").orElse("").startsWith("text/plain"), "文本附件保持文本类型");
                var svg = get(base, "/api/files/svg/preview", "owner", null);
                check(svg.headers().firstValue("Content-Type").orElse("").startsWith("text/plain"), "SVG仍走文字预览");
                var pdf = get(base, "/api/files/pdf/preview", "owner", null);
                check(pdf.statusCode() == 200 && java.util.Arrays.equals(BODIES.get("pdf"), pdf.body()), "PDF保持原字节响应");
                var range = get(base, "/api/files/video/preview", "owner", "bytes=1-3");
                check(range.statusCode() == 206 && java.util.Arrays.equals(new byte[]{1, 2, 3}, range.body()), "媒体Range请求保持有效");
                for (String action : List.of("preview", "download")) {
                    check(get(base, "/api/files/html/" + action, null, null).statusCode() == 401, action + "未登录拒绝");
                    for (String actor : List.of("other", "admin"))
                        check(get(base, "/api/files/html/" + action, actor, null).statusCode() == 403, action + "拒绝他人私人文件 " + actor);
                }
                check(get(base, "/api/files/missing/preview", "owner", null).statusCode() == 404, "缺失文件返回404");
                double elapsedMs = (System.nanoTime() - start) / 1_000_000.0;
                synchronized (OPENED) { check(OPENED.stream().noneMatch(Files::exists), "响应完成后释放所有临时句柄"); }
                Files.writeString(output.resolve("backend-result.json"), JSON.writeValueAsString(Map.of("checks", checks,
                        "elapsedMs", elapsedMs, "requests", TIMINGS,
                        "scope", "合成元数据、真实控制器和文件归属逻辑；无业务库、真实认证或审计存储")));
                System.out.println("FILE_PREVIEW_CHECKS=" + checks + " elapsedMs=" + elapsedMs);
            } finally { server.disposeNow(); }
        }
    }
}
