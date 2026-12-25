package com.shenzhenenergy.newplatform.knowledge;

import com.shenzhenenergy.newplatform.core.ApiException;
import com.shenzhenenergy.newplatform.core.PageRequest;
import com.shenzhenenergy.newplatform.identity.Actor;
import com.shenzhenenergy.newplatform.identity.IdentityService;
import com.shenzhenenergy.newplatform.knowledge.storage.MaterializedFile;
import com.shenzhenenergy.newplatform.operations.ManagementAudit;
import com.shenzhenenergy.newplatform.operations.OperationAudit;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import org.springframework.core.ResolvableType;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.codec.ResourceHttpMessageWriter;
import org.springframework.http.codec.multipart.FilePart;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.util.HtmlUtils;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.regex.Pattern;

/** 文件、知识空间和个人记忆入口；所有数据库及解析工作隔离到有界线程池。 */
@RestController
@RequestMapping("/api")
@Validated
public class KnowledgeController {
    private final IdentityService identity;
    private final FileService files;
    private final KnowledgeService knowledge;
    private final MemoryService memories;
    private final DocumentParser parser;
    private final KnowledgePolicyService policies;
    private final ManagementAudit managementAudit;

    /** 复用统一服务端身份和领域服务，HTTP 请求不能自选 ownerId。 */
    public KnowledgeController(IdentityService identity, FileService files, KnowledgeService knowledge,
                               MemoryService memories, DocumentParser parser, KnowledgePolicyService policies, ManagementAudit managementAudit) {
        this.identity = identity;
        this.files = files;
        this.knowledge = knowledge;
        this.memories = memories;
        this.parser = parser;
        this.policies = policies;
        this.managementAudit = managementAudit;
    }

    /**
     * 只返回当前用户有USE的已发布固定策略资源；策略不存在时列表为空。
     */
    @GetMapping("/knowledge-policies")
    public Mono<List<Map<String, Object>>> policies(ServerWebExchange exchange) {
        return blocking(() -> policies.options(identity.require(exchange)));
    }

    /**
     * 项目策略创建页的候选查询；不返回投资平台凭证或完整授权列表。
     */
    @GetMapping("/knowledge-policies/projects")
    public Mono<Map<String, Object>> policyProjects(ServerWebExchange exchange, @RequestParam String policyResourceId) {
        return blocking(() -> {
            var candidates = policies.projects(identity.require(exchange), policyResourceId);
            return Map.of("projectIds", candidates.authorization().allowedProjectIds(),
                    "projects", candidates.projects(),
                    "evaluatedAt", candidates.authorization().evaluatedAt().toString());
        });
    }

