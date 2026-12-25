package com.shenzhenenergy.newplatform.knowledge;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.net.URI;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Docling连接配置与标准转换参数；密钥不进入任务快照。
 */
@ConfigurationProperties("platform.knowledge.docling")
public record DoclingSettings(
        @DefaultValue("") String baseUrl,
        @DefaultValue("") String apiKey,
        @DefaultValue("60") int requestTimeoutSeconds,
        @DefaultValue("2000") int pollIntervalMillis,
        @DefaultValue("900") int documentTimeout,
        @DefaultValue("true") boolean doOcr,
        @DefaultValue("false") boolean forceOcr,
        @DefaultValue("auto") String ocrPreset,
        List<String> ocrLang,
        @DefaultValue("true") boolean doTableStructure,
        @DefaultValue("accurate") String tableMode) {

    public DoclingSettings {
        baseUrl = baseUrl == null ? "" : baseUrl.strip().replaceAll("/+$", "");
        apiKey = apiKey == null ? "" : apiKey;
        ocrLang = ocrLang == null ? List.of() : List.copyOf(ocrLang);
        if (!baseUrl.isEmpty()) {
            URI endpoint = URI.create(baseUrl);
            if (!List.of("http", "https").contains(endpoint.getScheme()) || endpoint.getHost() == null
                    || endpoint.getUserInfo() != null || endpoint.getQuery() != null || endpoint.getFragment() != null)
                throw new IllegalArgumentException("Docling服务地址必须是无内嵌凭证、查询或片段的HTTP(S)地址");
        }
        if (requestTimeoutSeconds < 1 || pollIntervalMillis < 1 || documentTimeout < 1)
            throw new IllegalArgumentException("Docling超时和轮询间隔必须大于零");
        if (ocrPreset == null || ocrPreset.isBlank() || !List.of("accurate", "fast").contains(tableMode))
            throw new IllegalArgumentException("Docling须配置OCR preset及accurate或fast表格模式");
    }

    /**
     * 输出格式与结构化适配匹配；其余字段使用Docling标准参数名。
     */
    Map<String, Object> options(boolean preserveHeadings) {
        Map<String, Object> options = new LinkedHashMap<>();
        options.put("to_formats", List.of("md", "json"));
        options.put("pipeline", "standard");
        options.put("image_export_mode", "placeholder");
        options.put("do_ocr", doOcr);
        options.put("force_ocr", forceOcr);
        options.put("ocr_preset", ocrPreset);
        if (!ocrLang.isEmpty()) options.put("ocr_lang", ocrLang);
        options.put("do_table_structure", doTableStructure);
        options.put("table_mode", tableMode);
        options.put("do_pdf_heading_hierarchy", preserveHeadings);
        options.put("document_timeout", documentTimeout);
        return Map.copyOf(options);
    }
}
