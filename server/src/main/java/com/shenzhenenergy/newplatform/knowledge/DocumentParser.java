package com.shenzhenenergy.newplatform.knowledge;

import com.shenzhenenergy.newplatform.core.ApiException;
import org.apache.tika.metadata.Metadata;
import org.apache.tika.parser.AutoDetectParser;
import org.apache.tika.parser.ParseContext;
import org.apache.tika.parser.ocr.TesseractOCRConfig;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.xml.sax.Attributes;
import org.xml.sax.SAXException;
import org.xml.sax.helpers.DefaultHandler;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/** 使用成熟格式解析器读取 Office/PDF/文本，禁用隐式本机 OCR 执行。 */
@Component
public class DocumentParser {
    private final int characterLimit;

    /** 限制解压后正文规模，避免压缩文件造成无界内存占用。 */
    public DocumentParser(@Value("${platform.knowledge.max-characters:4000000}") int characterLimit) {
        this.characterLimit = characterLimit;
    }

    /** 解析真实文件，保留 PDF 页面；未提供页信息的格式不伪造页码。 */
    public List<KnowledgeTypes.Segment> parse(Path path) {
        return parse(path, new PageHandler(characterLimit, false));
    }

    /**
     * 仅章节切片保留Tika提供的h1..h6结构；其他调用继续沿用原始文本输出。
     */
    public List<KnowledgeTypes.Segment> parse(Path path, boolean preserveHeadings) {
        return preserveHeadings ? parse(path, new PageHandler(characterLimit, true)) : parse(path);
    }

    private List<KnowledgeTypes.Segment> parse(Path path, PageHandler handler) {
        try (var input = Files.newInputStream(path)) {
            if ("application/pdf".equals(new org.apache.tika.Tika().detect(path))) return pdf(path);
            ParseContext context = new ParseContext();
            // OCR 必须走显式配置的受治理模型，不能偷偷启动服务器上的 tesseract。
            TesseractOCRConfig ocr = new TesseractOCRConfig();
            ocr.setSkipOcr(true);
            context.set(TesseractOCRConfig.class, ocr);
            new AutoDetectParser().parse(input, handler, new Metadata(), context);
            return handler.segments();
        } catch (Exception e) {
            throw new ApiException(422, "DOCUMENT_PARSE_FAILED", "文件解析失败：" + e.getClass().getSimpleName());
        }
    }

    private List<KnowledgeTypes.Segment> pdf(Path path) throws java.io.IOException {
        List<KnowledgeTypes.Segment> pages = new ArrayList<>();
        try (var document = org.apache.pdfbox.Loader.loadPDF(path.toFile())) {
            var stripper = new org.apache.pdfbox.text.PDFTextStripper();
            stripper.setSortByPosition(true);
            int characters = 0;
            for (int page = 1; page <= document.getNumberOfPages(); page++) {
                stripper.setStartPage(page); stripper.setEndPage(page);
                String text = stripper.getText(document).strip();
                characters += text.length();
                if (characters > characterLimit) throw new ApiException(422, "DOCUMENT_LIMIT_EXCEEDED", "PDF正文超过解析字符限制");
                pages.add(new KnowledgeTypes.Segment(page, "page:" + page, text));
            }
        }
        return pages;
    }

    /** 从 Tika 的 XHTML 页面边界提取原始页码，普通文本保持段落位置。 */
    private static final class PageHandler extends DefaultHandler {
        private final int limit;
        private final boolean preserveHeadings;
        private final List<KnowledgeTypes.Segment> result = new ArrayList<>();
        private final StringBuilder current = new StringBuilder();
        private final StringBuilder heading = new StringBuilder();
        private int count;
        private int page;
        private int pageDepth;
        private int depth;
        private int headingDepth;
        private int headingLevel;

        private PageHandler(int limit, boolean preserveHeadings) {
            this.limit = limit;
            this.preserveHeadings = preserveHeadings; }

        /** 记录 Tika 提供的页面边界，不由模型推测页码。 */
        @Override
        public void startElement(String uri, String local, String qualified, Attributes attrs) {
            depth++;
            String classes = attrs.getValue("class");
            if ("div".equals(local) && classes != null && List.of(classes.split(" ")).contains("page")) {
                flush(); page++; pageDepth = depth;
            }
            if (preserveHeadings && local.matches("h[1-6]")) {
                headingDepth = depth;
                headingLevel = local.charAt(1) - '0';
                heading.setLength(0);
            }
        }

        /** 读取受字符上限约束的正文。 */
        @Override
        public void characters(char[] chars, int start, int length) throws SAXException {
            count += length;
            if (count > limit) throw new SAXException("文档正文超过解析字符限制");
            if (headingDepth > 0) heading.append(chars, start, length);
            else current.append(chars, start, length);
        }

        /** 保留段落和表格分隔并完成页面切分。 */
        @Override
        public void endElement(String uri, String local, String qualified) {
            if (headingDepth > 0 && depth != headingDepth) {
                if (List.of("p", "tr", "td", "div", "br").contains(local)) heading.append(' ');
                depth--;
                return;
            }
            if (headingDepth > 0) {
                // 完整收集内联文本后再输出标题行，避免格式化缩进或软换行拆散#标记。
                String title = heading.toString().replaceAll("[\\s\\p{Z}]+", " ").strip();
                if (!title.isEmpty()) {
                    if (!current.isEmpty() && current.charAt(current.length() - 1) != '\n') current.append('\n');
                    current.append("#".repeat(headingLevel)).append(' ').append(title);
                }
                heading.setLength(0);
                headingDepth = 0;
            }
            if (depth == pageDepth) { flush(); pageDepth = 0; }
            if (List.of("p", "tr", "h1", "h2", "h3", "div", "br").contains(local)) current.append('\n');
            else if (preserveHeadings && List.of("h4", "h5", "h6").contains(local)) current.append('\n');
            if ("td".equals(local)) current.append('\t');
            depth--;
        }

        private void flush() {
            String text = current.toString().strip();
            if (!text.isBlank()) result.add(new KnowledgeTypes.Segment(page > 0 ? page : null,
                    page > 0 ? "page:" + page : "section:" + (result.size() + 1), text));
            current.setLength(0);
        }

        private List<KnowledgeTypes.Segment> segments() { flush(); return List.copyOf(result); }
    }
}
