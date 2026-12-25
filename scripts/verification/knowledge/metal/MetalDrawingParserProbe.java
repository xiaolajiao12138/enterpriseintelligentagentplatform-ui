package com.shenzhenenergy.newplatform.knowledge.metal;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.shenzhenenergy.newplatform.capabilities.ModelService;
import com.shenzhenenergy.newplatform.core.ApiException;
import com.shenzhenenergy.newplatform.identity.Actor;
import com.shenzhenenergy.newplatform.identity.ExecutionScope;
import com.shenzhenenergy.newplatform.knowledge.metal.MetalDrawingParser.*;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import reactor.core.publisher.Flux;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/** 合成PDF/图片、真实模板与模型消息探针；模型替身只返回本地合成报告。 */
public final class MetalDrawingParserProbe {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final ExecutionScope SCOPE = new ExecutionScope(new Actor("synthetic", "合成身份", List.of(), List.of()),
            "metal-probe", "knowledge", Map.of("vision", Map.of("type", "MODEL", "publishedVersion", 2,
            "config", Map.of("capabilities", List.of("VISION"), "model", "synthetic-vision", "maxTokens", 16384))));
    private static int checks;

    public static void main(String[] args) throws Exception {
        Path fixtures = Path.of(args[0]);
        Files.createDirectories(fixtures);
        Path small = image(fixtures.resolve("source.bin"), 160, 120);
        Path large = image(fixtures.resolve("large.bin"), 3800, 600);
        Path pdf = pdf(fixtures.resolve("pages.pdf"));

        check("原模板摘要与原渲染规则逐字一致", () -> {
            equal("4f34cd9c31d9d9601c2f70d048d2cf4633a00bc2967ef70d533aee6d83a58dcf", DrawingPrompts.HASH);
            for (String type : List.of("region", "page")) {
                String raw = Files.readString(Path.of("server/src/main/resources/prompts/mims-drawing/v1/" + type + ".txt"));
                String expected = raw.replace("{{source_manifest}}", "来源±Φ").replace("{{image_manifest}}", "图片φ")
                        .replace("{{region_evidence}}", "区域×").replace("{{verification_evidence}}", "本次没有额外局部复核，不得声称已执行。")
                        .replace("{{regionId}}", "实际区域标识")
                        + (type.equals("page") ? "\n若实际页面完全空白，只输出[空白页]；不得将局部不清或没有文字的图纸当成空白页。" : "");
                equal(expected, DrawingPrompts.task(type, "来源±Φ", "图片φ", "区域×"));
            }
        });
        check("工程事实保留符号与章节页引用并排除第七章", () -> {
            var facts = DrawingReportSupport.facts(report("Φ２０±0.02 mm；φ≠Φ；α=30°；EL.+12.300"), 3);
            truth(!facts.isEmpty());
            truth(facts.stream().allMatch(s -> s.page() == 3 && s.location().startsWith("page:3#section:")));
            String text = facts.toString();
            truth(text.contains("Φ２０±0.02 mm；φ≠Φ；α=30°；EL.+12.300"));
            truth(!text.contains("仅第七章推测") && !text.contains("未知独立段落"));
        });
        check("未知表格单元格保持真实列对应", () -> {
            String table = "| 原始标注 | 起止对象 | 确定性 | 来源 |\n|---|---|---|---|\n| Φ２０±0.02 | 无法确认 | 图面标注 | P2-R1 |";
            truth(DrawingReportSupport.facts(report(table), 2).toString().contains(table));
        });
        check("缺章乱序与事实章节显式推测被拒绝", () -> {
            rejected("MODEL_OUTPUT_INVALID", () -> DrawingReportSupport.facts("## 1. 图纸整体概览\n截断", 1));
            rejected("MODEL_OUTPUT_INVALID", () -> DrawingReportSupport.facts(report("值").replace("## 2.", "## 3."), 1));
            rejected("MODEL_OUTPUT_INVALID", () -> DrawingReportSupport.facts(report("【推测】不得检索"), 1));
        });
        check("空白及仅未知七章报告为零事实", () -> {
            equal(List.of(), DrawingReportSupport.facts("[空白页]", 1));
            equal(List.of(), DrawingReportSupport.facts(unknownReport(), 1));
            equal(List.of(), DrawingReportSupport.facts(unknownReport().replace("## 1. 图纸整体概览\n", "## 1. 图纸整体概览\n【图面标注】标题栏\n"), 1));
        });
        check("TXT Markdown CSV按来源名直读且完全绕过模型", () -> {
            for (String suffix : List.of("TXT", "md", "csv")) {
                Path path = fixtures.resolve("text-" + suffix + ".bin");
                Files.writeString(path, "\uFEFFΦ２０±0.02\r\n原样,单位\r\n");
                MemoryReports saved = new MemoryReports();
                var result = new MetalDrawingParser(null, JSON).parse(path, "original." + suffix, null, null, null, source(path), saved);
                equal(Status.FACTS, result.status());
                equal("Φ２０±0.02\r\n原样,单位\r\n", result.segments().getFirst().text());
                truth(saved.pages.getFirst().directText());
                equal("", saved.pages.getFirst().key().visionModelId());
            }
        });
        check("空文本保留完整零事实报告", () -> {
            Path empty = fixtures.resolve("empty.bin"); Files.writeString(empty, "\n\t ");
            MemoryReports saved = new MemoryReports();
            var result = new MetalDrawingParser(null, JSON).parse(empty, "空白.txt", null, "", "", source(empty), saved);
            equal(Status.ZERO_FACTS, result.status()); equal(1, saved.pages.size()); equal("\n\t ", saved.pages.getFirst().markdown());
        });
        check("DWG不读取原件也不调用模型", () -> {
            var result = new MetalDrawingParser(null, JSON).parse(fixtures.resolve("不存在.dwg"), "原图.DWG", null,
                    null, null, new Source("k", "d", "f", 1, "not-read"), new MemoryReports());
            equal(Status.SKIPPED_DWG, result.status()); equal(0, result.pageCount());
        });
        check("单区域直接整页调用实际PNG及来源ID", () -> {
            FakeModels models = new FakeModels(); models.answers.add(report("P1-R1 标注Φ２０"));
            MemoryReports saved = new MemoryReports();
            var result = parse(models, small, "真实来源.png", saved);
            equal(Status.FACTS, result.status()); equal(1, models.calls.size()); equal(1, saved.pages.size());
            var page = saved.pages.getFirst(); equal("synthetic-vision", page.providerModel());
            equal(source(small), page.key().source()); equal("2", page.key().modelVersion());
            equal(DrawingPrompts.HASH, page.key().promptHash());
            equal(List.of("P1-OVERVIEW", "P1-R1"), page.images().stream().map(i -> i.region().id()).toList());
            assertImages(models.calls.getFirst());
            truth(task(models.calls.getFirst()).contains("真实来源.png"));
            equal(page, JSON.readValue(JSON.writeValueAsBytes(page), PageReport.class));
        });
        check("原件大图高清分区全覆盖并汇总实际图片及证据", () -> {
            FakeModels models = new FakeModels(); models.answers.add("P1-R1/P1-R2/P1-R3：合成区域原文Φ２０"); models.answers.add(report("合成整页Φ２０"));
            MemoryReports saved = new MemoryReports(); parse(models, large, "large.png", saved);
            equal(2, models.calls.size());
            truth(task(models.calls.getFirst()).startsWith("本次任务：区域证据提取。"));
            truth(task(models.calls.get(1)).contains("合成区域原文Φ２０"));
            equal(List.of("P1-R1", "P1-R2", "P1-R3"), saved.pages.getFirst().evidence().getFirst().regionIds());
            var regions = saved.pages.getFirst().images().stream().map(ImageReference::region).filter(r -> !r.id().endsWith("OVERVIEW")).toList();
            equal(3, regions.size()); equal(1800, regions.getFirst().pixelWidth());
            equal(3800, regions.getLast().pixelX() + regions.getLast().pixelWidth());
            for (var call : models.calls) assertImages(call);
        });
        check("PDF即使含文字层也逐页发送真实图像并保留全报告", () -> {
            FakeModels models = new FakeModels(); models.answers.add(report("第一页Φ２０")); models.answers.add(report("第二页Φ３０"));
            MemoryReports saved = new MemoryReports(); var result = parse(models, pdf, "原始图纸.pdf", saved);
            equal(2, result.pageCount()); equal(2, models.calls.size()); equal(2, saved.pages.size());
            truth(result.segments().stream().anyMatch(s -> s.page() == 1 && s.text().contains("第一页Φ２０")));
            truth(result.segments().stream().anyMatch(s -> s.page() == 2 && s.text().contains("第二页Φ３０")));
            equal(2, saved.pages.getFirst().pageCount());
            for (var call : models.calls) assertImages(call);
        });
        check("图像全文件零事实仍逐页持久化完整报告", () -> {
            FakeModels models = new FakeModels(); models.answers.add(unknownReport()); models.answers.add("[空白页]");
            MemoryReports saved = new MemoryReports(); var result = parse(models, pdf, "unknown.pdf", saved);
            equal(Status.ZERO_FACTS, result.status()); equal(List.of(), result.segments()); equal(2, saved.pages.size());
            equal(unknownReport(), saved.pages.getFirst().markdown()); equal("[空白页]", saved.pages.getLast().markdown());
        });
        check("部分页失败后复用同源同版本成功页", () -> {
            FakeModels models = new FakeModels(); models.answers.add(report("已保存第一页")); models.answers.add(new ApiException(502, "DOWNSTREAM_UNAVAILABLE", "合成失败"));
            MemoryReports saved = new MemoryReports();
            rejected("DOWNSTREAM_UNAVAILABLE", () -> parse(models, pdf, "resume.pdf", saved));
            equal(1, saved.pages.size());
            models.answers.add(report("补第二页"));
            equal(Status.FACTS, parse(models, pdf, "resume.pdf", saved).status());
            equal(3, models.calls.size()); equal(2, saved.pages.size());
        });
        check("无效完整输出先保留且重试可重新识读", () -> {
            FakeModels models = new FakeModels(); models.answers.add("## 1. 图纸整体概览\n截断的完整流正文");
            MemoryReports saved = new MemoryReports();
            rejected("MODEL_OUTPUT_INVALID", () -> parse(models, small, "invalid.png", saved));
            equal("INVALID_OUTPUT", saved.pages.getFirst().validationStatus());
            truth(saved.pages.getFirst().markdown().contains("截断的完整流正文"));
            models.answers.add(report("补足有效七章"));
            equal(Status.FACTS, parse(models, small, "invalid.png", saved).status()); equal(2, models.calls.size());
        });
        check("来源摘要及模型版本不符在模型调用前拒绝", () -> {
            FakeModels models = new FakeModels(); var parser = new MetalDrawingParser(models, JSON);
            rejected("METAL_SOURCE_CHANGED", () -> parser.parse(small, "source.png", SCOPE, "vision", "2",
                    new Source("knowledge", "d", "f", 1, "wrong"), new MemoryReports()));
            rejected("METAL_MODEL_VERSION_MISMATCH", () -> parser.parse(small, "source.png", SCOPE, "vision", "1", source(small), new MemoryReports()));
            equal(0, models.calls.size());
        });
        check("不支持格式明确失败不伪装零事实", () -> {
            Path unsupported = fixtures.resolve("unsupported.bin"); Files.writeString(unsupported, "not a PDF or image");
            rejected("UNSUPPORTED_METAL_FORMAT", () -> parse(new FakeModels(), unsupported, "未知.docx", new MemoryReports()));
        });
        check("报告存储失败不返回事实成功", () -> {
            FakeModels models = new FakeModels(); models.answers.add(report("保存失败"));
            rejected("SYNTHETIC_SAVE_FAILED", () -> new MetalDrawingParser(models, JSON).parse(small, "save.png", SCOPE, "vision", "2", source(small), new PageReportStore() {
                public Optional<PageReport> find(ReportKey key) { return Optional.empty(); }
                public void save(PageReport page) { throw new ApiException(503, "SYNTHETIC_SAVE_FAILED", "合成存储失败"); }
            }));
        });
        System.out.println("METAL_DRAWING_PARSER_PASSED checks=" + checks);
    }

