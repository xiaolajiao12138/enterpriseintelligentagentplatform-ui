package com.shenzhenenergy.newplatform.knowledge;

import com.fasterxml.jackson.databind.JsonNode;
import com.shenzhenenergy.newplatform.core.ApiException;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * 按Docling文档树的阅读顺序提取正文，保留可确认的页码、标题和表格。
 */
final class DoclingContent {
    private final JsonNode document;
    private final int limit;
    private final boolean headings;
    private final List<KnowledgeTypes.Segment> segments = new ArrayList<>();
    private final StringBuilder current = new StringBuilder();
    private Integer currentPage;
    private int characters;

    private DoclingContent(JsonNode document, int limit, boolean headings) {
        this.document = document;
        this.limit = limit;
        this.headings = headings;
    }

    static List<KnowledgeTypes.Segment> read(JsonNode exported, int limit, boolean headings) {
        var content = new DoclingContent(exported.path("json_content"), limit, headings);
        var pending = new ArrayDeque<JsonNode>();
        var visited = new HashSet<String>();
        pending.push(content.document.path("body"));
        while (!pending.isEmpty()) {
            JsonNode item = pending.pop();
            if (item.has("$ref")) {
                String reference = item.path("$ref").asText();
                if (!reference.matches("#/\\w+/\\d+")) throw invalid("Docling文档节点引用不合法");
                if (!visited.add(reference)) continue;
                item = content.document.at(reference.substring(1));
                if (!item.isObject()) throw invalid("Docling文档节点引用不存在");
            }
            if (item.path("label").asText().equals("table")) {
                content.append(page(item), content.table(item.path("data")));
            } else if (item.hasNonNull("text")) {
                String text = item.path("text").asText();
                String label = item.path("label").asText();
                if (headings && (label.equals("section_header") || label.equals("title")))
                    text = "#".repeat(Math.clamp(item.path("level").asInt(1), 1, 6)) + " " + text;
                else if (label.equals("list_item") && !item.path("marker").asText().isBlank())
                    text = item.path("marker").asText() + " " + text;
                content.append(page(item), text);
            }
            JsonNode children = item.path("children");
            for (int i = children.size() - 1; i >= 0; i--) pending.push(children.get(i));
            JsonNode captions = item.path("captions");
            for (int i = captions.size() - 1; i >= 0; i--) pending.push(captions.get(i));
        }
        content.flush();
        // 某些格式仅导出Markdown；没有结构化来源时明确保留空页码。
        if (content.segments.isEmpty() && !exported.path("md_content").asText("").isBlank()) {
            content.append(null, exported.path("md_content").asText());
            content.flush();
        }
        return List.copyOf(content.segments);
    }

    /**
     * 跨页节点没有唯一页码，不能拿第一个来源页冒充整段位置。
     */
    private static Integer page(JsonNode item) {
        Set<Integer> pages = new HashSet<>();
        for (JsonNode source : item.path("prov")) {
            if (source.path("page_no").canConvertToInt() && source.path("page_no").intValue() > 0)
                pages.add(source.path("page_no").intValue());
        }
        return pages.size() == 1 ? pages.iterator().next() : null;
    }

    private static ApiException invalid(String message) {
        return new ApiException(502, "DOCLING_INVALID_RESPONSE", message);
    }

    private void append(Integer page, String text) {
        if (text.isBlank()) return;
        if (!current.isEmpty() && !Objects.equals(currentPage, page)) flush();
        int added = text.length() + (current.isEmpty() ? 0 : 2);
        if ((long) characters + added > limit)
            throw new ApiException(422, "DOCUMENT_LIMIT_EXCEEDED", "文档正文超过解析字符限制");
        characters += added;
        currentPage = page;
        if (!current.isEmpty()) current.append("\n\n");
        current.append(text);
    }

    private void flush() {
        if (current.isEmpty()) return;
        String location = currentPage == null ? "docling:section:" + (segments.size() + 1) : "page:" + currentPage;
        segments.add(new KnowledgeTypes.Segment(currentPage, location, current.toString()));
        current.setLength(0);
    }

    private String table(JsonNode data) {
        int rows = data.path("num_rows").asInt(), columns = data.path("num_cols").asInt();
        if (rows == 0 || columns == 0) return "";
        if (rows < 0 || columns < 0 || (long) rows * columns > limit)
            throw invalid("Docling表格尺寸不合法或超过正文限制");
        String[][] cells = new String[rows][columns];
        for (JsonNode cell : data.path("table_cells")) {
            int row = cell.path("start_row_offset_idx").asInt(-1);
            int column = cell.path("start_col_offset_idx").asInt(-1);
            if (row < 0 || row >= rows || column < 0 || column >= columns)
                throw invalid("Docling表格单元格位置不合法");
            String text = cell.path("text").asText("");
            // 新版富文本单元格通过引用指向文档文本节点。
            if (text.isEmpty() && cell.path("ref").has("$ref")) {
                String ref = cell.path("ref").path("$ref").asText();
                if (!ref.matches("#/\\w+/\\d+")) throw invalid("Docling表格文本引用不合法");
                text = document.at(ref.substring(1)).path("text").asText("");
            }
            cells[row][column] = text.replace("|", "\\|").replaceAll("\\R", "<br>");
        }
        StringBuilder result = new StringBuilder();
        for (int row = 0; row < rows; row++) {
            result.append('|');
            for (int column = 0; column < columns; column++)
                result.append(' ').append(Objects.requireNonNullElse(cells[row][column], "")).append(" |");
            result.append('\n');
            if (row == 0) result.append("| --- ".repeat(columns)).append('|').append('\n');
            if (result.length() > limit)
                throw new ApiException(422, "DOCUMENT_LIMIT_EXCEEDED", "表格正文超过解析字符限制");
        }
        return result.toString().stripTrailing();
    }
}
