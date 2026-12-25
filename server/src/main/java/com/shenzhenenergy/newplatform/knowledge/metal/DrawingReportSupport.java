package com.shenzhenenergy.newplatform.knowledge.metal;

import com.shenzhenenergy.newplatform.core.ApiException;
import com.shenzhenenergy.newplatform.knowledge.KnowledgeTypes.Segment;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.regex.Pattern;

/**
 * 沿用原七章报告校验和工程事实筛选，不归一化数字、单位或工程符号。
 */
final class DrawingReportSupport {
    private static final Pattern HEADING = Pattern.compile("(?m)^##[ \\t]+([1-7])[.．、][ \\t]+([^\\r\\n]+)$");

    private DrawingReportSupport() {
    }

    /**
     * 缺章、乱序和前六章的显式推测均不能成为完整工程报告。
     */
    static List<Section> sections(String report) {
        if ("[空白页]".equals(report.trim())) return List.of();
        var matcher = HEADING.matcher(report);
        List<Integer> starts = new ArrayList<>();
        List<Integer> ends = new ArrayList<>();
        int expected = 1;
        while (matcher.find()) {
            int number = Integer.parseInt(matcher.group(1));
            if (number != expected || !DrawingPrompts.TITLES.get(number - 1).equals(matcher.group(2).trim())) {
                throw invalid("图纸报告章节不符合七章约定");
            }
            starts.add(matcher.start());
            ends.add(matcher.end());
            expected++;
        }
        if (expected != 8) throw invalid("图纸报告缺少完整七章，可能被截断");
        List<Section> result = new ArrayList<>();
        for (int index = 0; index < 7; index++) {
            String body = report.substring(ends.get(index), index == 6 ? report.length() : starts.get(index + 1)).trim();
            if (index < 6 && body.contains("【推测】")) throw invalid("图纸事实章节包含推测，应单独放在第七章");
            result.add(new Section(index + 1, DrawingPrompts.TITLES.get(index), body));
        }
        return List.copyOf(result);
    }

    /**
     * 只输出有工程依据的报告事实；后续沿用平台同一分块链路。
     */
    static List<Segment> facts(String report, int page) {
        List<Section> sections = sections(report);
        boolean substance = sections.stream().filter(section -> section.number >= 2 && section.number <= 6)
                .anyMatch(section -> section.body.contains("【图面标注】") || section.body.contains("【图形可确认】")
                        || section.body.lines().anyMatch(line -> line.contains("|")
                        && (line.contains("图面标注") || line.contains("图形可确认"))));
        if (!substance) return List.of();
        List<Segment> result = new ArrayList<>();
        for (Section section : sections) {
            if (section.number == 7 || section.body.isBlank()) continue;
            // 保留表格未知单元格的列对应，仅剔除没有事实的独立未知段落。
            String fact = Arrays.stream(section.body.split("\\n[ \\t]*\\n"))
                    .filter(part -> !part.stripLeading().startsWith("【无法确认】")
                            || part.contains("【图面标注】") || part.contains("【图形可确认】") || part.contains("|"))
                    .reduce((left, right) -> left + "\n\n" + right).orElse("");
            if (!fact.isBlank()) result.add(new Segment(page, "page:" + page + "#section:" + section.number,
                    "## " + section.number + ". " + section.title + "\n\n" + fact));
        }
        return List.copyOf(result);
    }

    private static ApiException invalid(String message) {
        return new ApiException(502, "MODEL_OUTPUT_INVALID", message);
    }

    record Section(int number, String title, String body) {
    }
}
