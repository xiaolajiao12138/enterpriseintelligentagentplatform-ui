package com.shenzhenenergy.newplatform.knowledge;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.shenzhenenergy.newplatform.core.ApiException;
import com.shenzhenenergy.newplatform.core.Values;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.buffer.DataBufferLimitException;
import org.springframework.http.MediaType;
import org.springframework.http.client.MultipartBodyBuilder;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.BodyInserters;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.util.UriUtils;
import reactor.core.publisher.Mono;

import java.net.ConnectException;
import java.net.URI;
import java.net.UnknownHostException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * 知识入库专用解析：文本直接读取，其他文件通过Docling标准异步协议转换。
 */
@Component
@EnableConfigurationProperties(DoclingSettings.class)
public class KnowledgeDocumentParser {
    private static final Logger log = LoggerFactory.getLogger(KnowledgeDocumentParser.class);
    private static final long POLL_LOG_INTERVAL_NANOS = Duration.ofSeconds(30).toNanos();
    private static final Set<String> TEXT_EXTENSIONS = Set.of("txt", "md", "markdown", "csv", "tsv", "json", "jsonl", "xml", "yaml", "yml", "log", "adoc", "asciidoc");
    private static final Set<String> TEXT_MIME_TYPES = Set.of("text/plain", "text/markdown", "text/csv", "text/tab-separated-values", "application/json", "application/xml", "text/xml", "application/yaml", "text/yaml", "application/x-yaml");
    private final WebClient client;
    private final ObjectMapper json;
    private final DoclingSettings settings;
    private final int characterLimit;

    public KnowledgeDocumentParser(WebClient.Builder builder, ObjectMapper json, DoclingSettings settings,
                                   @Value("${platform.knowledge.max-characters:4000000}") int characterLimit) {
        this.settings = settings;
        this.json = json;
        this.characterLimit = characterLimit;
        this.client = builder.clone().build();
    }

    static boolean isText(String name, String mime) {
        String type = mime == null ? "" : mime.split(";", 2)[0].strip().toLowerCase(Locale.ROOT);
        if (TEXT_MIME_TYPES.contains(type)) return true;
        String extension = name.substring(name.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT);
        return TEXT_EXTENSIONS.contains(extension);
    }

    private static void publish(Map<String, Object> state, String phase, Consumer<Map<String, Object>> progress) {
        state.put("state", phase);
        progress.accept(Map.copyOf(state));
    }

