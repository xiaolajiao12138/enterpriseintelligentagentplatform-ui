package com.shenzhenenergy.newplatform.knowledge;

import com.shenzhenenergy.newplatform.core.ApiException;

import java.lang.reflect.InvocationTargetException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 真实分块算法的父子关系、正文覆盖与旧策略回归，无外部服务。 */
public final class ParentChildChunkingProbe {
    private static int checks;

    public static void main(String[] args) throws Exception {
        DocumentChunker.Settings defaults;
        try { defaults = DocumentChunker.settings(Map.of("chunkStrategy", "PARENT_CHILD")); }
        catch (ApiException error) { throw new AssertionError("父子策略必须接受合法的缺省参数", error); }
        check("父子策略使用1000字符子块和150字符重叠", defaults.size() == 1000 && defaults.overlap() == 150);
        check("默认父块长度为4000", parentSize(defaults) == 4000);
        check("缺省策略仍为General", DocumentChunker.settings(Map.of()).strategy() == DocumentChunker.Strategy.GENERAL);

        String text = "第一节 内容说明。\n\n" + "这是连续的正文段落，用于检查上下文和精确检索。".repeat(18)
                + "\n\n第二节 其他信息。" + "完整保留父块正文。".repeat(20);
        var source = new KnowledgeTypes.Segment(7, "page:7", text);
        var settings = DocumentChunker.settings(Map.of("chunkStrategy", "PARENT_CHILD", "chunkSize", 96,
                "chunkOverlap", 20, "parentChunkSize", 256));
        List<Part> parts = plan(List.of(source), settings);
        check("长正文生成多个父块", parts.stream().filter(Part::parent).count() > 1);
        check("每个父块都具有子块", parts.stream().filter(Part::parent).allMatch(parent -> {
            int index = parts.indexOf(parent);
            return parts.stream().anyMatch(part -> Integer.valueOf(index).equals(part.parentOrdinal()));
        }));
        check("父块顺序拼接完整还原原始正文", parts.stream().filter(Part::parent)
                .map(part -> part.segment().text()).reduce("", String::concat).equals(text));
        check("父块和子块均保留真实页码", parts.stream().allMatch(part -> Integer.valueOf(7).equals(part.segment().page())));
        check("父块长度不超过配置", parts.stream().filter(Part::parent).allMatch(part -> part.segment().text().length() <= 256));
        check("子块长度不超过配置", parts.stream().filter(part -> !part.parent()).allMatch(part -> part.segment().text().length() <= 96));
        check("父块没有上级引用", parts.stream().filter(Part::parent).allMatch(part -> part.parentOrdinal() == null));
        for (int ordinal = 0; ordinal < parts.size(); ordinal++) {
            Part part = parts.get(ordinal);
            if (part.parent()) continue;
            check("子块" + ordinal + "只引用前面的父块", part.parentOrdinal() != null
                    && part.parentOrdinal() < ordinal && parts.get(part.parentOrdinal()).parent());
            Part parent = parts.get(part.parentOrdinal());
            check("子块" + ordinal + "正文完全位于对应父块中", parent.segment().text().contains(part.segment().text()));
            check("子块" + ordinal + "位置可追溯到对应父块", part.segment().location().startsWith(parent.segment().location() + ":chars:"));
        }
        for (int ordinal = 0; ordinal < parts.size(); ordinal++) {
            Part parent = parts.get(ordinal);
            if (!parent.parent()) continue;
            final int parentOrdinal = ordinal;
            List<Part> children = parts.stream().filter(part -> Integer.valueOf(parentOrdinal).equals(part.parentOrdinal())).toList();
            boolean[] covered = new boolean[parent.segment().text().length()];
            for (Part child : children) {
                String range = child.segment().location().substring(child.segment().location().lastIndexOf(":chars:") + 7);
                String[] offsets = range.split("-");
                int start = Integer.parseInt(offsets[0]), end = Integer.parseInt(offsets[1]);
                check("子位置与父正文切片一致", parent.segment().text().substring(start, end).equals(child.segment().text()));
                for (int position = start; position < end; position++) covered[position] = true;
            }
            boolean complete = true;
            for (boolean character : covered) complete &= character;
            check("父块" + ordinal + "的正文全部被子块覆盖", complete);
        }
        check("相同输入产生稳定的父子计划", parts.equals(plan(List.of(source), settings)));

        var pages = plan(List.of(new KnowledgeTypes.Segment(1, "page:1", "甲".repeat(180)),
                new KnowledgeTypes.Segment(2, "page:2", "乙".repeat(180))), settings);
        check("父子块不跨解析页合并", pages.stream().allMatch(part -> !(part.segment().text().contains("甲") && part.segment().text().contains("乙"))));
        check("不同页的子块关联本页父块", pages.stream().filter(part -> !part.parent()).allMatch(part ->
                part.segment().page().equals(pages.get(part.parentOrdinal()).segment().page())));
        check("空文档不生成空父块", plan(List.of(new KnowledgeTypes.Segment(null, "text", "")), settings).isEmpty());
        var shortPlan = plan(List.of(new KnowledgeTypes.Segment(null, "text", "短文本")), settings);
        check("短文本生成一父一子且正文完整", shortPlan.size() == 2 && shortPlan.get(0).parent()
                && Integer.valueOf(0).equals(shortPlan.get(1).parentOrdinal())
                && shortPlan.get(0).segment().text().equals(shortPlan.get(1).segment().text()));

        String unicode = "😀🙂汉字。".repeat(100);
        var unicodePlan = plan(List.of(new KnowledgeTypes.Segment(null, "unicode", unicode)), settings);
        check("父子切片不截断UTF16代理对", unicodePlan.stream().allMatch(part -> {
            String value = part.segment().text();
            return !Character.isLowSurrogate(value.charAt(0)) && !Character.isHighSurrogate(value.charAt(value.length() - 1));
        }));
        check("Unicode父块仍完整覆盖正文", unicodePlan.stream().filter(Part::parent)
                .map(part -> part.segment().text()).reduce("", String::concat).equals(unicode));

        invalid("父长度必须大于子长度", Map.of("chunkStrategy", "PARENT_CHILD", "chunkSize", 256, "parentChunkSize", 256));
        invalid("父长度不能小于子长度", Map.of("chunkStrategy", "PARENT_CHILD", "chunkSize", 512, "parentChunkSize", 256));
        invalid("父长度不能是字符串", Map.of("chunkStrategy", "PARENT_CHILD", "parentChunkSize", "4000"));
        invalid("父长度不能是小数", Map.of("chunkStrategy", "PARENT_CHILD", "parentChunkSize", 4000.5));
        invalid("父长度不能超上限", Map.of("chunkStrategy", "PARENT_CHILD", "parentChunkSize", 16001));
        invalid("父长度不能低于下限", Map.of("chunkStrategy", "PARENT_CHILD", "parentChunkSize", 63));
        invalid("子重叠不能等于子长度", Map.of("chunkStrategy", "PARENT_CHILD", "chunkSize", 64, "chunkOverlap", 64));
        invalid("非父子策略也拒绝显式非法父长度", Map.of("chunkStrategy", "RECURSIVE", "parentChunkSize", "bad"));
        Map<String, Object> explicitNull = new LinkedHashMap<>();
        explicitNull.put("chunkStrategy", "PARENT_CHILD"); explicitNull.put("parentChunkSize", null);
        check("null父长度按默认解释", parentSize(DocumentChunker.settings(explicitNull)) == 4000);
        for (String strategy : List.of("GENERAL", "RECURSIVE", "HEADING")) {
            var previous = DocumentChunker.settings(Map.of("chunkStrategy", strategy, "chunkSize", 96, "chunkOverlap", 20));
            var unchanged = plan(List.of(source), previous);
            check(strategy + "计划不生成父子元数据", unchanged.stream().allMatch(part -> !part.parent() && part.parentOrdinal() == null));
            check(strategy + "仍与原split结果完全相同", unchanged.stream().map(Part::segment).toList().equals(DocumentChunker.split(List.of(source), previous)));
        }
        System.out.println("PARENT_CHILD_CHUNKING_PASSED checks=" + checks);
    }

