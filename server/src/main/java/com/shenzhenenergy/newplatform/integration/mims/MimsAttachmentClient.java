package com.shenzhenenergy.newplatform.integration.mims;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.shenzhenenergy.newplatform.core.ApiException;
import com.shenzhenenergy.newplatform.integration.gims.common.context.CallerContext;
import com.shenzhenenergy.newplatform.integration.gims.common.context.CallerContextHeaders;
import com.shenzhenenergy.newplatform.integration.mims.MimsAttachmentProtocol.Attachment;
import com.shenzhenenergy.newplatform.integration.mims.MimsAttachmentProtocol.DownloadResult;
import com.shenzhenenergy.newplatform.integration.mims.MimsAttachmentProtocol.ListResponse;
import io.netty.channel.ChannelOption;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.buffer.DataBufferLimitException;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.client.reactive.ReactorClientHttpConnector;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.util.UriUtils;
import reactor.core.publisher.Mono;
import reactor.netty.http.client.HttpClient;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeoutException;

/**
 * 无鉴权 MIMS 客户端，只访问独立配置基址下的公开附件路由。
 */
@Component
public class MimsAttachmentClient {
    private static final String LIST_PATH = "/mims/rest/open/attachments/list";
    private static final String DOWNLOAD_PATH = "/mims/rest/open/attachments/download/";
    private static final int MAX_FILE_BYTES = 100 * 1024 * 1024;
    private static final int ERROR_ENVELOPE_LIMIT = 64 * 1024;

    private final WebClient client;
    private final ObjectMapper json;
    private final String baseUrl;
    private final int pageSize;
    private final Duration requestTimeout;
    private final Duration downloadTimeout;

