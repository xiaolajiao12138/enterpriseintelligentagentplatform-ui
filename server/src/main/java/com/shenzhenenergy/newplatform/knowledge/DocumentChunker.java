package com.shenzhenenergy.newplatform.knowledge;

import com.shenzhenenergy.newplatform.core.ApiException;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * 确定性文本分块；所有来源范围均相对于原始Segment，不跨页拼接正文。
 */
public final class DocumentChunker {
    private static final Pattern PARAGRAPH = Pattern.compile("(?:\\r\\n|[\\n\\r\\u2028\\u2029])[\\t ]*(?:(?:\\r\\n|[\\n\\r\\u2028\\u2029])[\\t ]*)*");
    private static final Pattern SENTENCE = Pattern.compile("(?:[。！？!?；;]+|\\.(?=\\s|$))[”’\"'）)】]*[\\t ]*");
    private static final Pattern MARKDOWN = Pattern.compile("^ {0,3}(#{1,6})[\\t ]+\\S.*$");
    private static final Pattern CHINESE = Pattern.compile("^第[〇零一二三四五六七八九十百千万两0-9]+([章节篇部卷])(?:[\\t ]*.*)$");
    private static final Pattern CHINESE_NUMBER = Pattern.compile("^([一二三四五六七八九十百]+)、[\\t ]*(\\S.*)$");
    private static final Pattern CHINESE_NESTED = Pattern.compile("^[（(][一二三四五六七八九十百]+[）)][\\t ]*(\\S.*)$");
    private static final Pattern DECIMAL = Pattern.compile("^([1-9][0-9]*(?:\\.[1-9][0-9]*){1,5})[.、]?[\\t ]+(\\S.*)$");
    private static final Pattern NUMBER = Pattern.compile("^[1-9][0-9]*[.、]?[\\t ]+(\\S.*)$");
    private static final Pattern BODY_PUNCTUATION = Pattern.compile("[。！？!?；;，,]");
    private DocumentChunker() {
    }

    /**
     * 兼容旧缺省策略；仅接受准确策略字符串和整数Number，章节模式使用有效零重叠。
     */
    public static Settings settings(Map<String, Object> config) {
        Object rawStrategy = config.get("chunkStrategy");
        if (rawStrategy != null && !(rawStrategy instanceof String)) throw invalid("切片策略须为字符串");
        String name = rawStrategy == null ? "" : ((String) rawStrategy).strip();
        Strategy strategy;
        try {
            strategy = name.isEmpty() ? Strategy.GENERAL : Strategy.valueOf(name);
        } catch (IllegalArgumentException e) {
            throw invalid("不支持的切片策略，仅支持GENERAL、RECURSIVE、HEADING、PARENT_CHILD");
        }
        int size = integer(config, "chunkSize", 1000);
        int overlap = integer(config, "chunkOverlap", 150);
        int parentSize = integer(config, "parentChunkSize", 4000);
        if (size < 64 || size > 16000 || overlap < 0 || overlap > 15999
                || strategy != Strategy.HEADING && overlap >= size)
            throw invalid("切片大小须在64至16000间，重叠须为非负整数且小于切片大小");
        if (parentSize < 64 || parentSize > 16000)
            throw invalid("父块长度须为64至16000间的整数");
        if (strategy == Strategy.PARENT_CHILD && parentSize <= size)
            throw invalid("父块长度必须大于子块长度");
        return new Settings(strategy, size, strategy == Strategy.HEADING ? 0 : overlap,
                strategy == Strategy.PARENT_CHILD ? parentSize : 0);
    }

    private static int integer(Map<String, Object> config, String key, int fallback) {
        Object value = config.get(key);
        if (value == null) return fallback;
        if (!(value instanceof Number)) throw invalid(key + "须为整数数字");
        try {
            return new BigDecimal(value.toString()).intValueExact();
        } catch (NumberFormatException | ArithmeticException e) {
            throw invalid(key + "须为整数且不超过允许范围");
        }
    }

    private static ApiException invalid(String message) {
        return new ApiException(400, "VALIDATION_FAILED", message);
    }

