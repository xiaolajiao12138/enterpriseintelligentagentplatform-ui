package com.shenzhenenergy.newplatform.knowledge.migration;

import com.shenzhenenergy.newplatform.core.ApiException;
import com.shenzhenenergy.newplatform.integration.gims.AgentExternalApiClient;
import com.shenzhenenergy.newplatform.integration.gims.agent.model.dto.ExternalApiRequestContext;
import com.shenzhenenergy.newplatform.integration.gims.common.investment.GetAttachmentCollectionRequest;
import com.shenzhenenergy.newplatform.integration.gims.common.investment.GetAttachmentCollectionResponse;
import com.shenzhenenergy.newplatform.integration.gims.common.investment.GetProjectCodeAndNameResponse;
import com.shenzhenenergy.newplatform.knowledge.FileService;
import com.shenzhenenergy.newplatform.knowledge.ProjectAuthorization;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.io.buffer.DataBufferLimitException;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.stereotype.Service;
import org.springframework.web.util.UriComponentsBuilder;
import org.springframework.web.util.UriUtils;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.Function;

/**
 * GIMS 原件采集；只发现和下载来源，目标库、原件复用及入库续办由迁移接收端负责。
 */
@Service
public class GimsAttachmentCollector {
    private static final Duration REQUEST_TIMEOUT = Duration.ofMinutes(2);
    private static final ExternalApiRequestContext CONTEXT = ExternalApiRequestContext.empty();
    private static final List<String> STAGES = List.of("初期研判", "项目立项", "前期工作", "投资决策", "建前准备");
    private static final List<String> CATEGORIES = List.of(
            "POLICY_DOCUMENT", "ANALYSIS_MATERIAL", "INSTITUTIONAL_DOCUMENT");

    private final AgentExternalApiClient client;
    private final int maxBytes;

    @Autowired
    public GimsAttachmentCollector(AgentExternalApiClient client, FileService files) {
        this(client, files.maxBytes());
    }

    GimsAttachmentCollector(AgentExternalApiClient client, long maxBytes) {
        this.client = client;
        this.maxBytes = (int) Math.min(maxBytes, Integer.MAX_VALUE);
    }

    /**
     * 国外项目逐个查询五阶段；试点额外核对全阶段清单，未知阶段的来源仅列差异。
     */
    public void projects(Set<String> projectCodes, boolean reconcile, MigrationSink sink) {
        projects(projectCodes, reconcile, null, sink);
    }