    private static Result parse(FakeModels models, Path path, String filename, MemoryReports reports) throws Exception {
        return new MetalDrawingParser(models, JSON).parse(path, filename, SCOPE, "vision", "2", source(path), reports);
    }

    private static Source source(Path path) throws Exception {
        return new Source("knowledge", "document", "file", 1, DrawingPrompts.hash(Files.readAllBytes(path)));
    }

    private static String report(String fact) {
        return "## 1. 图纸整体概览\n【图面标注】图纸标题\n\n## 2. 完整外观描述\n【图形可确认】" + fact
                + "\n\n【无法确认】未知独立段落\n\n## 3. 各视图及对应关系\n【无法确认】未显示\n\n"
                + "## 4. 零部件与装配关系\n【无法确认】未显示\n\n## 5. 尺寸、标高与定位关系\n"
                + "【图面标注】" + fact + "\n\n## 6. 文字、表格与技术要求\n【无法确认】未显示\n\n"
                + "## 7. 未确认信息与重建边界\n【推测】仅第七章推测";
    }

    private static String unknownReport() {
        StringBuilder text = new StringBuilder();
        for (int i = 0; i < 7; i++) text.append("## ").append(i + 1).append(". ").append(DrawingPrompts.TITLES.get(i)).append("\n【无法确认】未显示\n\n");
        return text.toString();
    }

