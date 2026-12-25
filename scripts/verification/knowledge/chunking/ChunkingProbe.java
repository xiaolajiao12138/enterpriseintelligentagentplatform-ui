package com.shenzhenenergy.newplatform.knowledge;

import com.shenzhenenergy.newplatform.core.ApiException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.regex.Pattern;

/** 无数据库/模型的行为探针；--legacy由脚本编译旧index算法适配器，复现行为RED。 */
public final class ChunkingProbe {
    private static int passed, failed;
    private static final Pattern LOCATION = Pattern.compile(":chars:(\\d+)-(\\d+)$");

    public static void main(String[] args) {
        check("默认及空白策略兼容GENERAL", () -> {
            equal(new DocumentChunker.Settings(DocumentChunker.Strategy.GENERAL, 1000, 150), DocumentChunker.settings(Map.of()));
            equal(DocumentChunker.Strategy.GENERAL, DocumentChunker.settings(Map.of("chunkStrategy", "  ")).strategy());
        });
        check("显式null等同省略并保留默认", () -> {
            var config = new java.util.HashMap<String, Object>();
            config.put("chunkStrategy", null); config.put("chunkSize", null); config.put("chunkOverlap", null);
            equal(new DocumentChunker.Settings(DocumentChunker.Strategy.GENERAL, 1000, 150), DocumentChunker.settings(config));
            equal(3, config.size());
        });
        check("支持的策略可显式执行", () -> {
            for (var strategy : DocumentChunker.Strategy.values())
                equal(strategy, DocumentChunker.settings(Map.of("chunkStrategy", strategy.name())).strategy());
            equal(DocumentChunker.Strategy.RECURSIVE, DocumentChunker.settings(Map.of("chunkStrategy", " RECURSIVE ")).strategy());
        });
        check("未知策略拒绝且不静默回退", () -> rejected(Map.of("chunkStrategy", "CUSTOM")));
        check("非字符串策略即使toString合法也拒绝", () -> rejected(Map.of("chunkStrategy", DocumentChunker.Strategy.GENERAL)));
        check("其他非字符串策略均为真实400", () -> {
            for (Object value : List.of(true, 1, List.of("GENERAL"), Map.of("strategy", "GENERAL")))
                rejected(Map.of("chunkStrategy", value));
        });
        check("小写策略不得自动归一化", () -> {
            for (String strategy : List.of("general", "recursive", "heading", " Recursive "))
                rejected(Map.of("chunkStrategy", strategy));
        });
        check("长度数字字符串1000拒绝", () -> rejected(Map.of("chunkSize", "1000")));
        check("长度空字符串拒绝", () -> rejected(Map.of("chunkSize", "")));
        check("长度空白字符串拒绝", () -> rejected(Map.of("chunkSize", "   ")));
        check("重叠数字字符串150拒绝", () -> rejected(Map.of("chunkOverlap", "150")));
        check("重叠空字符串拒绝", () -> rejected(Map.of("chunkOverlap", "")));
        check("重叠空白字符串拒绝", () -> rejected(Map.of("chunkOverlap", "   ")));
        check("小数长度拒绝而非截断", () -> rejected(Map.of("chunkSize", 1000.5)));
        check("小数重叠拒绝而非截断", () -> rejected(Map.of("chunkOverlap", 150.5)));
        check("非有限数字统一返回真实400", () -> {
            for (Number value : List.of(Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY,
                    Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY)) {
                rejected(Map.of("chunkSize", value)); rejected(Map.of("chunkOverlap", value));
            }
        });
        check("整数Number子类型保留精确值", () -> {
            for (Number value : List.of(1000, 1000L, new java.math.BigInteger("1000"), new java.math.BigDecimal("1000")))
                equal(1000, DocumentChunker.settings(Map.of("chunkSize", value)).size());
        });
        check("整数上下界及非法类型", () -> {
            for (Object value : List.of(63, 16001, 4294968296L, true, "abc")) rejected(Map.of("chunkSize", value));
            for (Object value : List.of(-1, 1000, "NaN", 4294967296L)) rejected(Map.of("chunkOverlap", value));
            equal(64, DocumentChunker.settings(Map.of("chunkSize", 64, "chunkOverlap", 0)).size());
            equal(16000, DocumentChunker.settings(Map.of("chunkSize", 16000)).size());
            equal(999, DocumentChunker.settings(Map.of("chunkOverlap", 999)).overlap());
        });
        check("HEADING忽略保留的合法重叠值且不改配置", () -> {
            var config = Map.<String, Object>of("chunkStrategy", "HEADING", "chunkSize", 64, "chunkOverlap", 150);
            equal(0, DocumentChunker.settings(config).overlap());
            equal(150, config.get("chunkOverlap"));
            rejected(Map.of("chunkStrategy", "HEADING", "chunkOverlap", -1));
            rejected(Map.of("chunkStrategy", "HEADING", "chunkOverlap", 16000));
            rejected(Map.of("chunkStrategy", "HEADING", "chunkOverlap", 0.5));
        });
        check("GENERAL逐片兼容旧索引及真实位置", () -> {
            Random random = new Random(20261105);
            for (int i = 0; i < 120; i++) {
                int size = 64 + random.nextInt(180), overlap = random.nextInt(size);
                List<KnowledgeTypes.Segment> input = List.of(segment(1, "甲".repeat(random.nextInt(900))),
                        segment(2, ""), new KnowledgeTypes.Segment(null, "section:1", "A\r\nB😀 ".repeat(random.nextInt(80))));
                equal(legacy(input, size, overlap), split(input, DocumentChunker.Strategy.GENERAL, size, overlap));
            }
        });
        check("RECURSIVE优先完整段落", () -> {
            String first = "甲".repeat(38) + "\n\n", second = "乙".repeat(38) + "\n\n";
            var chunks = split(List.of(segment(1, first + second)), DocumentChunker.Strategy.RECURSIVE, 64, 0);
            equal(first, chunks.getFirst().text());
            equal(second, chunks.get(1).text());
        });
        check("RECURSIVE支持中文句末与闭引号", () -> {
            String sentence = "他说：“" + "甲".repeat(30) + "。”";
            var chunks = split(List.of(segment(1, sentence.repeat(4))), DocumentChunker.Strategy.RECURSIVE, 64, 0);
            equal(sentence, chunks.getFirst().text());
            sourceCoverage(List.of(segment(1, sentence.repeat(4))), chunks, 64, true);
        });
        check("RECURSIVE短重叠保留完整句子", () -> {
            String text = ("甲".repeat(30) + "。" + "乙".repeat(30) + "。").repeat(5);
            var chunks = split(List.of(segment(1, text)), DocumentChunker.Strategy.RECURSIVE, 70, 35);
            equal("乙".repeat(30) + "。", text.substring(offset(chunks.get(1), 1), offset(chunks.getFirst(), 2)));
            sourceCoverage(List.of(segment(1, text)), chunks, 70, false);
        });
        check("RECURSIVE无分隔长文本硬切不丢字符", () -> {
            var input = List.of(segment(1, "甲😀乙".repeat(151)));
            sourceCoverage(input, split(input, DocumentChunker.Strategy.RECURSIVE, 65, 0), 65, true);
        });
        check("RECURSIVE空白CRLF与标点全保留", () -> {
            var input = List.of(segment(1, "  前导\r\n\r\n正文。\t\n\n尾部   ".repeat(30)));
            sourceCoverage(input, split(input, DocumentChunker.Strategy.RECURSIVE, 64, 0), 64, true);
        });
        check("极大重叠仍严格推进且不跨页", () -> {
            var input = List.of(segment(3, "甲。\n".repeat(70)), segment(4, "乙😀".repeat(40)));
            sourceCoverage(input, split(input, DocumentChunker.Strategy.RECURSIVE, 64, 63), 64, false);
        });
        check("递归混合分隔符与重叠组合保持来源连续", () -> {
            Random random = new Random(20261106);
            List<String> atoms = List.of("正文", "😀", "。”", "！？", ". ", "\n\n", "\r\n", "\t", "  ");
            for (int scenario = 0; scenario < 80; scenario++) {
                StringBuilder text = new StringBuilder();
                for (int i = 0; i < 250; i++) text.append(atoms.get(random.nextInt(atoms.size())));
                int size = 64 + random.nextInt(120), overlap = random.nextInt(size);
                var input = List.of(segment(1, text.toString()));
                sourceCoverage(input, split(input, DocumentChunker.Strategy.RECURSIVE, size, overlap), size, overlap == 0);
            }
        });
        check("HEADING隔离章节并保留父标题层级", () -> {
            var input = List.of(segment(1, "# 集团规程\n引言\n\n## 安全生产\n" + "安全要求。".repeat(15)
                    + "\n\n## 财务管理\n" + "财务要求。".repeat(15)));
            var chunks = split(input, DocumentChunker.Strategy.HEADING, 80, 23);
            truth(chunks.stream().noneMatch(c -> c.text().contains("安全要求") && c.text().contains("财务要求")), "不同章节正文混在同片");
            truth(chunks.stream().filter(c -> c.text().contains("安全要求")).allMatch(c -> c.text().contains("集团规程") && c.text().contains("安全生产")), "缺少父/本节标题");
            truth(chunks.stream().filter(c -> c.text().contains("财务要求")).allMatch(c -> c.text().contains("集团规程") && !c.text().contains("安全生产")), "兄弟标题上下文未清理");
            headingCoverage(input, chunks, 80);
        });
        check("HEADING中文章节及常见分级编号", () -> {
            for (String[] headings : List.of(new String[]{"第一章 总则", "第二章 安全"},
                    new String[]{"一、总则", "二、安全"}, new String[]{"1.1 总则", "1.2 安全"}, new String[]{"1. 总则", "2. 安全"})) {
                var input = List.of(segment(1, headings[0] + "\n\n甲段\n\n" + headings[1] + "\n\n乙段"));
                var chunks = split(input, DocumentChunker.Strategy.HEADING, 1000, 150);
                truth(chunks.size() >= 2, "未识别标题 " + headings[0]);
                truth(chunks.stream().noneMatch(c -> c.text().contains("甲段") && c.text().contains("乙段")), "章节未隔离");
                headingCoverage(input, chunks, 1000);
            }
        });
        check("普通编号句子不得伪造章节", () -> {
            var input = List.of(segment(1, "1. 请按时记录设备运行状态。\n2. 发现异常需要报告值班人员。\n3. 结束后整理记录。"));
            equal(split(input, DocumentChunker.Strategy.RECURSIVE, 1000, 0), split(input, DocumentChunker.Strategy.HEADING, 1000, 150));
        });
        check("无标题章节模式明确退回递归且有效重叠为零", () -> {
            var input = List.of(segment(1, "甲".repeat(40) + "\n\n" + "乙".repeat(70)));
            equal(split(input, DocumentChunker.Strategy.RECURSIVE, 64, 0), split(input, DocumentChunker.Strategy.HEADING, 64, 50));
        });
        check("标题上下文跨页延续但来源页码不伪造", () -> {
            var input = List.of(segment(7, "# 集团制度\n## 安全生产\n第一页说明"), segment(8, "续页要求。".repeat(22)),
                    segment(9, "## 财务管理\n财务内容"));
            var chunks = split(input, DocumentChunker.Strategy.HEADING, 80, 30);
            truth(chunks.stream().filter(c -> c.page() == 8).allMatch(c -> c.text().contains("集团制度") && c.text().contains("安全生产")), "续页丢失层级");
            truth(chunks.stream().filter(c -> c.page() == 9).allMatch(c -> !c.text().contains("安全生产")), "续页错误继承兄弟章节");
            headingCoverage(input, chunks, 80);
        });
        check("超长标题及深层上下文仍不丢正文且遵守总长度", () -> {
            String text = "# " + "长标题😀".repeat(30) + "\n## 二级\n### 三级\n" + "正文😀。".repeat(30);
            var input = List.of(segment(1, text));
            headingCoverage(input, split(input, DocumentChunker.Strategy.HEADING, 64, 0), 64);
        });
        check("空文档和无内容页无需生成虚假切片", () -> {
            for (var strategy : DocumentChunker.Strategy.values()) equal(List.of(), split(List.of(segment(1, "")), strategy, 64, 0));
        });
        System.out.printf("CHUNKING_PROBE pass=%d fail=%d%n", passed, failed);
        if (failed != 0) System.exit(1);
    }

