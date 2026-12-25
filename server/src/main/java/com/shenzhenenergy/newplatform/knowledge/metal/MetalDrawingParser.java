package com.shenzhenenergy.newplatform.knowledge.metal;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.shenzhenenergy.newplatform.capabilities.ModelService;
import com.shenzhenenergy.newplatform.core.ApiException;
import com.shenzhenenergy.newplatform.identity.ExecutionScope;
import com.shenzhenenergy.newplatform.knowledge.KnowledgeTypes.Segment;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * 金属监督专用原件识读；不经过通用 Docling/OCR，也不建立独立向量写入链路。
 */
@Component
public class MetalDrawingParser {
    private static final String PIPELINE_VERSION = "mims-vision-v1";
    private static final Rendering RENDERING = new Rendering(2800, 200, 1800, 0.12, 5);
    private final ModelService models;
    private final ObjectMapper json;

    public MetalDrawingParser(ModelService models, ObjectMapper json) {
        this.models = models;
        this.json = json;
    }

    /**
     * 由既有索引任务在阻塞线程调用；每页先完成持久化，再输出事实段落。
     * 报告存储失败直接中止；ZERO_FACTS 为独立结果，调用方不得转入通用 OCR。
     */
    public Result parse(Path path, String originalFilename, ExecutionScope scope, String visionModelId,
                        String modelVersion, Source source, PageReportStore reports) throws IOException {
        Objects.requireNonNull(path);
        Objects.requireNonNull(originalFilename);
        Objects.requireNonNull(source);
        Objects.requireNonNull(reports);
        if (originalFilename.toLowerCase(Locale.ROOT).endsWith(".dwg")) {
            return new Result(Status.SKIPPED_DWG, List.of(), 0);
        }
        byte[] bytes = Files.readAllBytes(path);
        if (!DrawingPrompts.hash(bytes).equals(source.sourceHash())) {
            throw new ApiException(409, "METAL_SOURCE_CHANGED", "原件摘要已变化，不能混用页面识读结果");
        }
        String lower = originalFilename.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".txt") || lower.endsWith(".md") || lower.endsWith(".csv")) {
            String text = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString().replaceFirst("^\uFEFF", "");
            ReportKey key = new ReportKey(source, 1, "", "", DrawingPrompts.HASH);
            reports.save(new PageReport(key, originalFilename, 1, "", PIPELINE_VERSION, DrawingPrompts.VERSION,
                    RENDERING, true, text, DrawingPrompts.hash(text), "VALID", List.of(), List.of()));
            return new Result(text.isBlank() ? Status.ZERO_FACTS : Status.FACTS,
                    text.isBlank() ? List.of() : List.of(new Segment(1, "page:1", text)), 1);
        }
        Objects.requireNonNull(scope);
        Map<String, Object> model = scope.resources().get(visionModelId);
        if (model == null || modelVersion == null || modelVersion.isBlank()
                || !modelVersion.equals(String.valueOf(model.get("publishedVersion")))) {
            throw new ApiException(409, "METAL_MODEL_VERSION_MISMATCH", "视觉模型版本与本次执行快照不一致");
        }
        @SuppressWarnings("unchecked")
        Map<String, Object> config = (Map<String, Object>) model.get("config");
        String providerModel = Objects.toString(config.get("model"), "");
        List<Segment> facts = new ArrayList<>();
        try (var reader = new DrawingImagePreprocessor().open(bytes, originalFilename, RENDERING)) {
            if (reader.pageCount() <= 0) throw new ApiException(422, "DOCUMENT_PARSE_FAILED", "原件没有可读取页面");
            for (int page = 1; page <= reader.pageCount(); page++) {
                ReportKey key = new ReportKey(source, page, visionModelId, modelVersion, DrawingPrompts.HASH);
                Optional<PageReport> saved = reports.find(key);
                PageReport report;
                if (saved.isPresent() && "VALID".equals(saved.get().validationStatus())) {
                    report = saved.get();
                    if (!key.equals(report.key()) || !originalFilename.equals(report.originalFilename())
                            || reader.pageCount() != report.pageCount() || report.directText()
                            || !PIPELINE_VERSION.equals(report.pipelineVersion())
                            || !DrawingPrompts.VERSION.equals(report.promptVersion())
                            || !RENDERING.equals(report.rendering()) || !providerModel.equals(report.providerModel())
                            || !DrawingPrompts.hash(report.markdown()).equals(report.reportHash())) {
                        throw new ApiException(409, "METAL_REPORT_VERSION_MISMATCH", "保存的页面来源或识读版本与本次任务不一致");
                    }
                } else {
                    report = recognize(reader, key, originalFilename, scope, providerModel);
                    // 即使七章结构无效也保留完整原始报告；不会将无效内容写入向量。
                    reports.save(report);
                }
                facts.addAll(DrawingReportSupport.facts(report.markdown(), page));
            }
            return new Result(facts.isEmpty() ? Status.ZERO_FACTS : Status.FACTS, List.copyOf(facts), reader.pageCount());
        }
    }

    private PageReport recognize(DrawingImagePreprocessor.Reader reader, ReportKey key, String filename,
                                 ExecutionScope scope, String providerModel) throws IOException {
        int page = key.pageNumber();
        var overview = reader.overview(page);
        var regions = reader.regions(page);
        List<Evidence> evidence = new ArrayList<>();
        Map<String, ImageReference> references = new LinkedHashMap<>();
        references.put(overview.region().id(), reference(overview));
        int perBatch = RENDERING.imagesPerRequest() - 1;
        String sources = encode(Map.of("fileId", key.source().fileId(), "fileName", filename,
                "sourceHash", key.source().sourceHash(), "pageNumber", page, "pageCount", reader.pageCount()));
        if (regions.size() > 1) {
            for (int start = 0; start < regions.size(); start += perBatch) {
                var batch = regions.subList(start, Math.min(start + perBatch, regions.size()));
                var images = render(reader, overview, batch);
                images.forEach(image -> references.put(image.region().id(), reference(image)));
                String task = DrawingPrompts.task("region", sources, manifest(images), "");
                evidence.add(new Evidence(batch.stream().map(Region::id).toList(), call(scope, key.visionModelId(), task, images)));
            }
        }
        List<Region> selected = new ArrayList<>();
        for (int index = 0; index < Math.min(perBatch, regions.size()); index++) {
            int position = Math.min(regions.size() - 1, index * regions.size() / Math.min(perBatch, regions.size()));
            selected.add(regions.get(position));
        }
        var images = render(reader, overview, selected);
        images.forEach(image -> references.put(image.region().id(), reference(image)));
        String task = DrawingPrompts.task("page", sources, manifest(images), encode(evidence));
        String markdown = call(scope, key.visionModelId(), task, images);
        String validation = "VALID";
        try {
            DrawingReportSupport.sections(markdown);
        } catch (ApiException invalid) {
            validation = "INVALID_OUTPUT";
        }
        return new PageReport(key, filename, reader.pageCount(), providerModel, PIPELINE_VERSION,
                DrawingPrompts.VERSION, RENDERING, false, markdown, DrawingPrompts.hash(markdown), validation,
                List.copyOf(evidence), List.copyOf(references.values()));
    }

    private String call(ExecutionScope scope, String modelId, String task, List<DrawingImagePreprocessor.Image> images) {
        if (images.stream().mapToLong(image -> image.bytes().length).sum() > 64L * 1024 * 1024) {
            throw new ApiException(413, "PAYLOAD_TOO_LARGE", "当前视觉请求图像超出字节预算");
        }
        List<Map<String, Object>> content = new ArrayList<>();
        content.add(Map.of("type", "text", "text", task));
        for (var image : images) {
            content.add(Map.of("type", "text", "text", image.region().id()));
            content.add(Map.of("type", "image_url", "image_url", Map.of("url",
                    "data:image/png;base64," + Base64.getEncoder().encodeToString(image.bytes()))));
        }
        String response = models.chat(scope, modelId, List.of(Map.of("role", "system", "content", DrawingPrompts.SYSTEM),
                        Map.of("role", "user", "content", content)), true)
                .collect(StringBuilder::new, StringBuilder::append).map(StringBuilder::toString).block();
        if (response == null || response.isBlank())
            throw new ApiException(502, "MODEL_OUTPUT_INVALID", "图纸视觉模型没有返回报告正文");
        return response;
    }

    private List<DrawingImagePreprocessor.Image> render(DrawingImagePreprocessor.Reader reader,
                                                        DrawingImagePreprocessor.Image overview, List<Region> regions) throws IOException {
        List<DrawingImagePreprocessor.Image> result = new ArrayList<>();
        result.add(overview);
        for (Region region : regions) result.add(reader.render(region));
        return result;
    }

    private String manifest(List<DrawingImagePreprocessor.Image> images) {
        return encode(images.stream().map(this::reference).toList());
    }

    private ImageReference reference(DrawingImagePreprocessor.Image image) {
        return new ImageReference(image.region(), image.sha256());
    }

    private String encode(Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (JsonProcessingException error) {
            throw new IllegalStateException("图纸来源信息编码失败");
        }
    }

    public enum Status {FACTS, ZERO_FACTS, SKIPPED_DWG}

    /**
     * 实现方使用独立短事务保存；只有保存成功才能推进页面完成状态。
     */
    public interface PageReportStore {
        Optional<PageReport> find(ReportKey key);

        void save(PageReport report);
    }

    public record Result(Status status, List<Segment> segments, int pageCount) {
    }

    /**
     * 来自持久化文档版本的服务端身份，不接收客户端构造的归属。
     */
    public record Source(String resourceId, String documentId, String fileId, long sourceVersion, String sourceHash) {
    }

    /**
     * 页报告缓存按原件、文档版本、页码、视觉模型版本和提示词摘要隔离。
     */
    public record ReportKey(Source source, int pageNumber, String visionModelId, String modelVersion,
                            String promptHash) {
    }

    /**
     * 继承原渲染预算；不把凭证或模型连接配置保存进报告。
     */
    public record Rendering(int overviewMaxEdge, int regionDpi, int regionMaxEdge, double overlapRatio,
                            int imagesPerRequest) {
    }

    /**
     * bbox 是旋转规范化后左上角原点的 0—1 坐标，pixel 字段对应实际高清画布。
     */
    public record Region(String id, int pageNumber, double x, double y, double width, double height,
                         int pixelX, int pixelY, int pixelWidth, int pixelHeight) {
    }

    public record Evidence(List<String> regionIds, String markdown) {
    }

    public record ImageReference(Region region, String sha256) {
    }

    /**
     * 保存完整报告和证据，不重复保存图片 Base64；可从原件和 bbox 重新渲染。
     */
    public record PageReport(ReportKey key, String originalFilename, int pageCount, String providerModel,
                             String pipelineVersion, String promptVersion, Rendering rendering, boolean directText,
                             String markdown, String reportHash, String validationStatus,
                             List<Evidence> evidence, List<ImageReference> images) {
    }
}