    public MimsAttachmentClient(@Qualifier("platformWebClientBuilder") WebClient.Builder builder,
                                ObjectMapper json,
                                @Value("${platform.mims.base-url:https://wis.seee.com.cn}") String baseUrl,
                                @Value("${platform.mims.page-size:20}") int pageSize,
                                @Value("${platform.mims.request-timeout:60s}") Duration requestTimeout,
                                @Value("${platform.mims.download-timeout:300s}") Duration downloadTimeout) {
        URI base = URI.create(baseUrl);
        if (!("http".equalsIgnoreCase(base.getScheme()) || "https".equalsIgnoreCase(base.getScheme()))
                || base.getHost() == null || base.getRawUserInfo() != null
                || base.getRawQuery() != null || base.getRawFragment() != null
                || pageSize < 1 || requestTimeout.isNegative() || requestTimeout.isZero()
                || downloadTimeout.isNegative() || downloadTimeout.isZero()) {
            throw new IllegalArgumentException("MIMS 地址、每页大小或超时配置无效");
        }
        this.json = json;
        this.baseUrl = baseUrl.replaceAll("/+$", "");
        this.pageSize = pageSize;
        this.requestTimeout = requestTimeout;
        this.downloadTimeout = downloadTimeout;
        HttpClient transport = HttpClient.create().disableRetry(true).followRedirect(false)
                .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, 10_000).responseTimeout(downloadTimeout);
        this.client = builder.clone().baseUrl(this.baseUrl)
                .clientConnector(new ReactorClientHttpConnector(transport)).build();
    }

    /**
     * 迁移来源仅保存公开相对路径，不保存环境地址。
     */
    public static String sourcePath(String attachmentId) {
        return DOWNLOAD_PATH + UriUtils.encodePathSegment(attachmentId, StandardCharsets.UTF_8);
    }

    /**
     * 只有业务码 200 与非 null 的 data 才是有效页，空数组表示扫描终点。
     */
    public Mono<List<Attachment>> list(int page, LocalDateTime date, CallerContext context) {
        return Mono.defer(() -> {
            if (page < 1 || date == null) {
                return Mono.error(new ApiException(400, "VALIDATION_FAILED", "MIMS 页码和 date 不完整"));
            }
            return client.post().uri(LIST_PATH).contentType(MediaType.APPLICATION_JSON)
                    .headers(headers -> traceHeaders(headers, context))
                    .bodyValue(Map.of("page", page, "size", pageSize,
                            "date", MimsAttachmentProtocol.DATE_FORMAT.format(date)))
                    .exchangeToMono(response -> {
                        if (response.statusCode().value() != 200) {
                            return response.releaseBody().onErrorComplete()
                                    .then(Mono.error(httpFailure(response.statusCode().value())));
                        }
                        return response.bodyToMono(byte[].class).defaultIfEmpty(new byte[0]).map(this::decodeList);
                    });
        }).timeout(requestTimeout).onErrorMap(error -> standardFailure(error, "MIMS 附件列表调用失败"));
    }

    /**
     * 条件下载保持原件 100 MiB 上限；正文经验证后才交给迁移原件登记链路。
     */
    public Mono<DownloadResult> download(Attachment attachment, String etag, CallerContext context) {
        return Mono.defer(() -> {
            if (attachment == null || attachment.id() == null || attachment.id().isBlank()) {
                return Mono.error(new ApiException(400, "VALIDATION_FAILED", "MIMS 下载缺少附件 ID"));
            }
            boolean conditional = etag != null && !etag.isBlank();
            // 使用 URI 重载避免二次编码，附件 ID 中的斜杠也只属于这一个路径段。
            URI uri = URI.create(baseUrl + sourcePath(attachment.id()));
            return client.get().uri(uri).accept(MediaType.ALL)
                    .headers(headers -> {
                        traceHeaders(headers, context);
                        if (conditional) headers.set(HttpHeaders.IF_NONE_MATCH, etag);
                    }).exchangeToMono(response -> {
                        int status = response.statusCode().value();
                        String responseEtag = response.headers().asHttpHeaders().getETag();
                        if (status == 304 && conditional) {
                            return response.releaseBody().thenReturn(new DownloadResult(null,
                                    responseEtag == null ? etag : responseEtag, true));
                        }
                        if (status != 200) {
                            return response.releaseBody().onErrorComplete().then(Mono.error(httpFailure(status)));
                        }
                        MediaType actualType = response.headers().contentType().orElse(null);
                        if (response.headers().contentLength().orElse(0L) > MAX_FILE_BYTES) {
                            // 超限响应可在正文传输中断，释放异常不能覆盖已确认的大小错误。
                            return response.releaseBody().onErrorComplete().then(Mono.error(tooLarge()));
                        }
                        if (unexpectedContentType(actualType, attachment)) {
                            return response.releaseBody().onErrorComplete().then(Mono.error(downstream(
                                    "MIMS 下载返回与原件类型不符的 JSON/HTML 正文")));
                        }
                        // sink 契约接收 byte[]；直接在内存有界汇合，不生成无归属的中间原件。
                        return DataBufferUtils.join(response.bodyToFlux(org.springframework.core.io.buffer.DataBuffer.class),
                                        MAX_FILE_BYTES)
                                .map(buffer -> {
                                    byte[] bytes = new byte[buffer.readableByteCount()];
                                    try {
                                        buffer.read(bytes);
                                    } finally {
                                        DataBufferUtils.release(buffer);
                                    }
                                    validateContent(bytes, attachment);
                                    return new DownloadResult(bytes, responseEtag, false);
                                }).switchIfEmpty(Mono.error(downstream("MIMS 附件实际内容为空")));
                    });
        }).timeout(downloadTimeout).onErrorMap(error -> standardFailure(error, "MIMS 附件下载失败"));
    }

    private List<Attachment> decodeList(byte[] raw) {
        ListResponse response;
        try {
            response = json.readValue(raw, ListResponse.class);
        } catch (java.io.IOException error) {
            throw downstream("MIMS 附件列表不是有效 JSON 响应");
        }
        if (response == null || !"200".equals(response.code()) || response.data() == null) {
            throw downstream("MIMS 附件列表业务失败或缺少 data");
        }
        for (Attachment attachment : response.data()) {
            if (attachment == null || attachment.id() == null || attachment.id().isBlank()
                    || attachment.fileName() == null || attachment.fileName().isBlank()) {
                throw downstream("MIMS 附件列表缺少 ID 或文件名");
            }
            try {
                LocalDateTime.parse(attachment.createdTime(), MimsAttachmentProtocol.DATE_FORMAT);
            } catch (RuntimeException error) {
                throw downstream("MIMS 附件列表创建时间不是有效 yyyy-MM-dd HH:mm:ss 时间");
            }
        }
        return response.data();
    }

    private void validateContent(byte[] bytes, Attachment attachment) {
        if (bytes.length == 0) throw downstream("MIMS 附件实际内容为空");
        String head = new String(bytes, 0, Math.min(bytes.length, 4096), StandardCharsets.UTF_8)
                .replaceFirst("^\uFEFF", "").stripLeading();
        if (!allowsHtml(attachment) && head.matches("(?is)^(?:<!doctype\\s+html\\b|<html(?:\\s|>)).*")) {
            throw downstream("MIMS 非 HTML 附件下载返回 HTML 页面");
        }
        String name = attachment.fileName().toLowerCase(Locale.ROOT);
        String type = attachment.fileType() == null ? "" : attachment.fileType().toLowerCase(Locale.ROOT);
        if ((name.endsWith(".pdf") || type.startsWith("application/pdf"))
                && !new String(bytes, 0, Math.min(bytes.length, 1024), StandardCharsets.ISO_8859_1).contains("%PDF-")) {
            throw downstream("MIMS 附件下载内容缺少 PDF 文件标识");
        }
        if (!allowsJson(attachment) && bytes.length <= ERROR_ENVELOPE_LIMIT) {
            JsonNode envelope;
            try {
                envelope = json.readTree(bytes);
            } catch (java.io.IOException ignored) {
                return;
            }
            if (envelope != null && envelope.isObject() && envelope.hasNonNull("code")
                    && (envelope.hasNonNull("msg") || envelope.hasNonNull("message"))) {
                String code = envelope.get("code").asText();
                if (!"200".equals(code) && !"0".equals(code)) {
                    throw downstream("MIMS 附件下载返回业务错误 JSON");
                }
            }
        }
    }

    private boolean unexpectedContentType(MediaType actual, Attachment attachment) {
        if (actual == null) return false;
        String subtype = actual.getSubtype().toLowerCase(Locale.ROOT);
        return ((MediaType.APPLICATION_JSON.isCompatibleWith(actual) || subtype.endsWith("+json"))
                && !allowsJson(attachment)) || ((MediaType.TEXT_HTML.isCompatibleWith(actual)
                || "xhtml+xml".equals(subtype)) && !allowsHtml(attachment));
    }

    private boolean allowsJson(Attachment attachment) {
        String type = attachment.fileType() == null ? "" : attachment.fileType().toLowerCase(Locale.ROOT);
        return attachment.fileName().toLowerCase(Locale.ROOT).endsWith(".json")
                || type.startsWith("application/json") || type.contains("+json");
    }

    private boolean allowsHtml(Attachment attachment) {
        String name = attachment.fileName().toLowerCase(Locale.ROOT);
        String type = attachment.fileType() == null ? "" : attachment.fileType().toLowerCase(Locale.ROOT);
        return name.endsWith(".html") || name.endsWith(".htm") || type.startsWith("text/html")
                || type.startsWith("application/xhtml+xml");
    }

    private void traceHeaders(HttpHeaders headers, CallerContext context) {
        if (context == null) return;
        if (!context.traceId().isBlank()) headers.set(CallerContextHeaders.TRACE_ID, context.traceId());
        if (!context.requestId().isBlank()) headers.set(CallerContextHeaders.REQUEST_ID, context.requestId());
        if (!context.runId().isBlank()) headers.set(CallerContextHeaders.RUN_ID, context.runId());
        if (!context.tenantId().isBlank()) headers.set(CallerContextHeaders.TENANT_ID, context.tenantId());
        if (!context.userId().isBlank()) headers.set(CallerContextHeaders.USER_ID, context.userId());
    }

    private ApiException httpFailure(int status) {
        return switch (status) {
            case 400, 422 -> new ApiException(400, "VALIDATION_FAILED", "MIMS 附件接口拒绝请求参数");
            case 401, 403 -> new ApiException(403, "PERMISSION_DENIED", "MIMS 附件接口拒绝访问");
            case 408, 504 -> new ApiException(504, "TIMEOUT", "MIMS 附件接口超时");
            case 413 -> tooLarge();
            case 429 -> new ApiException(429, "RATE_LIMITED", "MIMS 附件接口限流");
            default -> downstream("MIMS 附件接口 HTTP 状态异常：" + status);
        };
    }

    private ApiException tooLarge() {
        return new ApiException(413, "PAYLOAD_TOO_LARGE", "MIMS 附件超过 100 MiB 原件上限");
    }

    private ApiException downstream(String message) {
        return new ApiException(503, "DOWNSTREAM_UNAVAILABLE", message);
    }

    private Throwable standardFailure(Throwable error, String message) {
        if (error instanceof ApiException) return error;
        if (error instanceof DataBufferLimitException) return tooLarge();
        ApiException failure = error instanceof TimeoutException
                ? new ApiException(504, "TIMEOUT", message) : downstream(message);
        failure.initCause(error);
        return failure;
    }
}