    /** 上传请求只接受浏览器明确选择的 multipart 文件。 */
    @PostMapping(value = "/files", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public Mono<Map<String, Object>> upload(ServerWebExchange exchange, @RequestPart("file") FilePart part,
                                            @RequestParam(required = false) String relativePath) {
        return blocking(() -> identity.require(exchange)).flatMap(actor ->
                DataBufferUtils.join(part.content(), (int) Math.min(Integer.MAX_VALUE, files.maxBytes()))
                        .onErrorResume(org.springframework.core.io.buffer.DataBufferLimitException.class,
                                error -> blocking(() -> managementAudit.record(actor, "FILE_UPLOADED", "FILE", "", () -> {
                                    throw new ApiException(413, "VALIDATION_FAILED", "文件超过平台上传限制");
                                })))
                        .map(buffer -> {
                    try { byte[] bytes = new byte[buffer.readableByteCount()]; buffer.read(bytes); return bytes; }
                    finally { DataBufferUtils.release(buffer); }
                        }).flatMap(bytes -> blocking(() -> managementAudit.record(actor, "FILE_UPLOADED", "FILE", "",
                                () -> files.upload(actor, part.filename(), bytes, relativePath),
                                result -> new OperationAudit.Target("FILE", String.valueOf(result.get("id")), null, null, null, null)))));
    }

    /** 列出当前用户附件及真实成果。 */
    @GetMapping("/files")
    public Mono<Object> files(ServerWebExchange exchange, @RequestParam(required = false) Integer page,
                              @RequestParam(required = false) Integer pageSize, @RequestParam(required = false) String q,
                              @RequestParam(required = false) String status, @RequestParam(required = false) String directoryPath) {
        return blocking(() -> files.list(identity.require(exchange), PageRequest.optional(page, pageSize), q, status, directoryPath));
    }

    /** 下载前校验独立原文权限，S3读取副本在响应结束、异常或取消后释放。 */
    @GetMapping("/files/{id}/download")
    public Mono<Void> download(ServerWebExchange exchange, @PathVariable String id) {
        return streamFile(exchange, id, false);
    }

    /** HTML在隔离源中保留样式和页内交互，PDF/媒体按原格式响应，Office等显示解析文字。 */
    @GetMapping("/files/{id}/preview")
    public Mono<Void> preview(ServerWebExchange exchange, @PathVariable String id) {
        return streamFile(exchange, id, true);
    }

    /** 加入知识空间是显式共享操作，上传本身不会自动共享。 */
    @PostMapping("/knowledge-spaces/{id}/documents")
    public Mono<Map<String, Object>> addDocument(ServerWebExchange exchange, @PathVariable String id,
                                               @Valid @RequestBody FileInput input) {
        return blocking(() -> {
            Actor actor = identity.require(exchange);
            return managementAudit.record(actor, "KNOWLEDGE_DOCUMENT_ADDED", "KNOWLEDGE_DOCUMENT", "",
                    () -> knowledge.addDocument(actor, id, input.fileId(), null),
                    result -> new OperationAudit.Target("KNOWLEDGE_DOCUMENT", String.valueOf(result.get("id")), null, null, null, null));
        });
    }

    /** 为同一文档显式提交新原文版本。 */
    @PostMapping("/knowledge-spaces/{id}/documents/{documentId}/versions")
    public Mono<Map<String, Object>> version(ServerWebExchange exchange, @PathVariable String id,
                                            @PathVariable String documentId, @Valid @RequestBody FileInput input) {
        return blocking(() -> audited(exchange, "KNOWLEDGE_DOCUMENT_VERSION_ADDED", "KNOWLEDGE_DOCUMENT", documentId,
                actor -> knowledge.addDocument(actor, id, input.fileId(), documentId)));
    }

    /** 查看知识空间内文档的真实解析与索引状态。 */
    @GetMapping("/knowledge-spaces/{id}/documents")
    public Mono<Object> documents(ServerWebExchange exchange, @PathVariable String id,
                                   @RequestParam(required = false) Integer page, @RequestParam(required = false) Integer pageSize,
                                   @RequestParam(required = false) String q, @RequestParam(required = false) String keyword,
                                   @RequestParam(required = false) String status, @RequestParam(required = false) String sort) {
        return blocking(() -> knowledge.documents(identity.require(exchange), id, PageRequest.optional(page, pageSize), q, keyword, status, sort));
    }

    /** 查看基于实际活动代际的文档、片段、向量覆盖和配置不匹配统计，不返回原文。 */
    @GetMapping("/knowledge-spaces/{id}/statistics")
    public Mono<Map<String, Object>> statistics(ServerWebExchange exchange, @PathVariable String id) {
        return blocking(() -> knowledge.statistics(identity.require(exchange), id));
    }

    /** 显示对应来源版本的切片和页码。 */
    @GetMapping("/knowledge-spaces/{id}/documents/{documentId}/chunks")
    public Mono<Object> chunks(ServerWebExchange exchange, @PathVariable String id, @PathVariable String documentId,
                                @RequestParam(required = false) Integer page, @RequestParam(required = false) Integer pageSize,
                                @RequestParam(required = false) String q, @RequestParam(required = false) String keyword) {
        return blocking(() -> audited(exchange, "KNOWLEDGE_DOCUMENT_CHUNKS_READ", "KNOWLEDGE_DOCUMENT", documentId,
                actor -> knowledge.chunks(actor, id, documentId, PageRequest.optional(page, pageSize), q, keyword)));
    }

    /** 原文版本使用固定文件引用，不能由模型伪造来源版本。 */
    @GetMapping("/knowledge-spaces/{id}/documents/{documentId}/versions")
    public Mono<Object> documentVersions(ServerWebExchange exchange, @PathVariable String id, @PathVariable String documentId,
                                         @RequestParam(required = false) Integer page, @RequestParam(required = false) Integer pageSize,
                                         @RequestParam(required = false) String q, @RequestParam(required = false) String status) {
        return blocking(() -> knowledge.documentVersions(identity.require(exchange), id, documentId, PageRequest.optional(page, pageSize), q, status));
    }

    /** 删除文档立即停止召回，外部索引清理以任务形式可追踪。 */
    @DeleteMapping("/knowledge-spaces/{id}/documents/{documentId}")
    public Mono<Map<String, Object>> deleteDocument(ServerWebExchange exchange, @PathVariable String id, @PathVariable String documentId) {
        return blocking(() -> audited(exchange, "KNOWLEDGE_DOCUMENT_DELETED", "KNOWLEDGE_DOCUMENT", documentId,
                actor -> {
                    knowledge.deleteDocument(actor, id, documentId);
                    return Map.of("deleted", true);
                }));
    }

    /** 显式重试文档入库失败。 */
    @PostMapping("/knowledge-spaces/{id}/documents/{documentId}/retry")
    public Mono<Map<String, Object>> retry(ServerWebExchange exchange, @PathVariable String id, @PathVariable String documentId) {
        return blocking(() -> audited(exchange, "KNOWLEDGE_DOCUMENT_RETRY_REQUESTED", "KNOWLEDGE_DOCUMENT", documentId,
                actor -> knowledge.retryDocument(actor, id, documentId)));
    }

    /** 为知识空间创建新的索引代际并返回对应任务。 */
    @PostMapping("/knowledge-spaces/{id}/rebuild")
    public Mono<Map<String, Object>> rebuild(ServerWebExchange exchange, @PathVariable String id) {
        return blocking(() -> audited(exchange, "KNOWLEDGE_REBUILD_REQUESTED", "KNOWLEDGE", id,
                actor -> knowledge.rebuild(actor, id)));
    }

    /** 真实向量召回或明确标记的关键词检索，不伪造语义索引成功。 */
    @PostMapping("/knowledge-spaces/{id}/search")
    public Mono<Map<String, Object>> search(ServerWebExchange exchange, @PathVariable String id,
                                          @Valid @RequestBody SearchInput input) {
        return blocking(() -> audited(exchange, "KNOWLEDGE_SEARCHED", "KNOWLEDGE", id,
                actor -> knowledge.search(actor, id, input.query(), input.topK() == null ? 8 : input.topK())));
    }

    /** 查询当前用户或独立获权空间的处理任务。 */
    @GetMapping("/jobs")
    public Mono<Object> jobs(ServerWebExchange exchange, @RequestParam(required = false) String resourceId,
                              @RequestParam(required = false) Integer page, @RequestParam(required = false) Integer pageSize,
                              @RequestParam(required = false) String q, @RequestParam(required = false) String kind,
                              @RequestParam(required = false) String status) {
        return blocking(() -> knowledge.jobs(identity.require(exchange), resourceId, PageRequest.optional(page, pageSize), q, kind, status));
    }

    /** 重试可恢复的知识任务，资源权限仍按当前状态检查。 */
    @PostMapping("/jobs/{id}/retry")
    public Mono<Map<String, Object>> retryJob(ServerWebExchange exchange, @PathVariable String id) {
        return blocking(() -> audited(exchange, "KNOWLEDGE_JOB_RETRY_REQUESTED", "KNOWLEDGE_JOB", id,
                actor -> knowledge.retryJob(actor, id)));
    }

    /** 读取当前用户的个人长期记忆。 */
    @GetMapping("/memories")
    public Mono<Object> memories(ServerWebExchange exchange, @RequestParam(required = false) Integer page,
                                  @RequestParam(required = false) Integer pageSize, @RequestParam(required = false) String q,
                                  @RequestParam(required = false) String keyword, @RequestParam(required = false) String tag,
                                  @RequestParam(required = false) String status) {
        return blocking(() -> memories.list(identity.require(exchange), PageRequest.optional(page, pageSize), q, keyword, tag, status));
    }

    /** 按服务器身份召回个人记忆；query与topK复用检索参数校验，默认返回五条。 */
    @PostMapping("/memories/recall")
    public Mono<Map<String, Object>> recallMemory(ServerWebExchange exchange, @Valid @RequestBody SearchInput input) {
        return blocking(() -> memories.recall(identity.require(exchange), input.query(), input.topK() == null ? 5 : input.topK()));
    }

    /** 保存用户明确指定的记忆正文和标签。 */
    @PostMapping("/memories")
    public Mono<Map<String, Object>> createMemory(ServerWebExchange exchange, @Valid @RequestBody MemoryInput input) {
        return blocking(() -> memories.create(identity.require(exchange), input.data()));
    }

    /** 更正个人记忆，不允许修改其他用户的记忆。 */
    @PutMapping("/memories/{id}")
    public Mono<Map<String, Object>> updateMemory(ServerWebExchange exchange, @PathVariable String id, @Valid @RequestBody MemoryInput input) {
        return blocking(() -> memories.update(identity.require(exchange), id, input.data()));
    }

    /** 遗忘后立即清空正文和标签，向量清理保留独立任务。 */
    @DeleteMapping("/memories/{id}")
    public Mono<Map<String, Object>> forget(ServerWebExchange exchange, @PathVariable String id) {
        return blocking(() -> { memories.forget(identity.require(exchange), id); return Map.of("forgotten", true); });
    }

    /** 查看个人向量删除和索引任务，不暴露后台凭证引用。 */
    @GetMapping("/memories/jobs")
    public Mono<Object> memoryJobs(ServerWebExchange exchange, @RequestParam(required = false) Integer page,
                                    @RequestParam(required = false) Integer pageSize, @RequestParam(required = false) String q,
                                    @RequestParam(required = false) String kind, @RequestParam(required = false) String status) {
        return blocking(() -> memories.jobs(identity.require(exchange), PageRequest.optional(page, pageSize), q, kind, status));
    }

    private Mono<Void> streamFile(ServerWebExchange exchange, String id, boolean preview) {
        Actor actor = identity.require(exchange);
        // usingWhen覆盖获取句柄后但响应体尚未订阅的取消窗口，不能只在body.doFinally里删除副本。
        return Mono.usingWhen(blocking(() -> managementAudit.record(actor,
                                preview ? "FILE_PREVIEW_OPENED" : "FILE_DOWNLOAD_OPENED", "FILE", id, () -> files.openReadable(actor, id))),
                source -> blocking(() -> fileResponse(actor, id, preview, source.path())).flatMap(entity -> {
                    exchange.getResponse().getHeaders().putAll(entity.getHeaders());
                    if (entity.getBody() instanceof Resource resource) {
                        // 复用WebFlux原生资源写出器，保留音视频Range请求和文件流式响应语义。
                        return new ResourceHttpMessageWriter().write(Mono.just(resource), null,
                                ResolvableType.forClass(Resource.class), entity.getHeaders().getContentType(),
                                exchange.getRequest(), exchange.getResponse(), Map.of());
                    }
                    byte[] text = entity.getBody() instanceof byte[] bytes ? bytes
                            : String.valueOf(entity.getBody()).getBytes(StandardCharsets.UTF_8);
                    return exchange.getResponse().writeWith(Mono.just(exchange.getResponse().bufferFactory().wrap(text)));
                }), KnowledgeController::releaseFile,
                (source, failure) -> releaseFile(source), KnowledgeController::releaseFile)
                // boundedElastic中的获取任务被取消时，尚未交给usingWhen的句柄也必须释放。
                .doOnDiscard(MaterializedFile.class, MaterializedFile::close);
    }

    private static Mono<Void> releaseFile(MaterializedFile source) {
        return Mono.fromRunnable(source::close).subscribeOn(Schedulers.boundedElastic()).then();
    }

    private ResponseEntity<Object> fileResponse(Actor actor, String id, boolean preview, java.nio.file.Path path) {
        var entry = files.entry(id);
        String mime = entry.mimeType();
        MediaType contentType;
        try { contentType = MediaType.parseMediaType(mime); }
        catch (IllegalArgumentException ignored) { contentType = MediaType.APPLICATION_OCTET_STREAM; }
        boolean html = MediaType.TEXT_HTML.isCompatibleWith(contentType);
        boolean htmlPreview = preview && html;
        HttpHeaders headers = new HttpHeaders();
        headers.set("X-Content-Type-Options", "nosniff"); headers.set("Content-Security-Policy", "sandbox; default-src 'none'");
        if (htmlPreview) {
            // HTML保留原文与内嵌交互；不授予同源身份，默认禁止网络子资源和fetch/XHR。
            headers.set("Content-Security-Policy", "sandbox allow-scripts; default-src 'none'; "
                    + "style-src 'unsafe-inline'; script-src 'unsafe-inline'; img-src data: blob:; "
                    + "font-src data:; base-uri 'none'; form-action 'none'");
        }
        headers.setCacheControl("private, no-store");
        headers.setContentDisposition((preview ? ContentDisposition.inline() : ContentDisposition.attachment())
                .filename(String.valueOf(files.publicEntry(entry).get("name")), StandardCharsets.UTF_8).build());
        boolean binaryPreview = mime.equals("application/pdf") || mime.startsWith("image/") && !mime.contains("svg")
                || mime.startsWith("audio/") || mime.startsWith("video/");
        if (preview && !binaryPreview && !htmlPreview) {
            String text = parser.parse(path).stream().map(KnowledgeTypes.Segment::text).collect(java.util.stream.Collectors.joining("\n\n"));
            headers.setContentType(new MediaType("text", "plain", StandardCharsets.UTF_8));
            return ResponseEntity.ok().headers(headers).body(text.isBlank() ? "此文件无可解析文字，扫描件或图片需要配置OCR/视觉模型。" : text);
        }
        if (html) {
            final byte[] source;
            try { source = Files.readAllBytes(path); }
            catch (IOException error) { throw new ApiException(500, "FILE_READ_FAILED", "无法读取HTML文件"); }
            // 生成物默认UTF-8；上传HTML保留BOM、MIME或meta声明的编码，避免注入水印时破坏中文。
            Charset charset = contentType.getCharset();
            if (source.length >= 3 && source[0] == (byte) 0xef && source[1] == (byte) 0xbb && source[2] == (byte) 0xbf)
                charset = StandardCharsets.UTF_8;
            else if (source.length >= 2 && source[0] == (byte) 0xff && source[1] == (byte) 0xfe)
                charset = StandardCharsets.UTF_16LE;
            else if (source.length >= 2 && source[0] == (byte) 0xfe && source[1] == (byte) 0xff)
                charset = StandardCharsets.UTF_16BE;
            else if (charset == null) {
                var meta = Pattern.compile("(?is)<meta\\b[^>]*\\bcharset\\s*=\\s*[\"']?\\s*([a-zA-Z0-9][a-zA-Z0-9._:-]*)")
                        .matcher(new String(source, 0, Math.min(source.length, 4096), StandardCharsets.ISO_8859_1));
                charset = meta.find() && Charset.isSupported(meta.group(1)) ? Charset.forName(meta.group(1)) : StandardCharsets.UTF_8;
            }
            String document = new String(source, charset);
            String content = HtmlUtils.htmlEscape(actor.displayName() + "  "
                    + ZonedDateTime.now(ZoneId.of("Asia/Shanghai")).format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")));
            String watermark = "<style id=\"newplatform-html-watermark-style\">"
                    + "#newplatform-html-watermark{position:fixed;inset:-30%;display:grid;"
                    + "grid-template-columns:repeat(8,180px);grid-auto-rows:110px;column-gap:48px;row-gap:32px;align-content:center;"
                    + "justify-content:center;pointer-events:none;user-select:none;z-index:2147483647;overflow:hidden;"
                    + "transform:rotate(-28deg);transform-origin:center;}"
                    + "#newplatform-html-watermark span{color:rgba(95,112,135,.16);pointer-events:none;"
                    + "font:400 15px/1.4 Arial,sans-serif;letter-spacing:0;white-space:pre-wrap;text-align:center;}"
                    + "</style><div id=\"newplatform-html-watermark\" aria-hidden=\"true\">"
                    + ("<span>" + content + "</span>").repeat(64) + "</div>";
            int bodyEnd = document.toLowerCase(Locale.ROOT).lastIndexOf("</body>");
            String marked = bodyEnd < 0 ? document + watermark
                    : document.substring(0, bodyEnd) + watermark + document.substring(bodyEnd);
            byte[] bytes = marked.getBytes(charset);
            headers.setContentType(new MediaType(contentType, charset));
            headers.setContentLength(bytes.length);
            return ResponseEntity.ok().headers(headers).body(bytes);
        }
        headers.setContentType(contentType);
        headers.setContentLength(entry.size());
        return ResponseEntity.ok().headers(headers).body(new FileSystemResource(path));
    }

    private static <T> Mono<T> blocking(Callable<T> action) { return Mono.fromCallable(action).subscribeOn(Schedulers.boundedElastic()); }

    private <T> T audited(ServerWebExchange exchange, String action, String type, String id,
                          java.util.function.Function<Actor, T> work) {
        Actor actor = identity.require(exchange);
        return managementAudit.record(actor, action, type, id, () -> work.apply(actor));
    }

    /** 加入或更新知识文档的唯一文件引用。 */
    public record FileInput(@NotBlank String fileId) { }

    /** 检索参数在 HTTP 入口明确校验，默认返回八条。 */
    public record SearchInput(@NotBlank String query, @Min(1) @Max(50) Integer topK) { }

    /** 个人记忆的显式写入字段，不接收用户身份。 */
    public record MemoryInput(@NotBlank String content, List<String> tags) {
        /** 转换已校验的请求内容，缺省标签为空列表。 */
        public Map<String, Object> data() { return Map.of("content", content, "tags", tags == null ? List.of() : tags); }
    }
}