    void projects(Set<String> projectCodes, boolean reconcile, ProjectAuthorization authorization, MigrationSink sink) {
        Set<String> requested = projectCodes == null ? Set.of() : projectCodes;
        if (requested.stream().anyMatch(code -> code == null || code.isBlank())) {
            throw new IllegalArgumentException("指定项目编码不能为空");
        }
        GetProjectCodeAndNameResponse catalog;
        try {
            catalog = client.getProjectCodeAll(List.copyOf(requested), 1, REQUEST_TIMEOUT, CONTEXT)
                    .block(REQUEST_TIMEOUT);
        } catch (RuntimeException error) {
            sink.failure("PROJECT", "CATALOG", "国外项目目录查询失败：" + error.getClass().getSimpleName(),
                    "GIMS_PROJECT_CATALOG_FAILED", error);
            return;
        }
        if (catalog == null || !Long.valueOf(200).equals(catalog.code)) {
            String diagnostic = !client.isConfigured() ? "GIMS_NOT_CONFIGURED"
                    : "GIMS_PROJECT_CATALOG_INVALID businessCode=" + (catalog == null ? null : catalog.code);
            sink.failure("PROJECT", "CATALOG", "国外项目目录未返回成功业务码", diagnostic);
            return;
        }
        Set<String> seen = new LinkedHashSet<>();
        if (catalog.list != null) for (var project : catalog.list) {
            // 当前试点项目仍完整取五阶段；达到额度后不再为后续项目创建空库。
            if (sink.full("PROJECT")) break;
            if (project == null || project.code == null || project.code.isBlank()
                    || project.projectName == null || project.projectName.isBlank()) {
                sink.failure("PROJECT", "CATALOG", "项目条目缺少编码或名称，未创建目标库",
                        "PROJECT_CODE_OR_NAME_MISSING");
                continue;
            }
            String code = project.code.strip();
            if (authorization != null && !authorization.allows(code)) continue;
            if (!requested.isEmpty() && !requested.contains(code)) {
                sink.failure("PROJECT", code, "目录返回了指定范围之外的项目，未采集", "PROJECT_OUT_OF_SCOPE");
                continue;
            }
            if (!seen.add(code)) continue;
            String name = project.projectName.strip();
            try {
                sink.target("PROJECT", code, name);
            } catch (RuntimeException error) {
                sink.failure("PROJECT", code, "项目目标库登记失败：" + failureMessage(error),
                        "TARGET_REGISTRATION_FAILED", error);
                continue;
            }
            Set<ProjectEntry> staged = new LinkedHashSet<>();
            for (int stage = 0; stage < STAGES.size(); stage++) {
                var response = attachments(code, stage, sink);
                var entries = projectEntries(code, stage, response, sink);
                staged.addAll(entries);
                for (var entry : entries) {
                    try {
                        var source = new AttachmentSource("PROJECT", code, name, stage, STAGES.get(stage),
                                entry.nodeName(), "", entry.path(), "", fileName(entry.path()), entry.updatedAt());
                        deliver(source, ignored -> downloadProject(entry.path()), sink);
                    } catch (RuntimeException error) {
                        sink.failure("PROJECT", code + "/" + stage, "附件来源处理失败：" + failureMessage(error),
                                "ATTACHMENT_SOURCE_FAILED stage=" + stage, error);
                    }
                }
            }
            if (reconcile) {
                var response = attachments(code, null, sink);
                if (response == null) continue;
                Set<ProjectEntry> all = projectEntries(code, null, response, sink);
                // 更新时间不参与对账：核对的业务键是项目、完整节点名和原路径。
                Set<List<String>> stagedKeys = new LinkedHashSet<>();
                Set<List<String>> allKeys = new LinkedHashSet<>();
                for (var entry : staged) stagedKeys.add(List.of(entry.nodeName(), entry.path()));
                for (var entry : all) allKeys.add(List.of(entry.nodeName(), entry.path()));
                for (var key : allKeys)
                    if (!stagedKeys.contains(key)) {
                        sink.failure("PROJECT", code + "/RECONCILE", "全阶段独有附件，阶段归属待核：" + key,
                                "ATTACHMENT_MISSING_FROM_STAGE");
                    }
                for (var key : stagedKeys)
                    if (!allKeys.contains(key)) {
                        sink.failure("PROJECT", code + "/RECONCILE", "五阶段独有附件，需回查全阶段清单：" + key,
                                "ATTACHMENT_MISSING_FROM_FULL_LIST");
                    }
            }
        }
        for (String code : requested)
            if (!seen.contains(code) && !sink.full("PROJECT")) {
                sink.failure("PROJECT", code, "国外项目目录未返回指定项目，未采集", "PROJECT_NOT_IN_CATALOG");
            }
    }