    private static String task(List<Map<String, Object>> messages) {
        var content = (List<?>) messages.get(1).get("content");
        return (String) ((Map<?, ?>) content.getFirst()).get("text");
    }

    private static void assertImages(List<Map<String, Object>> messages) throws Exception {
        equal(DrawingPrompts.SYSTEM, messages.getFirst().get("content"));
        var content = (List<?>) messages.get(1).get("content");
        truth(content.size() >= 5);
        for (int i = 1; i < content.size(); i += 2) {
            String id = (String) ((Map<?, ?>) content.get(i)).get("text");
            String url = (String) ((Map<?, ?>) ((Map<?, ?>) content.get(i + 1)).get("image_url")).get("url");
            byte[] png = Base64.getDecoder().decode(url.substring("data:image/png;base64,".length()));
            BufferedImage decoded = ImageIO.read(new ByteArrayInputStream(png));
            truth(decoded != null && decoded.getWidth() > 0 && decoded.getHeight() > 0);
            truth(task(messages).contains(id)); truth(task(messages).contains(DrawingPrompts.hash(png)));
            decoded.flush();
        }
    }

    private static Path image(Path path, int width, int height) throws Exception {
        var image = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
        var g = image.createGraphics(); g.setColor(Color.WHITE); g.fillRect(0, 0, width, height);
        g.setColor(Color.RED); g.fillRect(10, 20, width - 20, height - 40); g.dispose();
        ImageIO.write(image, "png", path.toFile()); image.flush(); return path;
    }

