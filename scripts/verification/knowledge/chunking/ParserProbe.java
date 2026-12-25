package com.shenzhenenergy.newplatform.knowledge;

import com.shenzhenenergy.newplatform.core.ApiException;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.xml.sax.helpers.AttributesImpl;
import org.xml.sax.helpers.DefaultHandler;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/** 真实Tika/Office/PDFBox与SAX边界探针，样例只写入调用方指定的证据目录。 */
public final class ParserProbe {
    private static int passed, failed;

    public static void main(String[] args) throws Exception {
        Path fixtures = Path.of(args[0]);
        Files.createDirectories(fixtures);
        Path html = fixtures.resolve("headings.html");
        Files.writeString(html, "<html><body><h1>集团制度</h1><p>普通正文</p><h2>二级标题</h2><h3>三级标题</h3><h4>四级标题</h4><h5>五级标题</h5><h6>六级标题</h6><table><tr><td>表格甲</td><td>表格乙</td></tr></table></body></html>");
        Path docx = fixtures.resolve("headings.docx");
        docx(docx, false);
        Path softDocx = fixtures.resolve("soft-headings.docx");
        docx(softDocx, true);
        Path formattedHtml = fixtures.resolve("formatted-headings.html");
        Files.writeString(formattedHtml, "<html><body><h1>\n  标题<strong>甲</strong>\n</h1><p>正文甲。</p>"
                + "<h2>\n 子标题\n <em>乙</em><br/> 软换行\t</h2><p>子节正文。</p>"
                + "<h1>\n 标题丙\n</h1><p>正文丙。</p><table><tr><td>完整表格</td></tr></table></body></html>");
        Path pdf = fixtures.resolve("pages.pdf");
        pdf(pdf);
        Path plain = fixtures.resolve("plain.txt");
        Files.writeString(plain, "原始第一行\r\n\r\n第二段普通正文。\r\n\t尾部");
        DocumentParser parser = new DocumentParser(100000);

        check("原parse与false保持同一路径", () -> {
            for (Path path : List.of(html, formattedHtml, docx, softDocx, pdf, plain)) {
                var baseline = parser.parse(path);
                equal(baseline, parse(parser, path, false));
                Files.writeString(fixtures.resolve("default-" + path.getFileName() + ".txt"), baseline.toString());
            }
        });
        check("普通纯文本不因结构开关改变", () -> equal(parser.parse(plain), parse(parser, plain, true)));
        check("原SAX段落表格文本逐字保持", () -> equal("顶层\n正文\n四级甲\t乙", sax(false).getFirst().text()));
        check("Tika XHTML h1至h6标题全部保留", () -> {
            String text = parse(parser, html, true).getFirst().text();
            truth(text.contains("# 集团制度"), "h1标题标记缺失");
            for (int level = 2; level <= 6; level++)
                truth(text.contains("#".repeat(level) + " " + "一二三四五六".charAt(level - 1) + "级标题"), "h" + level + "标题标记缺失");
            for (String expected : List.of("普通正文", "表格甲", "表格乙")) truth(text.contains(expected), "正文/表格丢失");
            truth(!parser.parse(html).getFirst().text().contains("# 集团制度"), "默认路径插入新标记");
        });
        check("真实DOCX标题层级与表格正文均可解析", () -> {
            String text = parse(parser, docx, true).getFirst().text();
            truth(text.contains("# 总则") && text.contains("## 安全管理"), "DOCX层级未保留: " + text);
            for (String expected : List.of("普通段落正文", "表格内容")) truth(text.contains(expected), "DOCX内容丢失");
            truth(!parser.parse(docx).getFirst().text().contains("# 总则"), "默认DOCX路径插入新标记");
        });
        check("格式化HTML标题首尾空白不得拆散标记", () -> {
            var lines = parse(parser, formattedHtml, true).getFirst().text().lines().toList();
            truth(lines.contains("# 标题甲") && lines.contains("# 标题丙"), "格式化h1未归一为单行: " + lines);
        });
        check("多行软换行及内联元素标题完整归一", () -> {
            String text = parse(parser, formattedHtml, true).getFirst().text();
            truth(text.lines().anyMatch(line -> line.equals("## 子标题 乙 软换行")), "多行h2未归一: " + text);
            for (String expected : List.of("正文甲。", "子节正文。", "正文丙。", "完整表格"))
                truth(text.contains(expected), "标题缓冲丢失正文或表格");
        });
        check("格式化标题解析后仍保留章节隔离和父级", () -> {
            var chunks = DocumentChunker.split(parse(parser, formattedHtml, true),
                    new DocumentChunker.Settings(DocumentChunker.Strategy.HEADING, 1000, 0));
            truth(chunks.stream().noneMatch(c -> c.text().contains("正文甲。") && c.text().contains("正文丙。")), "格式化兄弟章节混片");
            truth(chunks.stream().filter(c -> c.text().contains("子节正文。")).allMatch(c -> c.text().contains("# 标题甲")
                    && c.text().contains("## 子标题 乙 软换行")), "子节缺少标题层级");
        });
        check("真实DOCX软换行标题归一且不丢正文", () -> {
            String text = parse(parser, softDocx, true).getFirst().text();
            truth(text.lines().anyMatch(line -> line.equals("## 安全 管理")), "DOCX软换行标题未归一: " + text);
            truth(text.contains("普通段落正文") && text.contains("表格内容"), "DOCX正文或表格丢失");
        });
        check("结构SAX保留全部层级及真实页码表格", () -> {
            var segments = sax(true);
            equal(2, segments.size());
            equal(new KnowledgeTypes.Segment(1, "page:1", "# 顶层\n正文\n#### 四级\n甲\t乙"), segments.getFirst());
            equal(new KnowledgeTypes.Segment(2, "page:2", "###### 六级\n续页正文"), segments.get(1));
        });
        check("PDF仍逐页读取且开关不伪造标题", () -> {
            var baseline = parser.parse(pdf);
            equal(baseline, parse(parser, pdf, true));
            equal(2, baseline.size());
            for (int i = 0; i < baseline.size(); i++) {
                equal(i + 1, baseline.get(i).page()); equal("page:" + (i + 1), baseline.get(i).location());
                truth(baseline.get(i).text().contains("Page " + (i + 1)), "PDF页内容丢失");
            }
        });
        check("解析字符限制在新旧路径均生效", () -> {
            for (boolean preserve : List.of(false, true)) {
                try { parse(new DocumentParser(4), plain, preserve); throw new AssertionError("字符限制失效"); }
                catch (ApiException e) { equal(422, e.status()); }
            }
        });
        System.out.printf("PARSER_PROBE pass=%d fail=%d%n", passed, failed);
        if (failed != 0) System.exit(1);
    }