    /**
     * 三类投资全局资料共用目标库，但每个来源保留自己的类别、完整 URL 和 ETag。
     */
    public void global(MigrationSink sink) {
        try {
            sink.target("GLOBAL", "", "投资全局附件");
        } catch (RuntimeException error) {
            sink.failure("GLOBAL", "TARGET", "全局目标库登记失败：" + failureMessage(error),
                    "TARGET_REGISTRATION_FAILED", error);
            return;
        }
        for (String category : CATEGORIES) {
            try {
                var files = client.getLoadDocData(category, REQUEST_TIMEOUT, CONTEXT).block(REQUEST_TIMEOUT);
                if (files == null) {
                    sink.failure("GLOBAL", category, "全局目录未返回有效清单",
                            "GIMS_GLOBAL_LIST_EMPTY_RESPONSE category=" + category);
                    continue;
                }
                Set<String> seen = new LinkedHashSet<>();
                for (var file : files) {
                    if (file == null) {
                        sink.failure("GLOBAL", category, "全局附件条目为空，未采集",
                                "ATTACHMENT_ENTRY_EMPTY category=" + category);
                        continue;
                    }
                    String id = file.id == null ? "" : file.id.toString();
                    String url = file.fileUrl == null ? "" : file.fileUrl;
                    if (id.isEmpty() && url.isBlank()) {
                        sink.failure("GLOBAL", category, "全局附件同时缺少来源 ID 和原 URL，无法确认来源",
                                "ATTACHMENT_ID_AND_URL_MISSING category=" + category);
                        continue;
                    }
                    if (!seen.add(id.isEmpty() ? "URL:" + url : "ID:" + id)) continue;
                    String scope = category + "/" + (id.isEmpty() ? url : id);
                    try {
                        if (file.isDeleted != null && file.isDeleted != 0) {
                            sink.withdraw(new AttachmentSource("GLOBAL", "", "投资全局附件", null, "", "", id,
                                    url, category, file.fileName == null ? "" : file.fileName,
                                    globalMarker(file.updatedAt == null ? "" : file.updatedAt.toString(), file.version)));
                            continue;
                        }
                        if (url.isBlank()) {
                            sink.failure("GLOBAL", scope, "全局附件缺少原 URL，未采集",
                                    "ATTACHMENT_URL_MISSING category=" + category);
                            continue;
                        }
                        String name = file.fileName == null || file.fileName.isBlank()
                                ? fileName(url) : file.fileName;
                        var source = new AttachmentSource("GLOBAL", "", "投资全局附件", null, "", "", id,
                                url, category, name, globalMarker(file.updatedAt == null ? "" : file.updatedAt.toString(), file.version));
                        deliver(source, etag -> downloadGlobal(url, etag), sink);
                    } catch (RuntimeException error) {
                        sink.failure("GLOBAL", scope, "附件来源处理失败：" + failureMessage(error),
                                "ATTACHMENT_SOURCE_FAILED category=" + category, error);
                    }
                }
            } catch (RuntimeException error) {
                sink.failure("GLOBAL", category, "全局分类采集失败：" + error.getClass().getSimpleName(),
                        "GIMS_GLOBAL_LIST_FAILED category=" + category, error);
            }
        }
    }

    private GetAttachmentCollectionResponse attachments(String code, Integer stage, MigrationSink sink) {
        String scope = code + "/" + (stage == null ? "RECONCILE" : stage);
        var request = new GetAttachmentCollectionRequest();
        request.code = code;
        request.type = stage;
        try {
            var response = client.getAttachmentCollection(request, REQUEST_TIMEOUT, CONTEXT).block(REQUEST_TIMEOUT);
            if (response == null || !Long.valueOf(200).equals(response.code)) {
                sink.failure("PROJECT", scope, "附件清单未返回成功业务码，保留既有文档",
                        "GIMS_PROJECT_LIST_INVALID stage=" + stage + " businessCode=" + (response == null ? null : response.code));
                return null;
            }
            // GIMS 的有效空阶段返回 code=200、list=null；消息也可能与有效会议附件同时出现。
            return response;
        } catch (RuntimeException error) {
            sink.failure("PROJECT", scope, "附件清单查询失败，保留既有文档：" + error.getClass().getSimpleName(),
                    "GIMS_PROJECT_LIST_FAILED stage=" + stage, error);
            return null;
        }
    }

    private Set<ProjectEntry> projectEntries(String code, Integer stage,
                                             GetAttachmentCollectionResponse response, MigrationSink sink) {
        Set<ProjectEntry> result = new LinkedHashSet<>();
        if (response == null || response.list == null) return result;
        String scope = code + "/" + (stage == null ? "RECONCILE" : stage);
        Set<List<String>> seen = new LinkedHashSet<>();
        for (var item : response.list) {
            if (item == null || item.code == null || !code.equals(item.code.strip())
                    || item.name == null || item.name.isBlank()) {
                sink.failure("PROJECT", scope, "附件条目项目编码缺失、不符或节点名为空，归属待核："
                                + (item == null ? "null" : "code=" + item.code + ", node=" + item.name + ", paths=" + item.file),
                        "ATTACHMENT_ENTRY_INVALID stage=" + stage);
                continue;
            }
            if (item.file == null) continue;
            for (String path : item.file) {
                if (path == null || path.isBlank()) {
                    sink.failure("PROJECT", scope, "附件条目路径为空，未采集",
                            "ATTACHMENT_PATH_MISSING stage=" + stage);
                    continue;
                }
                if (seen.add(List.of(item.name, path))) {
                    result.add(new ProjectEntry(item.name, path, item.updateAt == null ? "" : item.updateAt.toString()));
                }
            }
        }
        return result;
    }

