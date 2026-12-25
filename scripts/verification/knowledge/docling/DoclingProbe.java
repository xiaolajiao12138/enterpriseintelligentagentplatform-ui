package com.shenzhenenergy.newplatform.knowledge;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.shenzhenenergy.newplatform.core.ApiException;
import com.sun.net.httpserver.HttpServer;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Mono;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.Font;
import java.awt.image.BufferedImage;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/** 真HTTP客户端与合成文档探针，live模式须显式提供测试服务地址。 */
public final class DoclingProbe {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Runnable AUTHORIZED = () -> { };
    private static int checks;

    public static void main(String[] args) throws Exception {
        Path fixtures = Path.of(args[1]); Files.createDirectories(fixtures);
        if (args[0].equals("live")) live(fixtures);
        else offline(fixtures);
        System.out.println("DOCLING_" + args[0].toUpperCase() + "_PASSED checks=" + checks);
    }

    private static void offline(Path fixtures) throws Exception {
        var properties = new LinkedHashMap<String, Object>();
        properties.put("platform.knowledge.docling.base-url", "http://127.0.0.1:1/gateway/");
        properties.put("platform.knowledge.docling.ocr-lang", "");
        var bound = new Binder(new MapConfigurationPropertySource(properties))
                .bind("platform.knowledge.docling", Bindable.of(DoclingSettings.class)).get();
        equal("http://127.0.0.1:1/gateway", bound.baseUrl(), "Spring配置绑定和末尾斜杠归一");
        equal(900, bound.documentTimeout(), "标准文档处理超时默认值");
        equal(List.of(), bound.ocrLang(), "空语言配置不传空字符串给OCR引擎");
        equal(false, bound.options(false).containsKey("ocr_lang"), "默认省略OCR语言");
        try (var fixture = new Fixture()) {
            var states = new ArrayList<Map<String, Object>>();
            var parser = fixture.parser(100000, 2);
            String plain = "# 中文标题\r\n\r\n原始正文与表格 | 保留\r\n";
            for (String extension : List.of("txt", "md", "markdown", "csv", "tsv", "json", "xml", "yaml", "yml", "log")) {
                Path source = fixtures.resolve("plain." + extension); Files.writeString(source, plain);
                equal(plain, parser.parse(source, source.getFileName().toString(), "text/plain", true, Map.of(), AUTHORIZED, states::add).getFirst().text(), extension + "直接读取且保持换行");
            }
            equal(0, fixture.posts.get(), "文本不得访问Docling");
            for (var type : Map.of("jsonl", "application/x-ndjson", "csv", "application/vnd.ms-excel", "md", "text/x-web-markdown").entrySet()) {
                Path source = fixtures.resolve("explicit-mime." + type.getKey()); Files.writeString(source, plain);
                equal(plain, parser.parse(source, source.getFileName().toString(), type.getValue(), true, Map.of(), AUTHORIZED, states::add).getFirst().text(), "文本扩展名兼容显式MIME " + type.getValue());
            }
            equal(0, fixture.posts.get(), "特殊文本MIME同样不请求Docling");
            Path encoded = fixtures.resolve("encoded.txt");
            Files.write(encoded, ("\ufeff" + plain).getBytes(StandardCharsets.UTF_8));
            equal(plain, parser.parse(encoded, "encoded.txt", "text/plain", false, Map.of(), AUTHORIZED, states::add).getFirst().text(), "UTF8 BOM");
            Files.write(encoded, ("\ufeff" + plain).getBytes(StandardCharsets.UTF_16LE));
            equal(plain, parser.parse(encoded, "encoded.txt", "text/plain", false, Map.of(), AUTHORIZED, states::add).getFirst().text(), "UTF16 BOM");
            Files.write(encoded, plain.getBytes(java.nio.charset.Charset.forName("GB18030")));
            equal(plain, parser.parse(encoded, "encoded.txt", "text/plain", false, Map.of(), AUTHORIZED, states::add).getFirst().text(), "GB18030中文");
            expect("DOCUMENT_LIMIT_EXCEEDED", () -> fixture.parser(3, 2).parse(encoded, "encoded.txt", "text/plain", false, Map.of(), AUTHORIZED, states::add));
            equal(0, fixture.posts.get(), "字符超限也不得调用Docling");

            Path complex = fixtures.resolve("synthetic.pdf"); Files.writeString(complex, "%PDF-synthetic-offline-fixture");
            fixture.reset("ok"); states.clear();
            var parsed = parser.parse(complex, "original-name.pdf", "application/pdf", true, Map.of(), AUTHORIZED, states::add);
            equal(1, fixture.posts.get(), "异步解析只提交一次");
            equal(2, fixture.polls.get(), "先started后success");
            equal(1, fixture.results.get(), "成功后读取结果");
            equal(List.of(1, 2), parsed.stream().map(KnowledgeTypes.Segment::page).toList(), "真实页码");
            truth(parsed.getFirst().text().contains("## 制度标题"), "保留真实标题级别");
            truth(parsed.getFirst().text().contains("| 项目 | 金额 |") && parsed.getFirst().text().contains("合成甲"), "保留表格与中文单元格");
            truth(parsed.get(1).text().contains("第二页正文"), "按文档树读取后续页面");
            equal("RESULT_READ", states.getLast().get("state"), "结果读取阶段");
            truth(states.stream().anyMatch(state -> state.get("taskId") != null), "提交后保存外部任务标识");
            truth(!JSON.writeValueAsString(states).contains("fixture-key"), "任务快照不保存认证密钥");
            equal("fixture-key", fixture.apiKey, "标准X-Api-Key请求头");
            for (String field : List.of("files", "to_formats", "do_ocr", "force_ocr", "ocr_preset", "do_table_structure", "table_mode", "document_timeout", "do_pdf_heading_hierarchy"))
                truth(fixture.multipart.contains("name=\"" + field + "\""), "multipart标准字段: " + field);
            truth(fixture.multipart.contains("filename=\"original-name.pdf\""), "物化文件仍发送原文件名");
            truth(fixture.paths.stream().allMatch(path -> path.startsWith("/gateway/v1/")), "接口保留基地址路径且不硬编码docling前缀");

            for (String mode : List.of("poll-retry", "result-retry")) {
                fixture.reset(mode); states.clear();
                parser.parse(complex, "sample.pdf", "application/pdf", false, Map.of(), AUTHORIZED, states::add);
                equal(1, fixture.posts.get(), mode + "不得重新提交");
                truth(fixture.polls.get() >= 2, mode + "持续查询同一个任务");
            }
            for (var scenario : Map.of("started", 4, "result-retry", 5).entrySet()) {
                fixture.reset(scenario.getKey()); states.clear();
                var authorizations = new AtomicInteger();
                expect("PERMISSION_DENIED", () -> parser.parse(complex, "sample.pdf", "application/pdf", false, Map.of(), () -> {
                    if (authorizations.incrementAndGet() >= scenario.getValue())
                        throw new ApiException(403, "PERMISSION_DENIED", "synthetic revoked");
                }, states::add));
                equal(1, fixture.posts.get(), "撤权不触发重新提交");
                equal(2, fixture.polls.get(), "稳定状态下撤权后不再查询");
                equal(scenario.getKey().equals("started") ? 0 : 1, fixture.results.get(), "结果重试前也重新检查权限");
            }
            fixture.reset("oversized"); states.clear();
            expect("DOCUMENT_LIMIT_EXCEEDED", () -> parser.parse(complex, "sample.pdf", "application/pdf", false, Map.of(), AUTHORIZED, states::add));
            equal(1, fixture.results.get(), "响应超过客户端容量须直接失败，不能反复下载");
            for (var mode : Map.of("missing", "DOCLING_TASK_MISSING", "expired", "DOCLING_RESULT_MISSING",
                    "route-missing", "DOCLING_REQUEST_REJECTED", "partial", "DOCUMENT_PARSE_FAILED").entrySet()) {
                fixture.reset(mode.getKey()); states.clear();
                expect(mode.getValue(), () -> parser.parse(complex, "sample.pdf", "application/pdf", false, Map.of(), AUTHORIZED, states::add));
                equal(1, fixture.posts.get(), mode.getKey() + "不得自动重建任务");
            }
            fixture.reset("unknown"); states.clear();
            expect("DOCLING_SUBMISSION_UNKNOWN", () -> parser.parse(complex, "sample.pdf", "application/pdf", false, Map.of(), AUTHORIZED, states::add));
            Map<String, Object> unknown = states.getLast();
            equal("UNKNOWN", unknown.get("state"), "不明确提交保留UNKNOWN");
            expect("DOCLING_SUBMISSION_UNKNOWN", () -> parser.parse(complex, "sample.pdf", "application/pdf", false, unknown, AUTHORIZED, states::add));
            equal(1, fixture.posts.get(), "UNKNOWN不得盲目再次POST");

            fixture.reset("pending"); states.clear();
            var shortParser = fixture.parser(100000, 1);
            expect("DOCLING_TIMEOUT", () -> shortParser.parse(complex, "sample.pdf", "application/pdf", false, Map.of(), AUTHORIZED, states::add));
            Map<String, Object> unfinished = states.getLast();
            fixture.mode = "ok";
            shortParser.parse(complex, "sample.pdf", "application/pdf", false, unfinished, AUTHORIZED, states::add);
            equal(1, fixture.posts.get(), "显式重试继续原任务");
            var changed = new LinkedHashMap<>(unfinished); changed.put("endpoint", "http://127.0.0.1:1/other");
            expect("DOCLING_ENDPOINT_CHANGED", () -> shortParser.parse(complex, "sample.pdf", "application/pdf", false, changed, AUTHORIZED, states::add));
            equal(1, fixture.posts.get(), "地址变更不向另一服务查询旧任务");
            pollingLogs(fixture, complex);
        }
        JsonNode exported = JSON.readTree(result()).path("document");
        expect("DOCUMENT_LIMIT_EXCEEDED", () -> DoclingContent.read(exported, 4, true));
        var multi = JSON.readTree("{\"json_content\":{\"body\":{\"children\":[{\"$ref\":\"#/texts/0\"}]},\"texts\":[{\"text\":\"跨页正文\",\"prov\":[{\"page_no\":1},{\"page_no\":2}]}]}}");
        equal(null, DoclingContent.read(multi, 100, false).getFirst().page(), "跨页节点不伪造唯一页码");
        equal(null, DoclingContent.read(JSON.readTree("{\"md_content\":\"正文\"}"), 100, false).getFirst().page(), "Markdown回退不伪造页码");
    }