    /**
     * progress仅含解析器、外部任务标识和标准参数；由调用方在短事务中保存。
     */
    public List<KnowledgeTypes.Segment> parse(Path source, String fileName, String mimeType, boolean headings,
                                              Map<String, Object> previous, Runnable authorize, Consumer<Map<String, Object>> progress) throws Exception {
        if (isText(fileName, mimeType)) {
            String text = text(source);
            progress.accept(Map.of("engine", "TEXT", "state", "RESULT_READ"));
            return List.of(new KnowledgeTypes.Segment(null, "text:1", text));
        }
        if (settings.baseUrl().isEmpty())
            throw new ApiException(503, "DEPENDENCY_NOT_CONFIGURED", "复杂文档需要配置Docling服务地址");
        Map<String, Object> state = new LinkedHashMap<>();
        state.put("engine", "DOCLING");
        state.put("endpoint", settings.baseUrl());
        Map<String, Object> options = settings.options(headings);
        String taskId = Values.text(previous, "taskId");
        boolean resumed = !taskId.isBlank();
        if (resumed) {
            if (!settings.baseUrl().equals(Values.text(previous, "endpoint")))
                throw new ApiException(409, "DOCLING_ENDPOINT_CHANGED", "原Docling任务的服务地址已变化，请先核查原任务");
            options = Values.object(previous, "options");
        } else if (List.of("SUBMITTING", "UNKNOWN").contains(Values.text(previous, "state"))) {
            throw new ApiException(409, "DOCLING_SUBMISSION_UNKNOWN", "原Docling提交结果未确认，请先核查服务端任务");
        }
        state.put("options", options);
        long startedAt = System.nanoTime();
        long budgetSeconds = (long) settings.documentTimeout() + settings.requestTimeoutSeconds();
        long deadline = startedAt + Duration.ofSeconds(budgetSeconds).toNanos();
        JsonNode status;
        if (taskId.isBlank()) {
            publish(state, "SUBMITTING", progress);
            var body = new MultipartBodyBuilder();
            body.part("files", new FileSystemResource(source)).filename(fileName).contentType(MediaType.APPLICATION_OCTET_STREAM);
            body.part("target_type", "inbody");
            options.forEach((name, value) -> {
                if (value instanceof List<?> list) list.forEach(item -> body.part(name, item.toString()));
                else body.part(name, value.toString());
            });
            try {
                status = call(client.post().uri(endpoint("/v1/convert/file/async"))
                        .headers(headers -> {
                            if (!settings.apiKey().isBlank()) headers.set("X-Api-Key", settings.apiKey());
                        })
                        .contentType(MediaType.MULTIPART_FORM_DATA).body(BodyInserters.fromMultipartData(body.build())), "submit", authorize);
                taskId = status.path("task_id").asText("");
                if (taskId.isBlank())
                    throw new ApiException(502, "DOCLING_SUBMISSION_UNKNOWN", "Docling提交未返回任务标识，请先核查服务端任务");
            } catch (ApiException error) {
                publish(state, error.code().equals("DOCLING_SUBMISSION_UNKNOWN") ? "UNKNOWN" : "NOT_SUBMITTED", progress);
                throw error;
            }
            state.put("taskId", taskId);
            publish(state, "SUBMITTED", progress);
        } else {
            state.put("taskId", taskId);
            status = null;
        }
        String encodedId = UriUtils.encodePathSegment(taskId, StandardCharsets.UTF_8);
        log.info("Docling开始轮询 doclingTaskId={} resumed={} budgetSeconds={} requestTimeoutSeconds={} pollIntervalMs={}",
                taskId, resumed, budgetSeconds, settings.requestTimeoutSeconds(), settings.pollIntervalMillis());
        int pollAttempts = 0;
        int resultAttempts = 0;
        int queryFailures = 0;
        String operation = "poll";
        String lastFailure = "";
        long nextStatusLogAt = startedAt;
        long nextFailureLogAt = startedAt;
        while (System.nanoTime() < deadline) {
            try {
                boolean polled = status == null;
                if (polled) {
                    operation = "poll";
                    pollAttempts++;
                    status = get("/v1/status/poll/" + encodedId, operation, authorize);
                }
                String phase = status.path("task_status").asText();
                if (!List.of("pending", "started", "success", "failure", "partial_success", "skipped").contains(phase))
                    throw new ApiException(502, "DOCLING_INVALID_RESPONSE", "Docling返回了未知任务状态");
                boolean statusChanged = !phase.equals(state.get("state"));
                if (statusChanged) publish(state, phase, progress);
                long now = System.nanoTime();
                if (polled && (statusChanged || now - nextStatusLogAt >= 0)) {
                    JsonNode position = status.path("task_position");
                    log.info("Docling轮询状态 doclingTaskId={} stage=DOCLING_POLL taskStatus={} queuePosition={} elapsedMs={} pollAttempts={} queryFailures={}",
                            taskId, phase, position.isIntegralNumber() ? position.longValue() : null,
                            TimeUnit.NANOSECONDS.toMillis(now - startedAt), pollAttempts, queryFailures);
                    nextStatusLogAt = now + POLL_LOG_INTERVAL_NANOS;
                }
                if (List.of("failure", "partial_success", "skipped").contains(phase))
                    throw new ApiException(422, "DOCUMENT_PARSE_FAILED", "Docling未完整解析文档，任务状态：" + phase);
                if (phase.equals("success")) {
                    operation = "result";
                    if (++resultAttempts == 1)
                        log.info("Docling开始取结果 doclingTaskId={} elapsedMs={} pollAttempts={}",
                                taskId, TimeUnit.NANOSECONDS.toMillis(now - startedAt), pollAttempts);
                    JsonNode result = get("/v1/result/" + encodedId, operation, authorize);
                    if (!"success".equals(result.path("status").asText()) || !result.path("document").isObject())
                        throw new ApiException(422, "DOCUMENT_PARSE_FAILED", "Docling未返回完整成功的文档结果");
                    List<KnowledgeTypes.Segment> segments = DoclingContent.read(result.path("document"), characterLimit, headings);
                    publish(state, "RESULT_READ", progress);
                    return segments;
                }
                status = null;
            } catch (ApiException error) {
                if (!error.code().equals("DOCLING_QUERY_FAILED")) {
                    log.warn("Docling查询终止 doclingTaskId={} operation={} code={} elapsedMs={}",
                            taskId, operation, error.code(), TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt));
                    if (List.of("DOCLING_TASK_MISSING", "DOCLING_RESULT_MISSING").contains(error.code()))
                        publish(state, error.code(), progress);
                    throw error;
                }
                // 查询和取结果暂时失败仅重试原任务，不重新POST文件。
                queryFailures++;
                lastFailure = error instanceof QueryFailure queryFailure ? queryFailure.reason : error.code();
                long now = System.nanoTime();
                if (now - nextFailureLogAt >= 0) {
                    log.warn("Docling查询失败将重试 doclingTaskId={} operation={} reason={} elapsedMs={} queryFailures={}",
                            taskId, operation, lastFailure, TimeUnit.NANOSECONDS.toMillis(now - startedAt), queryFailures);
                    nextFailureLogAt = now + POLL_LOG_INTERVAL_NANOS;
                }
            }
            long remaining = deadline - System.nanoTime();
            if (remaining > 0)
                Thread.sleep(Math.min(settings.pollIntervalMillis(), Math.max(1, Duration.ofNanos(remaining).toMillis())));
        }
        log.warn("Docling等待超时 doclingTaskId={} code=DOCLING_TIMEOUT lastStatus={} operation={} pollAttempts={} resultAttempts={} "
                        + "queryFailures={} lastFailure={} elapsedMs={} budgetSeconds={}",
                taskId, state.getOrDefault("state", "UNKNOWN"), operation, pollAttempts, resultAttempts, queryFailures, lastFailure,
                TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt), budgetSeconds);
        throw new ApiException(504, "DOCLING_TIMEOUT", "Docling任务等待超时，可显式重试以继续查询原任务");
    }

    private String text(Path source) throws Exception {
        byte[] bytes = Files.readAllBytes(source);
        Charset charset = StandardCharsets.UTF_8;
        int offset = 0;
        if (bytes.length >= 2 && bytes[0] == (byte) 0xff && bytes[1] == (byte) 0xfe) {
            charset = StandardCharsets.UTF_16LE;
            offset = 2;
        } else if (bytes.length >= 2 && bytes[0] == (byte) 0xfe && bytes[1] == (byte) 0xff) {
            charset = StandardCharsets.UTF_16BE;
            offset = 2;
        } else if (bytes.length >= 3 && bytes[0] == (byte) 0xef && bytes[1] == (byte) 0xbb && bytes[2] == (byte) 0xbf)
            offset = 3;
        String text;
        try {
            text = charset.newDecoder().decode(ByteBuffer.wrap(bytes, offset, bytes.length - offset)).toString();
        } catch (CharacterCodingException error) {
            if (charset != StandardCharsets.UTF_8)
                throw new ApiException(422, "DOCUMENT_PARSE_FAILED", "文本编码不合法");
            try {
                text = Charset.forName("GB18030").newDecoder().decode(ByteBuffer.wrap(bytes, offset, bytes.length - offset)).toString();
            } catch (CharacterCodingException invalid) {
                throw new ApiException(422, "DOCUMENT_PARSE_FAILED", "文本须为UTF-8、带BOM的UTF-16或GB18030编码");
            }
        }
        if (text.length() > characterLimit)
            throw new ApiException(422, "DOCUMENT_LIMIT_EXCEEDED", "文本正文超过解析字符限制");
        return text;
    }

    private JsonNode get(String path, String phase, Runnable authorize) throws InterruptedException {
        return call(client.get().uri(endpoint(path))
                .headers(headers -> {
                    if (!settings.apiKey().isBlank()) headers.set("X-Api-Key", settings.apiKey());
                }), phase, authorize);
    }

    private URI endpoint(String path) {
        return URI.create(settings.baseUrl() + path);
    }

    private JsonNode call(WebClient.RequestHeadersSpec<?> request, String phase, Runnable authorize) throws InterruptedException {
        authorize.run();
        try {
            String body = request.exchangeToMono(response -> response.bodyToMono(String.class).defaultIfEmpty("")
                    .flatMap(value -> {
                        int status = response.statusCode().value();
                        if (response.statusCode().is2xxSuccessful()) return Mono.just(value);
                        String code = phase.equals("submit") ? (status >= 500 ? "DOCLING_SUBMISSION_UNKNOWN" : "DOCLING_REQUEST_REJECTED")
                                : status >= 500 ? "DOCLING_QUERY_FAILED" : "DOCLING_REQUEST_REJECTED";
                        if (phase.equals("poll") && status == 404 && missingTask(value)) code = "DOCLING_TASK_MISSING";
                        if (phase.equals("result") && (status == 404 || status == 410)) code = "DOCLING_RESULT_MISSING";
                        String message = "Docling接口请求未成功，HTTP状态：" + status;
                        return Mono.error(code.equals("DOCLING_QUERY_FAILED")
                                ? new QueryFailure(message, "HTTP_" + status) : new ApiException(502, code, message));
                    })).block(Duration.ofSeconds(settings.requestTimeoutSeconds()));
            if (body == null || body.isBlank()) throw new JsonProcessingException("empty") {
            };
            return json.readTree(body);
        } catch (ApiException error) {
            throw error;
        } catch (RuntimeException | JsonProcessingException error) {
            if (Thread.currentThread().isInterrupted()) throw new InterruptedException("Docling请求已中断");
            boolean notConnected = false;
            Throwable rootCause = error;
            for (Throwable cause = error; cause != null; cause = cause.getCause()) {
                rootCause = cause;
                if (!phase.equals("submit") && cause instanceof DataBufferLimitException)
                    throw new ApiException(422, "DOCUMENT_LIMIT_EXCEEDED", "Docling结果超过客户端响应容量，请拆分文档后处理");
                if (cause instanceof ConnectException || cause instanceof UnknownHostException
                        || cause instanceof java.nio.channels.UnresolvedAddressException
                        || cause.getClass().getSimpleName().equals("ConnectTimeoutException")) notConnected = true;
            }
            String message = "Docling接口暂不可用或响应未完整返回";
            if (phase.equals("submit"))
                throw new ApiException(502, notConnected ? "DOCLING_UNAVAILABLE" : "DOCLING_SUBMISSION_UNKNOWN", message);
            String reason = error instanceof JsonProcessingException ? "INVALID_JSON" : rootCause.getClass().getSimpleName();
            throw new QueryFailure(message, reason);
        }
    }

    private static final class QueryFailure extends ApiException {
        private final String reason;

        private QueryFailure(String message, String reason) {
            super(502, "DOCLING_QUERY_FAILED", message);
            this.reason = reason;
        }
    }

    private boolean missingTask(String body) {
        try {
            JsonNode detail = json.readTree(body).path("detail");
            return detail.isTextual() && Set.of("task not found", "task not found.").contains(detail.asText().strip().toLowerCase(Locale.ROOT));
        } catch (JsonProcessingException error) {
            return false;
        }
    }
}
