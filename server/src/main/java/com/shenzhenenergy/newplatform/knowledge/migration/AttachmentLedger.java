package com.shenzhenenergy.newplatform.knowledge.migration;

import com.shenzhenenergy.newplatform.core.ApiException;
import com.shenzhenenergy.newplatform.core.RecordDocument;
import com.shenzhenenergy.newplatform.core.Values;
import com.shenzhenenergy.newplatform.identity.AccessService;
import com.shenzhenenergy.newplatform.identity.Actor;
import com.shenzhenenergy.newplatform.knowledge.FileService;
import com.shenzhenenergy.newplatform.knowledge.KnowledgeService;
import com.shenzhenenergy.newplatform.knowledge.ProjectAuthorization;
import com.shenzhenenergy.newplatform.persistence.knowledge.KnowledgeData;
import com.shenzhenenergy.newplatform.persistence.knowledge.migration.AttachmentMapper;
import com.shenzhenenergy.newplatform.persistence.knowledge.migration.AttachmentRows.Original;
import com.shenzhenenergy.newplatform.persistence.knowledge.migration.AttachmentRows.Source;
import com.shenzhenenergy.newplatform.persistence.knowledge.migration.AttachmentRows.Version;
import com.shenzhenenergy.newplatform.persistence.shared.PersistenceSupport;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * 业务附件持久台账；原件IO在事务外，来源、文档版本与索引回执在同一事务内登记。
 */
@Service
public class AttachmentLedger {
    private final AttachmentMapper mapper;
    private final PersistenceSupport support;
    private final FileService files;
    private final KnowledgeService service;
    private final KnowledgeData knowledge;
    private final AccessService access;

    public AttachmentLedger(AttachmentMapper mapper, PersistenceSupport support, FileService files,
                            KnowledgeService service, KnowledgeData knowledge, AccessService access) {
        this.mapper = mapper;
        this.support = support;
        this.files = files;
        this.service = service;
        this.knowledge = knowledge;
        this.access = access;
    }

    private static String text(String value) {
        return value == null ? "" : value;
    }