    private static void pollingLogs(Fixture fixture, Path source) throws Exception {
        var logger = (Logger) LoggerFactory.getLogger(KnowledgeDocumentParser.class);
        var appender = new ListAppender<ILoggingEvent>();
        appender.start();
        logger.addAppender(appender);
        try {
            var scenarios = Map.of(
                    "pending", List.of("taskStatus=pending queuePosition=7", "lastStatus=pending operation=poll", "queryFailures=0"),
                    "poll-invalid-json", List.of("operation=poll reason=INVALID_JSON", "lastFailure=INVALID_JSON"),
                    "result-unavailable", List.of("Docling开始取结果", "operation=result reason=HTTP_503", "lastStatus=success operation=result"));
            var parser = fixture.parser(100000, 1);
            for (var scenario : scenarios.entrySet()) {
                fixture.reset(scenario.getKey());
                appender.list.clear();
                expect("DOCLING_TIMEOUT", () -> parser.parse(source, "sample.pdf", "application/pdf", false, Map.of(), AUTHORIZED, state -> { }));
                var messages = appender.list.stream().map(ILoggingEvent::getFormattedMessage).toList();
                var timeout = messages.getLast();
                truth(timeout.contains("doclingTaskId=fixture-task") && timeout.contains("code=DOCLING_TIMEOUT")
                        && timeout.contains("elapsedMs=") && timeout.contains("budgetSeconds=2"), "输出带任务ID和预算的超时汇总");
                for (String field : scenario.getValue())
                    truth(messages.stream().anyMatch(message -> message.contains(field)), scenario.getKey() + " 日志含 " + field);
                equal(1L, messages.stream().filter(message -> message.startsWith(scenario.getKey().equals("pending")
                        ? "Docling轮询状态" : "Docling查询失败将重试")).count(), "持续轮询或查询失败时限频打印");
                equal(1, fixture.posts.get(), "诊断日志不触发重复提交");
                truth(messages.stream().noneMatch(message -> message.contains("fixture-private") || message.contains("fixture-key")),
                        "不输出认证或响应正文");
            }
        } finally {
            logger.detachAppender(appender);
            appender.stop();
        }
    }