    private static void check(String name, Runnable task) {
        try { task.run(); passed++; System.out.println("PASS " + name); }
        catch (AssertionError | ApiException e) { failed++; System.out.println("FAIL " + name + " => " + e.getMessage()); }
    }
    private static void rejected(Map<String, Object> config) {
        try { DocumentChunker.settings(config); throw new AssertionError("expected HTTP400, accepted " + config); }
        catch (ApiException e) { equal(400, e.status()); equal("VALIDATION_FAILED", e.code()); }
    }
    private static KnowledgeTypes.Segment segment(int page, String text) { return new KnowledgeTypes.Segment(page, "page:" + page, text); }
    private static List<KnowledgeTypes.Segment> split(List<KnowledgeTypes.Segment> input, DocumentChunker.Strategy strategy, int size, int overlap) {
        return DocumentChunker.split(input, new DocumentChunker.Settings(strategy, size, overlap));
    }
    private static List<KnowledgeTypes.Segment> legacy(List<KnowledgeTypes.Segment> input, int size, int overlap) {
        List<KnowledgeTypes.Segment> result = new ArrayList<>();
        for (var segment : input) for (int start = 0; start < segment.text().length(); start += size - overlap) {
            int end = Math.min(segment.text().length(), start + size);
            result.add(new KnowledgeTypes.Segment(segment.page(), segment.location() + ":chars:" + start + "-" + end, segment.text().substring(start, end)));
            if (end == segment.text().length()) break;
        }
        return result;
    }
    private static int offset(KnowledgeTypes.Segment chunk, int group) {
        var matcher = LOCATION.matcher(chunk.location()); truth(matcher.find(), "缺少来源范围 " + chunk.location());
        return Integer.parseInt(matcher.group(group));
    }
    private static void sourceCoverage(List<KnowledgeTypes.Segment> input, List<KnowledgeTypes.Segment> chunks, int size, boolean exact) {
        for (var source : input) {
            int covered = 0, previousStart = -1;
            for (var chunk : chunks) if (java.util.Objects.equals(chunk.page(), source.page())) {
                int start = offset(chunk, 1), end = offset(chunk, 2);
                truth(chunk.location().startsWith(source.location() + ":chars:"), "来源位置错误");
                truth(start <= covered && start > previousStart && end > covered,
                        "范围未推进或正文缺失 " + chunk.location() + " covered=" + covered + " previousStart=" + previousStart);
                if (exact) equal(covered, start);
                equal(source.text().substring(start, end), chunk.text());
                truth(chunk.text().length() <= size, "超过长度");
                truth(!Character.isLowSurrogate(chunk.text().charAt(0)) && !Character.isHighSurrogate(chunk.text().charAt(chunk.text().length() - 1)), "拆开了Unicode代理对");
                covered = end; previousStart = start;
            }
            equal(source.text().length(), covered);
        }
    }
    private static void headingCoverage(List<KnowledgeTypes.Segment> input, List<KnowledgeTypes.Segment> chunks, int size) {
        for (var source : input) {
            int covered = 0;
            for (var chunk : chunks) if (java.util.Objects.equals(chunk.page(), source.page())) {
                int start = offset(chunk, 1), end = offset(chunk, 2);
                equal(covered, start);
                truth(end > start && chunk.text().length() <= size, "空片或标题上下文超过总长度");
                truth(chunk.text().endsWith(source.text().substring(start, end)), "标题上下文之外的正文不匹配原文");
                truth(chunk.location().startsWith(source.location() + ":chars:"), "来源位置错误");
                truth(!Character.isLowSurrogate(source.text().charAt(start)) && !Character.isHighSurrogate(source.text().charAt(end - 1)), "章节拆开了Unicode代理对");
                covered = end;
            }
            equal(source.text().length(), covered);
        }
    }
    private static void equal(Object expected, Object actual) { if (!java.util.Objects.equals(expected, actual)) throw new AssertionError("expected=" + expected + " actual=" + actual); }
    private static void truth(boolean value, String message) { if (!value) throw new AssertionError(message); }
}