    private static String hash(byte[] content) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content));
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    /**
     * 创建器只能执行资源数据库登记；已保存目标不会因再次扫描或项目改名而重新创建。
     */
    public String target(String kind, String key, Supplier<String> create) {
        return support.locked("attachment-target:" + kind + ":" + key, () -> {
            String existing = mapper.target(kind, key);
            if (existing != null) return existing;
            String id = create.get();
            mapper.insertTarget(kind, key, id);
            return id;
        });
    }

    /**
     * 金属轮次完整登记成功后才推进；空值表示新目标尚未完成历史扫描。
     */
    public String cursor(String kind, String key) {
        return text(mapper.cursor(kind, key));
    }

    public void advanceCursor(String kind, String key, String maximum) {
        if (maximum == null || maximum.isBlank()) return;
        support.locked("attachment-target:" + kind + ":" + key, () -> {
            if (mapper.target(kind, key) == null)
                throw new ApiException(409, "ATTACHMENT_TARGET_MISSING", "附件目标尚未登记，不能推进扫描水位");
            mapper.advanceCursor(kind, key, maximum);
            return null;
        });
    }

    public Map<String, Object> ingest(Actor actor, String resourceId, AttachmentSource source, byte[] bytes, String etag) {
        return ingest(actor, resourceId, source, bytes, etag, false);
    }

    /**
     * 相同来源和字节继续跟踪原任务；rebuild只重建同一文档，不增长来源版本。
     */
    public Map<String, Object> ingest(Actor actor, String resourceId, AttachmentSource source, byte[] bytes, String etag, boolean rebuild) {
        return ingest(actor, resourceId, source, bytes, etag, rebuild, true, null, false);
    }

    /**
     * 内置任务可登记新来源，但同内容复用到已有失败文档时也不得隐式重试。
     */
    public Map<String, Object> ingestScheduled(Actor actor, String resourceId, AttachmentSource source, byte[] bytes, String etag) {
        return ingestScheduled(actor, resourceId, source, bytes, etag, null, false);
    }

    Map<String, Object> ingestScheduled(Actor actor, String resourceId, AttachmentSource source, byte[] bytes,
                                        String etag, ProjectAuthorization projectScope, boolean timedInvestment) {
        return ingest(actor, resourceId, source, bytes, etag, false, false, projectScope, timedInvestment);
    }

    private Map<String, Object> ingest(Actor actor, String resourceId, AttachmentSource source, byte[] bytes,
                                       String etag, boolean rebuild, boolean repair, ProjectAuthorization projectScope,
                                       boolean timedInvestment) {
        access.require(actor, resourceId, "EDIT");
        String key = sourceKey(source);
        if (bytes == null || bytes.length == 0) throw new ApiException(400, "VALIDATION_FAILED", "附件内容不能为空");
        if (bytes.length > files.maxBytes()) throw new ApiException(413, "VALIDATION_FAILED", "文件超过平台上传限制");
        String digest = hash(bytes);
        Original original = support.locked("attachment-original:" + resourceId + ":" + digest + ":" + bytes.length, () -> {
            Original row = mapper.original(resourceId, digest, bytes.length);
            if (row != null) return row;
            row = new Original();
            row.id = Values.id();
            row.resourceId = resourceId;
            row.sha256 = digest;
            row.sizeBytes = bytes.length;
            row.fileId = Values.id();
            mapper.insertOriginal(row);
            return row;
        });
        // 文件写入任务冻结首次存储位置，崩溃在原件上传后也能按原ID恢复。
        files.persistMigration(actor, original.fileId, source.fileName(), bytes);
        var file = files.entry(original.fileId);
        var prepared = new KnowledgeService.PreparedDocument(file.id(), file.ownerId(), source.fileName());
        return support.locked("attachment-ledger:" + resourceId, () -> {
            // 并发任务可能在本次上传期间刚创建同内容全局文档，锁内重新读取其持久映射。
            original.documentId = mapper.original(resourceId, digest, bytes.length).documentId;
            Source row = mapper.source(resourceId, key);
            Version previous = row == null ? null : mapper.current(row.id);
            if (previous != null && original.id.equals(previous.originalId) && currentDocument(previous).isPresent()) {
                // 不用旧URL的ETag校验新URL；完整取件确认相同内容后可保存新URL的回执。
                if (sameSource(previous, source)) {
                    mapper.updateEtag(row.id, row.currentRevision, text(etag));
                    if (!row.active) {
                        row.active = true;
                        mapper.updateSource(row);
                    }
                    return follow(actor, previous, rebuild, repair);
                }
                Version next = snapshot(row, source, original, currentDocument(previous).orElseThrow().data(), etag);
                append(row, next);
                return follow(actor, next, rebuild, repair);
            }
            if (row == null) {
                row = new Source();
                row.id = Values.id();
                row.resourceId = resourceId;
                row.sourceKey = key;
                row.kind = source.kind();
                row.active = true;
                mapper.insertSource(row);
            }
            String documentId;
            if ("GLOBAL".equals(source.kind())) {
                documentId = original.documentId;
                // 管理员可能已把普通文档换为其他原件；新来源不能沿旧canonical指向另一份内容。
                if (documentId != null && knowledge.findDocument(documentId).filter(doc -> resourceId.equals(doc.resourceId())
                        && original.fileId.equals(Values.text(doc.data(), "fileId"))).isEmpty()) documentId = null;
            } else
                documentId = previous != null && knowledge.findDocument(previous.documentId).isPresent() ? previous.documentId : null;
            Map<String, Object> document;
            if ("GLOBAL".equals(source.kind()) && documentId != null) {
                document = knowledge.getDocument(documentId).data();
            } else {
                document = projectScope == null ? service.persistPreparedDocument(actor, resourceId, prepared, documentId)
                        : service.persistPreparedDocument(actor, resourceId, prepared, documentId, projectScope, timedInvestment);
                documentId = Values.text(document, "id");
                if ("GLOBAL".equals(source.kind())) mapper.originalDocument(original.id, documentId);
            }
            Version next = snapshot(row, source, original, document, etag);
            append(row, next);
            return follow(actor, next, rebuild, repair);
        });
    }

    /**
     * 已登记版本不探测原件或索引，不恢复失败任务；旧全局回执仅补记版本标记。
     */
    public Optional<Map<String, Object>> registered(Actor actor, String resourceId, AttachmentSource source) {
        access.require(actor, resourceId, "EDIT");
        Source row = mapper.source(resourceId, sourceKey(source));
        if (row == null) return Optional.empty();
        Version version = mapper.current(row.id);
        if (version == null) return Optional.empty();
        String marker = text(source.updatedAt());
        boolean pathChanged = !Objects.equals(version.sourcePath, source.sourcePath());
        boolean stableGlobalVersion = "GLOBAL".equals(source.kind()) && !text(source.externalId()).isBlank()
                && marker.contains("\nversion:") && Objects.equals(version.updatedAt, marker);
        if (pathChanged && !stableGlobalVersion) return Optional.empty();
        boolean legacy = "GLOBAL".equals(source.kind()) && !text(version.updatedAt).contains("\nversion:")
                && marker.startsWith(text(version.updatedAt) + "\nversion:");
        // 缺少版本信号不是正文变更；全局版本字段暂缺时也保留已保存的业务版本基线。
        boolean omitted = marker.isBlank() || "GLOBAL".equals(source.kind()) && !marker.contains("\nversion:")
                && text(version.updatedAt).startsWith(marker + "\nversion:");
        if (!Objects.equals(text(version.updatedAt), marker) && !legacy && !omitted) return Optional.empty();
        var document = currentDocument(version);
        if (pathChanged) {
            // 稳定来源的同一明确版本仅轮换下载地址，冻结新来源修订并隔离旧URL的ETag。
            Map<String, Object> documentSnapshot = document.map(RecordDocument::data).orElse(Map.of(
                    "id", version.documentId, "sourceVersion", version.sourceVersion, "jobId", text(version.jobId)));
            support.locked("attachment-ledger:" + resourceId, () -> {
                Original original = mapper.original(resourceId, version.sha256, version.sizeBytes);
                append(row, snapshot(row, source, original, documentSnapshot, ""));
                return null;
            });
        } else if (legacy || !row.active) {
            support.locked("attachment-ledger:" + resourceId, () -> {
                if (legacy) mapper.updateMarker(row.id, row.currentRevision, marker);
                if (!row.active) {
                    row.active = true;
                    mapper.updateSource(row);
                }
                return null;
            });
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("status", document.map(doc -> Values.text(doc.data(), "status")).orElse("MISSING"));
        result.put("fileId", version.fileId);
        result.put("documentId", version.documentId);
        result.put("sourceVersion", version.sourceVersion);
        result.put("jobId", document.map(doc -> Values.text(doc.data(), "jobId")).orElse(text(version.jobId)));
        return Optional.of(result);
    }

    /**
     * 仅当前URL、原件和已成功索引均可用时发送条件请求；缺失时必须重新下载补齐。
     */
    public Optional<String> conditionalEtag(String resourceId, AttachmentSource source) {
        Source row = mapper.source(resourceId, sourceKey(source));
        if (row == null || !row.active) return Optional.empty();
        Version version = mapper.current(row.id);
        if (version == null || text(version.etag).isBlank() || !Objects.equals(version.sourcePath, source.sourcePath()))
            return Optional.empty();
        var document = currentDocument(version);
        if (document.isEmpty() || !"INDEXED".equals(Values.text(document.get().data(), "status"))
                || Values.text(document.get().data(), "activeGeneration").isBlank()) return Optional.empty();
        var job = knowledge.findJob(Values.text(document.get().data(), "jobId"));
        if (job.isEmpty() || !"SUCCEEDED".equals(Values.text(job.get().data(), "status"))) return Optional.empty();
        try (var checked = files.openSource(version.fileId)) {
            checked.path();
        } catch (ApiException unavailable) {
            if (unavailable.status() == 404) return Optional.empty();
            throw unavailable;
        }
        return Optional.of(version.etag);
    }

    /**
     * 收到304或仅重建向量时再次核对原件；没有可恢复原件时明确要求无条件下载。
     */
    public Map<String, Object> resume(Actor actor, String resourceId, AttachmentSource source, boolean rebuild) {
        return resume(actor, resourceId, source, rebuild, true);
    }

    /**
     * 新版本条件下载命中304时只登记来源属性，不触发旧任务修复。
     */
    public Map<String, Object> resumeScheduled(Actor actor, String resourceId, AttachmentSource source) {
        return resume(actor, resourceId, source, false, false);
    }

    /**
     * 显式完整重建漏返的现存文档，沿用当前fileId和来源版本，并同步所有相关任务回执。
     */
    public Map<String, Object> rebuildExisting(Actor actor, String resourceId, String documentId) {
        access.require(actor, resourceId, "EDIT");
        return support.locked("attachment-ledger:" + resourceId, () -> {
            var document = knowledge.getDocument(documentId);
            if (!resourceId.equals(document.resourceId()))
                throw new ApiException(400, "VALIDATION_FAILED", "文档不属于当前知识空间");
            String status = Values.text(document.data(), "status");
            String jobId = Values.text(document.data(), "jobId");
            if (!List.of("QUEUED", "RUNNING").contains(status)) {
                jobId = Values.text(service.retryDocument(actor, resourceId, documentId), "id");
                status = "QUEUED";
            }
            long version = Values.number(document.data(), "sourceVersion", 1);
            mapper.updateJob(resourceId, documentId, version, jobId);
            return Map.of("status", status, "fileId", Values.text(document.data(), "fileId"),
                    "documentId", documentId, "sourceVersion", version, "jobId", jobId);
        });
    }

    private Map<String, Object> resume(Actor actor, String resourceId, AttachmentSource source, boolean rebuild, boolean repair) {
        access.require(actor, resourceId, "EDIT");
        String key = sourceKey(source);
        Source row = mapper.source(resourceId, key);
        Version version = row == null ? null : mapper.current(row.id);
        if (row == null || !row.active || version == null || !Objects.equals(version.sourcePath, source.sourcePath()))
            throw new ApiException(409, "ATTACHMENT_DOWNLOAD_REQUIRED", "附件没有匹配当前URL的原件回执，须无条件下载");
        try (var checked = files.openSource(version.fileId)) {
            checked.path();
        }
        return support.locked("attachment-ledger:" + resourceId, () -> {
            Source latest = mapper.source(resourceId, key);
            if (latest == null || !latest.active || latest.currentRevision != row.currentRevision)
                throw new ApiException(409, "ATTACHMENT_SOURCE_CHANGED", "附件来源已变更，请重新获取清单");
            Version current = mapper.current(latest.id);
            if (!sameSource(current, source)) {
                var document = currentDocument(current).orElseThrow(() -> new ApiException(409, "ATTACHMENT_DOCUMENT_MISSING", "附件目标文档或版本缺失，须重新登记原件"));
                Original original = mapper.original(resourceId, current.sha256, current.sizeBytes);
                Version next = snapshot(latest, source, original, document.data(), current.etag);
                append(latest, next);
                current = next;
            }
            return follow(actor, current, rebuild, repair);
        });
    }

    /**
     * 只有明确的撤回操作才取消当前关联；扫描缺项或阶段失败不得调用此方法。
     */
    public void withdraw(Actor actor, String resourceId, AttachmentSource source) {
        access.require(actor, resourceId, "EDIT");
        String key = sourceKey(source);
        support.locked("attachment-ledger:" + resourceId, () -> {
            Source row = mapper.source(resourceId, key);
            if (row != null && row.active) {
                row.active = false;
                mapper.updateSource(row);
            }
            return null;
        });
    }

    /**
     * 项目/金属返回指定版本的冻结来源；全局返回仍指向该内容的来源，供索引及引用使用。
     */
    public List<Map<String, Object>> sources(String resourceId, String documentId, long version) {
        return mapper.sources(resourceId, documentId, version).stream().map(support::map).toList();
    }

    /**
     * 区分普通文档没有台账和全局最后来源已切走，阻止孤立旧向量继续命中。
     */
    public boolean retiredGlobal(String resourceId, String documentId, long version) {
        return mapper.retiredGlobal(resourceId, documentId, version);
    }

    private Map<String, Object> follow(Actor actor, Version version, boolean rebuild, boolean repair) {
        var document = currentDocument(version).orElseThrow(() -> new ApiException(409, "ATTACHMENT_DOCUMENT_MISSING", "附件目标文档或版本缺失，须重新登记原件"));
        String status = Values.text(document.data(), "status");
        String jobId = Values.text(document.data(), "jobId");
        if (repair) {
            var job = knowledge.findJob(jobId);
            boolean incomplete = "INDEXED".equals(status) && (Values.text(document.data(), "activeGeneration").isBlank()
                    || job.isEmpty() || !"SUCCEEDED".equals(Values.text(job.get().data(), "status")));
            if (List.of("FAILED", "INTERRUPTED").contains(status) || (rebuild || incomplete) && !List.of("QUEUED", "RUNNING").contains(status)) {
                Map<String, Object> retried = service.retryDocument(actor, version.resourceId, version.documentId);
                jobId = Values.text(retried, "id");
                status = "QUEUED";
            }
        }
        if (!Objects.equals(jobId, version.jobId))
            mapper.updateJob(version.resourceId, version.documentId, version.sourceVersion, jobId);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("status", status);
        result.put("fileId", version.fileId);
        result.put("documentId", version.documentId);
        result.put("sourceVersion", version.sourceVersion);
        result.put("jobId", jobId);
        return result;
    }

    private Optional<RecordDocument> currentDocument(Version version) {
        return knowledge.findDocument(version.documentId).filter(doc -> version.resourceId.equals(doc.resourceId())
                && Values.number(doc.data(), "sourceVersion", 0) == version.sourceVersion
                && version.fileId.equals(Values.text(doc.data(), "fileId")));
    }

    private void append(Source row, Version version) {
        mapper.insertVersion(version);
        row.currentRevision = version.revision;
        row.active = true;
        mapper.updateSource(row);
    }

    private Version snapshot(Source row, AttachmentSource source, Original original, Map<String, Object> document, String etag) {
        Version next = new Version();
        next.sourceId = row.id;
        next.revision = row.currentRevision + 1;
        next.resourceId = row.resourceId;
        next.kind = source.kind();
        next.originalId = original.id;
        next.fileId = original.fileId;
        next.documentId = Values.text(document, "id");
        next.sourceVersion = Values.number(document, "sourceVersion", 1);
        next.jobId = Values.text(document, "jobId");
        next.sha256 = original.sha256;
        next.sizeBytes = original.sizeBytes;
        next.etag = text(etag);
        next.projectId = source.projectId();
        next.projectName = source.projectName();
        next.stageCode = source.stageCode();
        next.stageName = source.stageName();
        next.nodeName = source.nodeName();
        next.externalId = source.externalId();
        next.sourcePath = source.sourcePath();
        next.category = source.category();
        next.fileName = source.fileName();
        next.updatedAt = source.updatedAt();
        return next;
    }

    private boolean sameSource(Version previous, AttachmentSource source) {
        return Objects.equals(previous.projectId, source.projectId()) && Objects.equals(previous.projectName, source.projectName())
                && Objects.equals(previous.stageCode, source.stageCode()) && Objects.equals(previous.stageName, source.stageName())
                && Objects.equals(previous.nodeName, source.nodeName()) && Objects.equals(previous.externalId, source.externalId())
                && Objects.equals(previous.sourcePath, source.sourcePath()) && Objects.equals(previous.category, source.category())
                && Objects.equals(previous.fileName, source.fileName()) && Objects.equals(previous.updatedAt, source.updatedAt());
    }

    /**
     * JSON数组保留各字段边界，摘要避免完整URL超过数据库B-tree键长度。
     */
    private String sourceKey(AttachmentSource source) {
        Object identity = switch (source.kind()) {
            case "PROJECT" -> {
                if (text(source.projectId()).isBlank() || source.stageCode() == null || text(source.sourcePath()).isBlank())
                    throw new ApiException(400, "VALIDATION_FAILED", "项目附件缺少项目、阶段或来源路径");
                yield List.of(source.kind(), source.projectId(), source.stageCode(), text(source.nodeName()), source.sourcePath());
            }
            case "GLOBAL" -> {
                String id = text(source.externalId()).isBlank() ? text(source.sourcePath()) : source.externalId();
                if (id.isBlank() || text(source.category()).isBlank())
                    throw new ApiException(400, "VALIDATION_FAILED", "全局附件缺少来源标识或类别");
                yield List.of(source.kind(), source.category(), id);
            }
            case "MIMS" -> {
                if (text(source.externalId()).isBlank())
                    throw new ApiException(400, "VALIDATION_FAILED", "金属附件缺少外部附件ID");
                yield List.of(source.kind(), source.externalId());
            }
            default -> throw new ApiException(400, "VALIDATION_FAILED", "不支持的附件业务来源");
        };
        return hash(support.json(identity).getBytes(StandardCharsets.UTF_8));
    }
}