    private static void live(Path fixtures) throws Exception {
        String endpoint = System.getenv("NEWPLATFORM_DOCLING_BASE_URL");
        if (endpoint == null || endpoint.isBlank()) throw new IllegalArgumentException("live模式须显式提供NEWPLATFORM_DOCLING_BASE_URL");
        var settings = new DoclingSettings(endpoint, System.getenv("NEWPLATFORM_DOCLING_API_KEY"), 30, 2000, 180,
                true, false, "auto", List.of(), true, "accurate");
        var builder = WebClient.builder().codecs(c -> c.defaultCodecs().maxInMemorySize(32 * 1024 * 1024));
        // 只保存本探针生成文档的原始结果，便于核对服务版本的实际文档结构。
        builder.filter((request, next) -> next.exchange(request).flatMap(response -> {
            String path = request.url().getPath();
            if (!path.contains("/v1/result/") || !response.statusCode().is2xxSuccessful()) return Mono.just(response);
            return response.bodyToMono(String.class).map(body -> {
                try { Files.writeString(fixtures.resolve("result-" + path.substring(path.lastIndexOf('/') + 1) + ".json"), body); }
                catch (Exception error) { throw new IllegalStateException(error); }
                return response.mutate().body(body).build();
            });
        }));
        var parser = new KnowledgeDocumentParser(builder, JSON, settings, 100000);
        Path docx = fixtures.resolve("synthetic-knowledge.docx"); docx(docx);
        Path pdf = fixtures.resolve("synthetic-pages.pdf"); pdf(pdf);
        Path image = fixtures.resolve("synthetic-ocr.png"); image(image);
        for (Path source : List.of(docx, pdf, image)) {
            var states = new ArrayList<Map<String, Object>>();
            String mime = source.equals(pdf) ? "application/pdf" : source.equals(image) ? "image/png" : "application/vnd.openxmlformats-officedocument.wordprocessingml.document";
            var parsed = parser.parse(source, source.getFileName().toString(), mime, true, Map.of(), AUTHORIZED, state -> {
                states.add(state);
                try { Files.writeString(fixtures.resolve(source.getFileName() + ".progress.json"), JSON.writerWithDefaultPrettyPrinter().writeValueAsString(states)); }
                catch (Exception error) { throw new IllegalStateException(error); }
                System.out.println("LIVE " + source.getFileName() + " state=" + state.get("state") + " taskId=" + state.getOrDefault("taskId", ""));
            });
            String text = parsed.stream().map(KnowledgeTypes.Segment::text).collect(java.util.stream.Collectors.joining("\n"));
            Files.writeString(fixtures.resolve(source.getFileName() + ".segments.json"), JSON.writerWithDefaultPrettyPrinter().writeValueAsString(parsed));
            if (source.equals(docx)) {
                truth(text.contains("合成知识解析样例") && text.contains("合成甲") && text.contains("123"), "真实Docling中文DOCX及表格");
                truth(text.contains("|"), "真实Docling表格转换");
            } else if (source.equals(pdf)) {
                equal(List.of(1, 2), parsed.stream().map(KnowledgeTypes.Segment::page).toList(), "真实Docling PDF页码");
                truth(text.contains("Synthetic page 1") && text.contains("Synthetic page 2"), "真实PDF各页正文");
            } else truth(text.contains("12345"), "真实Docling图片OCR");
        }
    }

