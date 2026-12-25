package com.shenzhenenergy.newplatform.knowledge.migration;

import com.shenzhenenergy.newplatform.core.ApiException;
import com.shenzhenenergy.newplatform.integration.gims.common.context.CallerContext;
import com.shenzhenenergy.newplatform.integration.mims.MimsAttachmentClient;
import com.shenzhenenergy.newplatform.integration.mims.MimsAttachmentProtocol;
import com.shenzhenenergy.newplatform.integration.mims.MimsAttachmentProtocol.Attachment;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;

/**
 * 迁移批次的 MIMS 清单发现；不读取旧进度，不在发现阶段下载原件。
 */
@Component
public class MimsAttachmentCollector {
    private static final String KIND = "MIMS";
    private final MimsAttachmentClient client;

    public MimsAttachmentCollector(MimsAttachmentClient client) {
        this.client = client;
    }

    /**
     * from 省略时从历史起点全量扫描；样本上限由本批次 sink.full 控制。
     */
    public ScanResult scan(String from, MigrationSink sink) {
        LocalDateTime date;
        try {
            date = LocalDateTime.parse(from == null || from.isBlank()
                    ? MimsAttachmentProtocol.INITIAL_DATE : from, MimsAttachmentProtocol.DATE_FORMAT);
        } catch (RuntimeException error) {
            sink.failure(KIND, "date", "from 必须为有效 yyyy-MM-dd HH:mm:ss 时间", "MIMS_SCAN_DATE_INVALID");
            return new ScanResult(false, null);
        }
        sink.target(KIND, "", "金属监督");
        String runId = UUID.randomUUID().toString();
        CallerContext context = new CallerContext("", "", runId, runId, runId);
        Set<List<String>> seenPages = new HashSet<>();
        LocalDateTime maximum = null;
        for (int page = 1; !sink.full(KIND); page++) {
            List<Attachment> attachments;
            try {
                attachments = client.list(page, date, context).block();
            } catch (RuntimeException error) {
                sink.failure(KIND, "page:" + page, error instanceof ApiException
                        ? error.getMessage() : "MIMS 附件列表调用失败", "MIMS_LIST_FAILED page=" + page, error);
                return result(false, maximum);
            }
            if (attachments.isEmpty()) return result(true, maximum);
            // 沿用旧客户端的重复整页识别，源接口忽略 page 时不能报告扫描完成。
            if (!seenPages.add(attachments.stream().map(Attachment::id).toList())) {
                sink.failure(KIND, "page:" + page, "MIMS 附件列表重复整页数据，无法确认分页结束",
                        "MIMS_LIST_REPEATED page=" + page);
                return result(false, maximum);
            }
            for (Attachment attachment : attachments) {
                LocalDateTime created = LocalDateTime.parse(attachment.createdTime(), MimsAttachmentProtocol.DATE_FORMAT);
                if (maximum == null || created.isAfter(maximum)) maximum = created;
            }
            for (Attachment attachment : attachments) {
                if (sink.full(KIND)) return result(false, maximum);
                String name = attachment.fileName().strip().toLowerCase(Locale.ROOT);
                String type = attachment.fileType() == null ? "" : attachment.fileType().strip().toLowerCase(Locale.ROOT);
                if (name.endsWith(".dwg") || Set.of("dwg", ".dwg", "image/vnd.dwg", "image/x-dwg",
                        "application/acad", "application/x-acad", "application/x-dwg", "application/x-autocad").contains(type)) {
                    sink.skipped(KIND, attachment.id(), attachment.fileName(), "DWG 不下载、不解析、不入库");
                    continue;
                }
                AttachmentSource source = new AttachmentSource(KIND, "", "金属监督", null, "", "",
                        attachment.id(), MimsAttachmentClient.sourcePath(attachment.id()), "金属监督",
                        attachment.fileName(), attachment.createdTime());
                sink.accept(source, etag -> {
                    var download = client.download(attachment, etag, context).block();
                    return new MigrationDownload(download.bytes(), download.etag(), download.notModified());
                });
            }
        }
        return result(false, maximum);
    }

    private ScanResult result(boolean complete, LocalDateTime maximum) {
        return new ScanResult(complete, maximum == null ? null : MimsAttachmentProtocol.DATE_FORMAT.format(maximum));
    }

    /**
     * 只有 complete 才可推进新平台游标，最大时间包含已跳过的 DWG。
     */
    public record ScanResult(boolean complete, String maximumCreatedTime) {
    }
}