    private void deliver(AttachmentSource source, Function<String, MigrationDownload> fetch, MigrationSink sink) {
        String scope = source.kind().equals("PROJECT") ? source.projectId() + "/" + source.stageCode()
                : source.category();
        if (source.fileName().strip().toLowerCase(Locale.ROOT).endsWith(".dwg")) {
            sink.skipped(source.kind(), scope, source.fileName(), "DWG 暂无转换能力，未下载且不创建入库任务");
        } else if (!sink.full(source.kind())) {
            sink.accept(source, fetch);
        }
    }

    private MigrationDownload downloadProject(String path) {
        var buffer = DataBufferUtils.join(client.downloadAttachment(path, REQUEST_TIMEOUT, CONTEXT), maxBytes)
                .block(REQUEST_TIMEOUT);
        if (buffer == null) throw new IllegalStateException("GIMS 附件未返回正文");
        try {
            byte[] bytes = new byte[buffer.readableByteCount()];
            buffer.read(bytes);
            if (bytes.length == 0) throw new IllegalStateException("GIMS 附件正文为空");
            return new MigrationDownload(bytes, "", false);
        } finally {
            DataBufferUtils.release(buffer);
        }
    }

    private MigrationDownload downloadGlobal(String url, String etag) {
        try {
            Path target = Files.createTempFile("gims-migration-", ".tmp");
            try {
                var result = client.downloadKnowledgeDocumentToFile(url, etag, target, REQUEST_TIMEOUT, CONTEXT)
                        .block(REQUEST_TIMEOUT);
                if (result == null) throw new IllegalStateException("GIMS 全局附件未返回下载结果");
                if (result.notModified()) return new MigrationDownload(null, result.etag(), true);
                long size = Files.size(target);
                if (size > maxBytes) throw new ApiException(413, "VALIDATION_FAILED",
                        "附件实际大小 " + size + " 字节，超过迁移单件读取上限 " + maxBytes + " 字节");
                byte[] bytes = Files.readAllBytes(target);
                if (bytes.length == 0) throw new IllegalStateException("GIMS 全局附件正文为空");
                return new MigrationDownload(bytes, result.etag(), false);
            } finally {
                Files.deleteIfExists(target);
            }
        } catch (IOException error) {
            throw new UncheckedIOException("GIMS 全局附件临时文件读写失败", error);
        }
    }

    private String fileName(String url) {
        var uri = UriComponentsBuilder.fromUriString(url).build();
        String queryName = uri.getQueryParams().getFirst("fileName");
        if (queryName != null && !queryName.isBlank()) return UriUtils.decode(queryName, StandardCharsets.UTF_8);
        String path = uri.getPath();
        if (path == null || path.endsWith("/")) throw new IllegalArgumentException("附件缺少文件名");
        return UriUtils.decode(path.substring(path.lastIndexOf('/') + 1), StandardCharsets.UTF_8);
    }

    private String failureMessage(RuntimeException error) {
        if (error instanceof DataBufferLimitException) return "附件超过迁移单件读取上限 " + maxBytes + " 字节";
        return error instanceof ApiException api ? api.code() + " " + api.getMessage() : error.getClass().getSimpleName();
    }

    /**
     * 复合标记仍保留原时间前缀，可兼容已登记的旧纯时间回执。
     */
    private String globalMarker(String updatedAt, String version) {
        return version == null || version.isBlank() ? updatedAt : updatedAt + "\nversion:" + version;
    }

    private record ProjectEntry(String nodeName, String path, String updatedAt) {
    }
}