    // 反射让同一探针可在引入父子API前先运行真实配置入口，RED不会被缺方法编译错误替代。
    private static int parentSize(DocumentChunker.Settings settings) throws Exception {
        return (int) settings.getClass().getMethod("parentSize").invoke(settings);
    }

    private static List<Part> plan(List<KnowledgeTypes.Segment> segments, DocumentChunker.Settings settings) throws Exception {
        List<?> values;
        try { values = (List<?>) DocumentChunker.class.getMethod("plan", List.class, DocumentChunker.Settings.class).invoke(null, segments, settings); }
        catch (InvocationTargetException error) { throw (Exception) error.getCause(); }
        List<Part> result = new ArrayList<>();
        for (Object part : values) result.add(new Part((KnowledgeTypes.Segment) part.getClass().getMethod("segment").invoke(part),
                (Integer) part.getClass().getMethod("parentOrdinal").invoke(part), (boolean) part.getClass().getMethod("parent").invoke(part)));
        return result;
    }

    private static void invalid(String message, Map<String, Object> config) {
        try { DocumentChunker.settings(config); throw new AssertionError(message); }
        catch (ApiException expected) { check(message, "VALIDATION_FAILED".equals(expected.code())); }
    }

    private static void check(String message, boolean condition) {
        if (!condition) throw new AssertionError(message);
        checks++; System.out.println("PASS " + message);
    }

    private record Part(KnowledgeTypes.Segment segment, Integer parentOrdinal, boolean parent) { }
}