    /**
     * GENERAL保持历史窗口完全一致；其他模式保留原文全部字符及可追溯来源位置。
     */
    public static List<KnowledgeTypes.Segment> split(List<KnowledgeTypes.Segment> segments, Settings settings) {
        if (settings.strategy() == Strategy.PARENT_CHILD)
            return plan(segments, settings).stream().filter(part -> !part.parent()).map(Part::segment).toList();
        List<KnowledgeTypes.Segment> result = new ArrayList<>();
        List<Heading> hierarchy = new ArrayList<>();
        for (var segment : segments) {
            if (settings.strategy() == Strategy.GENERAL) {
                for (int start = 0; start < segment.text().length(); start += settings.size() - settings.overlap()) {
                    int end = Math.min(segment.text().length(), start + settings.size());
                    result.add(slice(segment, start, end, ""));
                    if (end == segment.text().length()) break;
                }
            } else if (settings.strategy() == Strategy.HEADING) {
                headings(segment, settings.size(), hierarchy, result);
            } else {
                recursive(segment, 0, segment.text().length(), settings.size(), settings.overlap(), "", "", result);
            }
        }
        return List.copyOf(result);
    }

    /**
     * 父块无重叠，子块只在所属父块内递归切分；索引可据此仅向量化子块。
     */
    public static List<Part> plan(List<KnowledgeTypes.Segment> segments, Settings settings) {
        if (settings.strategy() != Strategy.PARENT_CHILD)
            return split(segments, settings).stream().map(segment -> new Part(segment, null, false)).toList();
        List<Part> result = new ArrayList<>();
        Settings parents = new Settings(Strategy.RECURSIVE, settings.parentSize(), 0);
        Settings children = new Settings(Strategy.RECURSIVE, settings.size(), settings.overlap());
        for (var parent : split(segments, parents)) {
            int parentOrdinal = result.size();
            result.add(new Part(parent, null, true));
            for (var child : split(List.of(parent), children)) result.add(new Part(child, parentOrdinal, false));
        }
        return List.copyOf(result);
    }

    private static KnowledgeTypes.Segment slice(KnowledgeTypes.Segment source, int start, int end, String prefix) {
        return new KnowledgeTypes.Segment(source.page(), source.location() + ":chars:" + start + "-" + end,
                prefix + source.text().substring(start, end));
    }

    /**
     * 先按段落，再按句子，最后硬长度；重叠尽量从完整段/句开始，最多使用约定字符数。
     */
    private static void recursive(KnowledgeTypes.Segment source, int from, int to, int size, int overlap,
                                  String firstPrefix, String continuationPrefix, List<KnowledgeTypes.Segment> output) {
        String text = source.text();
        List<Integer> paragraphs = boundaries(PARAGRAPH, text, from, to);
        List<Integer> sentences = boundaries(SENTENCE, text, from, to);
        int covered = from;
        for (int start = from; start < to; ) {
            String prefix = start == from ? firstPrefix : continuationPrefix;
            int limit = Math.min(to, start + size - prefix.length());
            int end = limit == to ? to : lastBoundary(paragraphs, covered, limit);
            if (end <= covered) end = lastBoundary(sentences, covered, limit);
            if (end <= covered) end = safeEnd(text, limit);
            // 极大重叠遇到UTF-16代理对时，跳过没有新增正文的同一窗口。
            if (end <= covered) {
                start++;
                if (start < to && Character.isLowSurrogate(text.charAt(start))) start++;
                continue;
            }
            output.add(slice(source, start, end, prefix));
            covered = end;
            if (end == to) break;
            int next = end;
            if (overlap > 0) {
                int minimum = Math.max(start + 1, end - overlap);
                next = firstBoundary(paragraphs, minimum, end);
                if (next == end) next = firstBoundary(sentences, minimum, end);
                if (next == end) next = minimum;
                if (next < text.length() && Character.isLowSurrogate(text.charAt(next))) next++;
            }
            start = next;
        }
    }

    private static List<Integer> boundaries(Pattern pattern, String text, int from, int to) {
        List<Integer> result = new ArrayList<>();
        var matcher = pattern.matcher(text).region(from, to);
        while (matcher.find()) result.add(matcher.end());
        return result;
    }

    private static int lastBoundary(List<Integer> boundaries, int start, int limit) {
        int index = Collections.binarySearch(boundaries, limit);
        if (index < 0) index = -index - 2;
        return index >= 0 && boundaries.get(index) > start ? boundaries.get(index) : start;
    }

    private static int firstBoundary(List<Integer> boundaries, int minimum, int end) {
        int index = Collections.binarySearch(boundaries, minimum);
        if (index < 0) index = -index - 1;
        return index < boundaries.size() && boundaries.get(index) < end ? boundaries.get(index) : end;
    }

