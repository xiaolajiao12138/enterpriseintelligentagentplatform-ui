package com.shenzhenenergy.newplatform.integration.mims;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import java.time.format.DateTimeFormatter;
import java.time.format.ResolverStyle;
import java.util.List;

/**
 * MIMS 公开附件协议；时间保留源系统的北京时间本地语义。
 */
public final class MimsAttachmentProtocol {
    public static final String INITIAL_DATE = "1970-01-01 00:00:00";
    public static final DateTimeFormatter DATE_FORMAT = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss")
            .withResolverStyle(ResolverStyle.STRICT);

    private MimsAttachmentProtocol() {
    }

    /**
     * 附件 ID 始终按字符串保留，不转换为整数。
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Attachment(String id, String fileName, String fileType, String remark,
                             String createdBy, String createdByName, String createdTime) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record ListResponse(String code, String msg, List<Attachment> data) {
    }

    public record DownloadResult(byte[] bytes, String etag, boolean notModified) {
    }
}