    @SuppressWarnings("unchecked")
    private static List<KnowledgeTypes.Segment> parse(DocumentParser parser, Path path, boolean preserve) throws Exception {
        try {
            return (List<KnowledgeTypes.Segment>) DocumentParser.class.getMethod("parse", Path.class, boolean.class).invoke(parser, path, preserve);
        } catch (NoSuchMethodException e) {
            // RED运行旧解析器的真实路径，用内容断言揭示缺失功能，不将缺方法视作行为RED。
            return parser.parse(path);
        } catch (java.lang.reflect.InvocationTargetException e) {
            if (e.getCause() instanceof Exception cause) throw cause;
            throw e;
        }
    }
    @SuppressWarnings("unchecked")
    private static List<KnowledgeTypes.Segment> sax(boolean preserve) throws Exception {
        Class<?> type = Class.forName(DocumentParser.class.getName() + "$PageHandler");
        DefaultHandler handler;
        try {
            var constructor = type.getDeclaredConstructor(int.class, boolean.class); constructor.setAccessible(true);
            handler = (DefaultHandler) constructor.newInstance(100000, preserve);
        } catch (NoSuchMethodException e) {
            var constructor = type.getDeclaredConstructor(int.class); constructor.setAccessible(true);
            handler = (DefaultHandler) constructor.newInstance(100000);
        }
        var attrs = new AttributesImpl(); attrs.addAttribute("", "class", "class", "CDATA", "page");
        handler.startElement("", "div", "div", attrs);
        element(handler, "h1", "顶层"); element(handler, "p", "正文"); element(handler, "h4", "四级");
        handler.startElement("", "tr", "tr", new AttributesImpl());
        element(handler, "td", "甲"); element(handler, "td", "乙");
        handler.endElement("", "tr", "tr"); handler.endElement("", "div", "div");
        handler.startElement("", "div", "div", attrs);
        element(handler, "h6", "六级"); element(handler, "p", "续页正文");
        handler.endElement("", "div", "div");
        var segments = type.getDeclaredMethod("segments"); segments.setAccessible(true);
        return (List<KnowledgeTypes.Segment>) segments.invoke(handler);
    }
    private static void element(DefaultHandler handler, String tag, String text) throws Exception {
        handler.startElement("", tag, tag, new AttributesImpl());
        handler.characters(text.toCharArray(), 0, text.length()); handler.endElement("", tag, tag);
    }
    private static void docx(Path path, boolean softHeading) throws Exception {
        String heading = softHeading ? "<w:r><w:t xml:space=\"preserve\"> 安全</w:t><w:br/><w:t xml:space=\"preserve\"> 管理 </w:t></w:r>"
                : "<w:r><w:t>安全管理</w:t></w:r>";
        Map<String, String> files = Map.of(
                "[Content_Types].xml", "<Types xmlns=\"http://schemas.openxmlformats.org/package/2006/content-types\"><Default Extension=\"rels\" ContentType=\"application/vnd.openxmlformats-package.relationships+xml\"/><Override PartName=\"/word/document.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml\"/><Override PartName=\"/word/styles.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.wordprocessingml.styles+xml\"/></Types>",
                "_rels/.rels", "<Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\"><Relationship Id=\"rId1\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument\" Target=\"word/document.xml\"/></Relationships>",
                "word/_rels/document.xml.rels", "<Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\"><Relationship Id=\"rId1\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/styles\" Target=\"styles.xml\"/></Relationships>",
                "word/styles.xml", "<w:styles xmlns:w=\"http://schemas.openxmlformats.org/wordprocessingml/2006/main\"><w:style w:type=\"paragraph\" w:styleId=\"Heading1\"><w:name w:val=\"heading 1\"/><w:pPr><w:outlineLvl w:val=\"0\"/></w:pPr></w:style><w:style w:type=\"paragraph\" w:styleId=\"Heading2\"><w:name w:val=\"heading 2\"/><w:pPr><w:outlineLvl w:val=\"1\"/></w:pPr></w:style></w:styles>",
                "word/document.xml", "<w:document xmlns:w=\"http://schemas.openxmlformats.org/wordprocessingml/2006/main\"><w:body><w:p><w:pPr><w:pStyle w:val=\"Heading1\"/></w:pPr><w:r><w:t>总则</w:t></w:r></w:p><w:p><w:pPr><w:pStyle w:val=\"Heading2\"/></w:pPr>" + heading + "</w:p><w:p><w:r><w:t>普通段落正文</w:t></w:r></w:p><w:tbl><w:tr><w:tc><w:p><w:r><w:t>表格内容</w:t></w:r></w:p></w:tc></w:tr></w:tbl></w:body></w:document>");
        try (var zip = new ZipOutputStream(Files.newOutputStream(path))) {
            for (var entry : files.entrySet()) {
                zip.putNextEntry(new ZipEntry(entry.getKey())); zip.write(entry.getValue().getBytes(StandardCharsets.UTF_8)); zip.closeEntry();
            }
        }
    }
    private static void pdf(Path path) throws Exception {
        try (var document = new PDDocument()) {
            for (int number = 1; number <= 2; number++) {
                var page = new PDPage(); document.addPage(page);
                try (var content = new PDPageContentStream(document, page)) {
                    content.beginText(); content.setFont(new PDType1Font(Standard14Fonts.FontName.HELVETICA), 12);
                    content.newLineAtOffset(40, 700); content.showText("Page " + number + " ordinary body"); content.endText();
                }
            }
            try (var output = Files.newOutputStream(path)) { document.save(output); }
        }
    }
    private interface Task { void run() throws Exception; }
    private static void check(String name, Task task) {
        try { task.run(); passed++; System.out.println("PASS " + name); }
        catch (Exception | AssertionError e) { failed++; System.out.println("FAIL " + name + " => " + e.getMessage()); }
    }
    private static void equal(Object expected, Object actual) { if (!java.util.Objects.equals(expected, actual)) throw new AssertionError("expected=" + expected + " actual=" + actual); }
    private static void truth(boolean value, String message) { if (!value) throw new AssertionError(message); }
}