    private static final class Fixture implements AutoCloseable {
        final HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        final AtomicInteger posts = new AtomicInteger(), polls = new AtomicInteger(), results = new AtomicInteger();
        final List<String> paths = new ArrayList<>();
        String mode = "ok", multipart = "", apiKey = "";
        Fixture() throws Exception {
            server.createContext("/", exchange -> {
                String path = exchange.getRequestURI().getPath(); paths.add(path);
                int status = 200; String body;
                if (path.equals("/gateway/v1/convert/file/async")) {
                    posts.incrementAndGet(); multipart = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                    apiKey = exchange.getRequestHeaders().getFirst("X-Api-Key");
                    body = mode.equals("unknown") ? "{\"task_status\":\"pending\"}" : "{\"task_id\":\"fixture-task\",\"task_status\":\"pending\"}";
                } else if (path.equals("/gateway/v1/status/poll/fixture-task")) {
                    int call = polls.incrementAndGet();
                    if (mode.equals("missing") || mode.equals("route-missing")) { status = 404; body = mode.equals("missing") ? "{\"detail\":\"Task not found.\"}" : "{\"detail\":\"Not Found\"}"; }
                    else if (mode.equals("poll-retry") && call == 1) { status = 503; body = "{}"; }
                    else if (mode.equals("poll-invalid-json")) body = "fixture-private";
                    else if (mode.equals("pending"))
                        body = "{\"task_id\":\"fixture-task\",\"task_status\":\"pending\",\"task_position\":7,\"task_meta\":{\"note\":\"fixture-private\"}}";
                    else body = "{\"task_id\":\"fixture-task\",\"task_status\":\"" + (mode.equals("partial") ? "partial_success" : mode.equals("started") || call == 1 ? "started" : "success") + "\"}";
                } else if (path.equals("/gateway/v1/result/fixture-task")) {
                    int call = results.incrementAndGet();
                    if (mode.equals("expired")) { status = 410; body = "{}"; }
                    else if (mode.equals("result-unavailable") || mode.equals("result-retry") && call == 1) { status = 503; body = "{\"detail\":\"fixture-private\"}"; }
                    else if (mode.equals("oversized")) body = "{\"status\":\"success\",\"document\":{\"md_content\":\"" + "x".repeat(300000) + "\"}}";
                    else body = result();
                } else { status = 404; body = "{}"; }
                byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json"); exchange.sendResponseHeaders(status, bytes.length);
                exchange.getResponseBody().write(bytes); exchange.close();
            });
            server.start();
        }
        void reset(String value) { mode = value; posts.set(0); polls.set(0); results.set(0); paths.clear(); }
        KnowledgeDocumentParser parser(int limit, int timeout) {
            return new KnowledgeDocumentParser(WebClient.builder(), JSON,
                    new DoclingSettings("http://127.0.0.1:" + server.getAddress().getPort() + "/gateway/", "fixture-key", 1, 5, timeout,
                            true, false, "auto", List.of(), true, "accurate"), limit);
        }
        @Override public void close() { server.stop(0); }
    }