    private static Path pdf(Path path) throws Exception {
        try (var document = new PDDocument()) {
            for (int i = 1; i <= 2; i++) {
                var page = new PDPage(new PDRectangle(160, 120)); document.addPage(page);
                try (var content = new PDPageContentStream(document, page)) {
                    content.setNonStrokingColor(Color.RED); content.addRect(20, 20, 50, 40); content.fill();
                    content.beginText(); content.setFont(new PDType1Font(Standard14Fonts.FontName.HELVETICA), 12);
                    content.newLineAtOffset(20, 90); content.showText("Actual text layer page " + i); content.endText();
                }
            }
            document.save(path.toFile());
        }
        return path;
    }

    private static final class FakeModels extends ModelService {
        final List<Object> answers = new ArrayList<>();
        final List<List<Map<String, Object>>> calls = new ArrayList<>();
        FakeModels() { super(null, null, null, null, null); }
        @Override public Flux<String> chat(ExecutionScope scope, String modelId, List<Map<String, Object>> messages, boolean requireStop) {
            truth(requireStop);
            calls.add(messages); equal(SCOPE, scope); equal("vision", modelId);
            if (answers.isEmpty()) throw new AssertionError("发生未预期模型调用");
            Object answer = answers.removeFirst();
            if (answer instanceof Throwable failure) return Flux.error(failure);
            String text = answer.toString(); int half = text.length() / 2;
            return Flux.just(text.substring(0, half), text.substring(half));
        }
    }

    private static final class MemoryReports implements PageReportStore {
        final List<PageReport> pages = new ArrayList<>();
        final Map<ReportKey, PageReport> saved = new LinkedHashMap<>();
        public Optional<PageReport> find(ReportKey key) { return Optional.ofNullable(saved.get(key)); }
        public void save(PageReport page) { saved.put(page.key(), page); pages.add(page); }
    }

    private static void check(String name, Checked action) throws Exception {
        action.run(); checks++; System.out.println("PASS " + name);
    }
    private static void rejected(String code, Checked action) throws Exception {
        try { action.run(); throw new AssertionError("预期拒绝 " + code); }
        catch (ApiException expected) { equal(code, expected.code()); }
    }
    private static void truth(boolean condition) { if (!condition) throw new AssertionError("断言不成立"); }
    private static void equal(Object expected, Object actual) {
        if (!Objects.equals(expected, actual)) throw new AssertionError("expected=" + expected + " actual=" + actual);
    }
    @FunctionalInterface private interface Checked { void run() throws Exception; }
}