    private static int safeEnd(String text, int end) {
        return end > 0 && end < text.length() && Character.isHighSurrogate(text.charAt(end - 1))
                && Character.isLowSurrogate(text.charAt(end)) ? end - 1 : end;
    }

    /**
     * 同一个层级栈可延续至下一页，正文窗口仍只在当前Segment内切分。
     */
    private static void headings(KnowledgeTypes.Segment source, int size, List<Heading> hierarchy,
                                 List<KnowledgeTypes.Segment> output) {
        List<Line> lines = new ArrayList<>();
        var matcher = Pattern.compile("[^\\r\\n]*(?:\\r\\n|\\r|\\n|$)").matcher(source.text());
        while (matcher.find())
            if (matcher.start() < matcher.end()) lines.add(new Line(matcher.start(), matcher.group().stripTrailing()));
        int sectionStart = 0;
        boolean startsWithHeading = false;
        for (int index = 0; index < lines.size(); index++) {
            Line line = lines.get(index);
            boolean isolated = (index == 0 || lines.get(index - 1).text().isBlank())
                    && (index == lines.size() - 1 || lines.get(index + 1).text().isBlank());
            Heading heading = heading(line.text(), isolated);
            if (heading == null) continue;
            section(source, sectionStart, line.start(), size, hierarchy, startsWithHeading, output);
            hierarchy.removeIf(previous -> previous.level() >= heading.level());
            hierarchy.add(heading);
            sectionStart = line.start();
            startsWithHeading = true;
        }
        section(source, sectionStart, source.text().length(), size, hierarchy, startsWithHeading, output);
    }

    private static Heading heading(String raw, boolean isolated) {
        String text = raw.strip();
        var markdown = MARKDOWN.matcher(raw);
        if (markdown.matches()) return new Heading(markdown.group(1).length(), text);
        var chinese = CHINESE.matcher(text);
        if (text.length() <= 120 && chinese.matches() && !BODY_PUNCTUATION.matcher(text).find())
            return new Heading("节".equals(chinese.group(1)) ? 2 : 1, text);
        if (text.length() > 80 || BODY_PUNCTUATION.matcher(text).find()) return null;
        var decimal = DECIMAL.matcher(text);
        if (decimal.matches()) return new Heading(decimal.group(1).split("\\.").length, text);
        if (!isolated) return null;
        if (CHINESE_NUMBER.matcher(text).matches() || NUMBER.matcher(text).matches()) return new Heading(1, text);
        if (CHINESE_NESTED.matcher(text).matches()) return new Heading(2, text);
        return null;
    }

    private static void section(KnowledgeTypes.Segment source, int start, int end, int size, List<Heading> hierarchy,
                                boolean startsWithHeading, List<KnowledgeTypes.Segment> output) {
        if (start == end) return;
        // 至少给原文留出一半窗口；极长标题仅裁剪重复上下文，原始标题仍作为正文完整切分。
        String continuation = context(hierarchy, hierarchy.size(), size / 2);
        String first = startsWithHeading ? context(hierarchy, hierarchy.size() - 1, size / 2) : continuation;
        recursive(source, start, end, size, 0, first, continuation, output);
    }

    private static String context(List<Heading> hierarchy, int count, int budget) {
        StringBuilder result = new StringBuilder();
        for (int index = count - 1; index >= 0 && result.length() < budget; index--) {
            String heading = hierarchy.get(index).text();
            int remaining = budget - result.length() - 1;
            int end = safeEnd(heading, Math.min(heading.length(), Math.max(remaining, 0)));
            if (end > 0) result.insert(0, heading.substring(0, end) + "\n");
        }
        return result.toString();
    }

    public enum Strategy {GENERAL, RECURSIVE, HEADING, PARENT_CHILD}

    /**
     * size/overlap使用Java字符数；由settings在配置入口校验一次。
     */
    public record Settings(Strategy strategy, int size, int overlap, int parentSize) {
        public Settings(Strategy strategy, int size, int overlap) {
            this(strategy, size, overlap, strategy == Strategy.PARENT_CHILD ? 4000 : 0);
        }
    }

    /**
     * parentOrdinal引用同一计划中的父块下标；普通策略不产生父子元数据。
     */
    public record Part(KnowledgeTypes.Segment segment, Integer parentOrdinal, boolean parent) {
    }

    private record Heading(int level, String text) {
    }

    private record Line(int start, String text) {
    }
}