    private static String result() {
        return """
                {"status":"success","document":{"md_content":"备用正文","json_content":{
                "body":{"children":[{"$ref":"#/groups/0"},{"$ref":"#/texts/2"}]},
                "groups":[{"children":[{"$ref":"#/texts/0"},{"$ref":"#/texts/1"},{"$ref":"#/tables/0"}]}],
                "texts":[{"label":"section_header","level":2,"text":"制度标题","prov":[{"page_no":1}]},
                {"label":"text","text":"第一页中文正文","prov":[{"page_no":1}]},
                {"label":"text","text":"第二页正文","prov":[{"page_no":2}]}],
                "tables":[{"label":"table","prov":[{"page_no":1}],"data":{"num_rows":2,"num_cols":2,"table_cells":[
                {"start_row_offset_idx":0,"start_col_offset_idx":0,"text":"项目"},
                {"start_row_offset_idx":0,"start_col_offset_idx":1,"text":"金额"},
                {"start_row_offset_idx":1,"start_col_offset_idx":0,"text":"合成甲"},
                {"start_row_offset_idx":1,"start_col_offset_idx":1,"text":"123"}]}}]}}}
                """;
    }

    private static void docx(Path path) throws Exception {
        var files = Map.of("[Content_Types].xml", "<Types xmlns=\"http://schemas.openxmlformats.org/package/2006/content-types\"><Default Extension=\"rels\" ContentType=\"application/vnd.openxmlformats-package.relationships+xml\"/><Default Extension=\"xml\" ContentType=\"application/xml\"/><Override PartName=\"/word/document.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml\"/><Override PartName=\"/word/styles.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.wordprocessingml.styles+xml\"/></Types>",
                "_rels/.rels", "<Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\"><Relationship Id=\"rId1\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument\" Target=\"word/document.xml\"/></Relationships>",
                "word/_rels/document.xml.rels", "<Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\"><Relationship Id=\"rId1\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/styles\" Target=\"styles.xml\"/></Relationships>",
                "word/styles.xml", "<w:styles xmlns:w=\"http://schemas.openxmlformats.org/wordprocessingml/2006/main\"><w:style w:type=\"paragraph\" w:styleId=\"Heading1\"><w:name w:val=\"heading 1\"/><w:pPr><w:outlineLvl w:val=\"0\"/></w:pPr></w:style></w:styles>",
                "word/document.xml", "<w:document xmlns:w=\"http://schemas.openxmlformats.org/wordprocessingml/2006/main\"><w:body><w:p><w:pPr><w:pStyle w:val=\"Heading1\"/></w:pPr><w:r><w:t>合成知识解析样例</w:t></w:r></w:p><w:p><w:r><w:t>此文档仅包含自动生成的接口验证内容。</w:t></w:r></w:p><w:tbl><w:tblPr><w:tblW w:w=\"0\" w:type=\"auto\"/></w:tblPr><w:tblGrid><w:gridCol w:w=\"4500\"/><w:gridCol w:w=\"4500\"/></w:tblGrid><w:tr><w:tc><w:p><w:r><w:t>项目</w:t></w:r></w:p></w:tc><w:tc><w:p><w:r><w:t>金额</w:t></w:r></w:p></w:tc></w:tr><w:tr><w:tc><w:p><w:r><w:t>合成甲</w:t></w:r></w:p></w:tc><w:tc><w:p><w:r><w:t>123</w:t></w:r></w:p></w:tc></w:tr></w:tbl></w:body></w:document>");
        try (var zip = new ZipOutputStream(Files.newOutputStream(path))) {
            for (var entry : files.entrySet()) { zip.putNextEntry(new ZipEntry(entry.getKey())); zip.write(entry.getValue().getBytes(StandardCharsets.UTF_8)); zip.closeEntry(); }
        }
    }

    private static void pdf(Path path) throws Exception {
        try (var document = new PDDocument()) {
            for (int number = 1; number <= 2; number++) {
                var page = new PDPage(); document.addPage(page);
                try (var content = new PDPageContentStream(document, page)) {
                    content.beginText(); content.setFont(new PDType1Font(Standard14Fonts.FontName.HELVETICA), 18);
                    content.newLineAtOffset(60, 700); content.showText("Synthetic page " + number); content.endText();
                }
            }
            document.save(path.toFile());
        }
    }

    private static void image(Path path) throws Exception {
        var image = new BufferedImage(1100, 300, BufferedImage.TYPE_INT_RGB);
        var graphics = image.createGraphics(); graphics.setColor(Color.WHITE); graphics.fillRect(0, 0, 1100, 300);
        graphics.setColor(Color.BLACK); graphics.setFont(new Font("SansSerif", Font.PLAIN, 56));
        graphics.drawString("SYNTHETIC OCR 12345", 50, 160); graphics.dispose(); ImageIO.write(image, "png", path.toFile());
    }

    private interface Work { void run() throws Exception; }
    private static void expect(String code, Work work) throws Exception {
        try { work.run(); throw new AssertionError("预期错误 " + code); }
        catch (ApiException error) { equal(code, error.code(), "稳定业务错误码"); }
    }
    private static void truth(boolean value, String message) { equal(true, value, message); }
    private static void equal(Object expected, Object actual, String message) {
        checks++; if (!Objects.equals(expected, actual)) throw new AssertionError(message + " expected=" + expected + " actual=" + actual);
    }
}
