package com.shenzhenenergy.newplatform.knowledge;

import com.shenzhenenergy.newplatform.core.ApiException;
import com.shenzhenenergy.newplatform.core.PageRequest;
import com.shenzhenenergy.newplatform.core.PageResult;
import com.shenzhenenergy.newplatform.core.Values;
import com.shenzhenenergy.newplatform.identity.AccessService;
import com.shenzhenenergy.newplatform.identity.Actor;
import com.shenzhenenergy.newplatform.identity.ExecutionScope;
import com.shenzhenenergy.newplatform.knowledge.storage.FileStorageService;
import com.shenzhenenergy.newplatform.knowledge.storage.MaterializedFile;
import com.shenzhenenergy.newplatform.knowledge.storage.StorageReference;
import com.shenzhenenergy.newplatform.persistence.files.FileData;
import com.shenzhenenergy.newplatform.persistence.knowledge.KnowledgeData;
import com.shenzhenenergy.newplatform.persistence.shared.PersistenceSupport;
import org.apache.tika.Tika;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipInputStream;

/** 持久文件和成果存储；运行目录与历史文件分离且所有读取经过身份校验。 */
@Service
public class FileService {
    private final FileData data;
    private final PersistenceSupport support;
    private final KnowledgeData knowledge;
    private final AccessService access;
    private final Path root;
    private final long maxBytes;
    private final FileStorageService storage;
    private final PersonalFileCatalog catalog;
    private final Object[] migrationWriteLocks = java.util.stream.Stream.generate(Object::new).limit(64).toArray();

    /** 由平台统一运行根目录划分文件区及每个 Run 的独立工作区。 */
    @Autowired
    public FileService(FileData data, PersistenceSupport support, AccessService access,
                       @Value("${platform.runtime-directory}") String directory,
                       @Value("${platform.files.max-bytes:67108864}") long maxBytes,
                       FileStorageService storage, PersonalFileCatalog catalog, KnowledgeData knowledge) {
        this.data = data; this.support = support; this.knowledge = knowledge;
        this.access = access;
        this.root = Path.of(directory).toAbsolutePath().normalize();
        this.maxBytes = maxBytes; this.storage = storage; this.catalog = catalog;
    }

    /** 返回上传字节限制，供流式 multipart 聚合前执行相同限制。 */
    public long maxBytes() { return maxBytes; }

    /** 启动核对文件与元数据的跨资源写入，真实文件完整时才能补全元数据。 */
    @jakarta.annotation.PostConstruct
    public void recoverWrites() {
        for (var job : data.listUnfinishedFileWriteJobs()) {
            if ("SUCCEEDED".equals(Values.text(job.data(), "status"))) continue;
            var file = support.convert(Values.object(job.data(), "file"), KnowledgeTypes.FileEntry.class);
            try (MaterializedFile verified = storage.open(reference(file), file.size(), file.sha256())) {
                // 只有真实对象大小和摘要都通过，才补偿数据库元数据，默认后端变化不影响恢复。
                verified.path();
                support.locked("personal-files:" + file.ownerId(), () -> {
                    if (!data.fileRecordExists(file.id())) data.createFile(file.id(), file.ownerId(), "", support.map(file));
                    else data.getFile(file.id());
                    if (job.data().containsKey("relativePath")) catalog.recoverUpload(file, Values.text(job.data(), "relativePath"));
                    return null;
                });
                writeState(file, "SUCCEEDED", "", "");
            } catch (RuntimeException failure) {
                writeState(file, "FAILED", errorCode(failure), "文件恢复检查失败：" + failure.getClass().getSimpleName());
            }
        }
    }

    /** 保存用户明确上传的文件，名称仅作为元数据，不能影响存储路径。 */
    public Map<String, Object> upload(Actor actor, String name, byte[] bytes) {
        return persist(actor, "", name, null, bytes, "UPLOAD");
    }

    /**
     * 迁移台账先预留ID；补写和恢复始终使用该ID及首次冻结的存储位置，不创建个人目录入口。
     */
    public Map<String, Object> persistMigration(Actor actor, String fileId, String rawName, byte[] bytes) {
        safeId(fileId);
        // 固定进程内锁减少重复IO；跨进程由数据库正文幂等或S3条件创建保护同一持久ID。
        synchronized (migrationWriteLocks[(fileId.hashCode() & Integer.MAX_VALUE) % migrationWriteLocks.length]) {
            if (bytes == null || bytes.length == 0)
                throw new ApiException(400, "VALIDATION_FAILED", "文件内容不能为空");
            if (bytes.length > maxBytes) throw new ApiException(413, "VALIDATION_FAILED", "文件超过平台上传限制");
            String digest = hash(bytes);
            KnowledgeTypes.FileEntry file = support.locked("file-write-job:" + fileId, () -> {
                var staged = data.findFileWriteJob(fileId);
                if (staged.isPresent()) {
                    var existing = support.convert(Values.object(staged.get().data(), "file"), KnowledgeTypes.FileEntry.class);
                    if (!digest.equals(existing.sha256()) || bytes.length != existing.size())
                        throw new ApiException(409, "CONTENT_CONFLICT", "迁移文件ID已绑定其他内容");
                    return existing;
                }
                if (data.fileRecordExists(fileId))
                    throw new ApiException(409, "DELETED_RECORD", "迁移文件记录已存在且缺少原始写入任务，不能隐式替换");
                String name = rawName == null ? "file" : rawName.replace('\\', '/');
                name = name.substring(name.lastIndexOf('/') + 1).replaceAll("[\\p{Cntrl}]", "_");
                if (name.isBlank()) name = "file";
                if (name.length() > 240) name = name.substring(name.length() - 240);
                var reserved = new KnowledgeTypes.FileEntry(fileId, name, bytes.length, new Tika().detect(bytes, name), digest,
                        actor.userId(), "", "MIGRATION", Instant.now().toString(), storage.newReference(fileId));
                data.createFileWriteJob(fileId, actor.userId(), "", new LinkedHashMap<>(Map.of(
                        "id", fileId, "status", "STAGED", "file", support.map(reserved))));
                return reserved;
            });
            try {
                boolean present;
                try (var verified = storage.open(reference(file), file.size(), file.sha256())) {
                    verified.path();
                    present = true;
                } catch (ApiException missing) {
                    if (missing.status() != 404) throw missing;
                    present = false;
                }
                if (!present) storage.writeMigration(reference(file), bytes, file.mimeType(), file.sha256());
                support.locked("personal-files:" + file.ownerId(), () -> {
                    if (!data.fileRecordExists(fileId)) data.createFile(fileId, file.ownerId(), "", support.map(file));
                    else data.getFile(fileId);
                    return null;
                });
                writeState(file, "SUCCEEDED", "", "");
                return publicEntry(file);
            } catch (RuntimeException failure) {
                try {
                    writeState(file, "FAILED", errorCode(failure), "迁移原件恢复失败：" + failure.getClass().getSimpleName());
                } catch (RuntimeException stateFailure) {
                    failure.addSuppressed(stateFailure);
                }
                throw failure;
            }
        }
    }

    /** 保存用户显式选择的相对目录；路径校验先于对象存储写入，单文件仍可使用原接口。 */
    public Map<String, Object> upload(Actor actor, String name, byte[] bytes, String relativePath) {
        String relative = PersonalFileCatalog.path(relativePath);
        if (!relative.isBlank() && !relative.substring(relative.lastIndexOf('/') + 1).equals(name))
            throw new ApiException(400, "VALIDATION_FAILED", "相对路径的文件名与上传文件不一致");
        return persist(actor, "", name, null, bytes, "UPLOAD", relative);
    }

    /** 将真实生成的成果持久化并返回可下载引用，不把临时路径当成果。 */
    public Map<String, Object> createArtifact(ExecutionScope scope, String name, String mimeType, byte[] content) {
        access.requireUse(scope, scope.entryResourceId());
        validateArtifact(name, content);
        return persist(scope.actor(), scope.runId(), name, mimeType, content, "ARTIFACT");
    }

    /** 发布当前 Run 内的已有文件；读取有界，调用者不能选择其他运行或宿主机文件。 */
    public Map<String, Object> createArtifactFromFile(ExecutionScope scope, String filePath, String name) {
        access.requireUse(scope, scope.entryResourceId());
        if (filePath == null || filePath.isBlank())
            throw new ApiException(422, "VALIDATION_FAILED", "filePath 必须是当前运行工作区内的相对文件路径");
        final Path relative;
        try { relative = Path.of(filePath.replace('\\', '/')); }
        catch (InvalidPathException e) { throw new ApiException(422, "VALIDATION_FAILED", "成果文件路径不合法"); }
        Path working = workingDirectory(scope.runId());
        Path source = working.resolve(relative).normalize();
        if (relative.isAbsolute() || !source.startsWith(working) || source.equals(working))
            throw new ApiException(422, "VALIDATION_FAILED", "成果文件必须位于当前运行工作区内");
        for (Path current = source; current != null && current.startsWith(working); current = current.getParent())
            if (Files.isSymbolicLink(current)) throw new ApiException(422, "VALIDATION_FAILED", "成果文件及目录不能为符号链接");
        if (!Files.isRegularFile(source, LinkOption.NOFOLLOW_LINKS))
            throw new ApiException(422, "ARTIFACT_INVALID", "成果路径必须指向已存在的普通文件");
        int limit = (int) Math.min(maxBytes, 32L * 1024 * 1024);
        try {
            if (!source.toRealPath().startsWith(working.toRealPath()))
                throw new ApiException(422, "VALIDATION_FAILED", "成果文件必须位于当前运行工作区内");
            if (Files.size(source) > limit) throw new ApiException(413, "VALIDATION_FAILED", "成果文件超过大小限制");
            byte[] bytes = RunArtifactReader.read(working, working.relativize(source), limit);
            String sourceName = source.getFileName().toString();
            String deliveredName = name == null || name.isBlank() ? sourceName : name.replace('\\', '/');
            deliveredName = deliveredName.substring(deliveredName.lastIndexOf('/') + 1);
            if (deliveredName.isBlank()) throw new ApiException(422, "VALIDATION_FAILED", "成果文件名不能为空");
            // 改名只影响显示名，保留源扩展名以复用真实 PDF/Office 的格式校验。
            int sourceDot = sourceName.lastIndexOf('.'), nameDot = deliveredName.lastIndexOf('.');
            if (sourceDot > 0) deliveredName = (nameDot > 0 ? deliveredName.substring(0, nameDot) : deliveredName) + sourceName.substring(sourceDot);
            return createArtifact(scope, deliveredName, null, bytes);
        } catch (IOException e) { throw new ApiException(422, "FILE_READ_FAILED", "无法读取当前运行中的成果文件"); }
    }

    /** 列出当前用户自有文件，不因管理员身份暴露其他用户附件。 */
    public List<Map<String, Object>> list(Actor actor) {
        return data.listFilesByOwner(actor.userId()).stream()
                .map(r -> entry(r.id())).filter(file -> !"DELETED".equals(Values.text(catalog.metadata(file), "lifecycle")))
                .map(this::publicEntry).toList();
    }

    /** 按本人、目录、显示名和生命周期查询；空目录限定根目录，省略目录查询全部。 */
    public Object list(Actor actor, PageRequest page, String q, String status, String directoryPath) {
        var query = new com.shenzhenenergy.newplatform.persistence.files.FileMapper.CatalogQuery();
        query.ownerId = actor.userId(); query.page = page; query.q = q; query.status = status;
        query.directoryPath = directoryPath == null ? null : PersonalFileCatalog.path(directoryPath);
        // 生命周期过滤在SQL中先于计数和分页，避免删除入口占用页面或泄露总数。
        List<Map<String, Object>> items = data.queryFiles(query).stream()
                .map(record -> support.convert(record.data(), KnowledgeTypes.FileEntry.class)).map(this::publicEntry).toList();
        return page == null ? items : PageResult.of(page, items, data.countFiles(query));
    }

    /** 校验独立文件或知识原文访问权限；调用方须在响应、解析结束或取消时关闭读取句柄。 */
    public MaterializedFile openReadable(Actor actor, String fileId) {
        KnowledgeTypes.FileEntry file = readableEntry(actor, fileId);
        return storage.open(reference(file), file.size(), file.sha256());
    }

    /** 历史展示按当前本人/知识来源权限读取公开元数据，不加目录写锁或打开存储。 */
    public Map<String,Object> readableMetadata(Actor actor,String fileId) {
        return publicEntry(readableEntry(actor,fileId));
    }

    /** 在附件所属用户的目录锁及同一事务内复核原访问权限，并返回仅执行数据库写入的回调结果；空附件直接执行回调。 */
    public <T> T withAttachmentReferences(Actor actor, List<String> fileIds, java.util.function.Supplier<T> writeReferences) {
        if (fileIds == null || fileIds.isEmpty()) return writeReferences.get();
        List<String> ids = fileIds.stream().distinct().toList();
        List<String> owners = ids.stream().map(this::entry).map(KnowledgeTypes.FileEntry::ownerId).distinct().sorted().toList();
        // 与个人删除使用相同锁，并按固定顺序加锁；锁内只读元数据，禁止读取文件、S3或其他远端IO。
        return withOwnerLocks(owners, 0, () -> {
            for (String id : ids) readableEntry(actor, id);
            return writeReferences.get();
        });
    }

    private <T> T withOwnerLocks(List<String> owners, int index, java.util.function.Supplier<T> writeReferences) {
        if (index == owners.size()) return writeReferences.get();
        return support.locked("personal-files:" + owners.get(index), () -> withOwnerLocks(owners, index + 1, writeReferences));
    }

    /** 文件读取与附件受理共用原有元数据授权，授权检查不打开任何存储对象。 */
    private KnowledgeTypes.FileEntry readableEntry(Actor actor, String fileId) {
        KnowledgeTypes.FileEntry file = entry(fileId);
        if (!actor.userId().equals(file.ownerId())) {
            boolean allowed = knowledge.listDocumentsByFileId(fileId).stream()
                    .filter(r -> fileId.equals(Values.text(r.data(), "fileId")))
                    .anyMatch(r -> access.can(actor, r.resourceId(), "VIEW"));
            if (!allowed) allowed = knowledge.listDocumentVersionsByFileId(fileId).stream()
                    .filter(r -> fileId.equals(Values.text(r.data(), "fileId")))
                    .filter(r -> knowledge.findDocument(Values.text(r.data(), "id")).isPresent())
                    .anyMatch(r -> access.can(actor, r.resourceId(), "VIEW"));
            if (!allowed) throw new ApiException(403, "PERMISSION_DENIED", "没有文件或知识原文的独立访问权限");
        }
        return file;
    }

    /** 入库后台已完成知识权限检查后读取原文；临时副本由解析或OCR的try-with-resources释放。 */
    public MaterializedFile openSource(String fileId) {
        var file = entry(fileId);
        return storage.open(reference(file), file.size(), file.sha256());
    }

    /** 返回 Run 隔离工作目录，拒绝路径穿越及符号链接目录。 */
    public Path workingDirectory(String runId) {
        safeId(runId);
        return directory(root.resolve("workspaces").resolve(runId));
    }

    /** Run执行器已释放后清理该runId的临时目录；无返回值，持久成果files目录不参与清理。 */
    public void cleanupWorkingDirectory(String runId) {
        safeId(runId);
        Path target = root.resolve("workspaces").resolve(runId);
        // 不创建待清理目录；拒绝根目录、workspaces或Run目录被链接替换后指向外部。
        for (Path current = target; current != null && current.startsWith(root); current = current.getParent())
            if (Files.isSymbolicLink(current)) throw new ApiException(400, "VALIDATION_FAILED", "运行清理目录不能为符号链接");
        if (!Files.exists(target, LinkOption.NOFOLLOW_LINKS)) return;
        if (!Files.isDirectory(target, LinkOption.NOFOLLOW_LINKS))
            throw new ApiException(400, "VALIDATION_FAILED", "运行清理路径不是目录");
        try {
            // 默认不FOLLOW_LINKS，目录内的链接只删除链接本身，不访问其外部目标。
            Files.walkFileTree(target, new java.nio.file.SimpleFileVisitor<Path>() {
                /** 删除当前文件或链接，容忍同一Run的另一终态通知已完成删除。 */
                @Override
                public java.nio.file.FileVisitResult visitFile(Path file, java.nio.file.attribute.BasicFileAttributes attributes) throws IOException {
                    Files.deleteIfExists(file);
                    return java.nio.file.FileVisitResult.CONTINUE;
                }

                /** 并发清理导致节点消失时继续；其他访问失败保留原异常。 */
                @Override
                public java.nio.file.FileVisitResult visitFileFailed(Path file, IOException failure) throws IOException {
                    if (failure instanceof java.nio.file.NoSuchFileException) return java.nio.file.FileVisitResult.CONTINUE;
                    throw failure;
                }

                /** 子项清理后再删除目录，保持同一Run重复清理的幂等性。 */
                @Override
                public java.nio.file.FileVisitResult postVisitDirectory(Path directory, IOException failure) throws IOException {
                    if (failure != null && !(failure instanceof java.nio.file.NoSuchFileException)) throw failure;
                    Files.deleteIfExists(directory);
                    return java.nio.file.FileVisitResult.CONTINUE;
                }
            });
        } catch (java.nio.file.NoSuchFileException ignored) {
            // 重复终态通知可与同一Run清理重叠；目录已经消失时无需恢复或创建。
            if (Files.exists(target, LinkOption.NOFOLLOW_LINKS))
                throw new java.io.UncheckedIOException("清理运行临时目录时文件消失", ignored);
        } catch (IOException failure) {
            throw new java.io.UncheckedIOException("清理运行临时目录失败", failure);
        }
    }

    /** 读取文件元数据；HTTP 调用应先通过openReadable验证权限。 */
    public KnowledgeTypes.FileEntry entry(String fileId) {
        safeId(fileId);
        return support.convert(data.getFile(fileId).data(), KnowledgeTypes.FileEntry.class);
    }

    /** 输出稳定文件引用，省略磁盘位置和无关身份字段。 */
    public Map<String, Object> publicEntry(KnowledgeTypes.FileEntry file) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("id", file.id()); result.put("name", file.name()); result.put("size", file.size());
        result.put("mimeType", file.mimeType()); result.put("sha256", file.sha256());
        result.put("runId", file.runId()); result.put("category", file.category()); result.put("createdAt", file.createdAt());
        result.put("downloadUrl", "/api/files/" + file.id() + "/download");
        result.put("previewUrl", "/api/files/" + file.id() + "/preview");
        Map<String, Object> metadata = catalog.metadata(file);
        result.putAll(metadata);
        result.put("name", Values.text(metadata, "displayName", file.name()));
        result.put("referenceKinds", catalog.references(file));
        return result;
    }

    private Map<String, Object> persist(Actor actor, String runId, String rawName, String mime,
                                       byte[] bytes, String category) {
        return persist(actor, runId, rawName, mime, bytes, category, null);
    }

    private Map<String, Object> persist(Actor actor, String runId, String rawName, String mime,
                                       byte[] bytes, String category, String relativePath) {
        if (bytes == null || bytes.length == 0) throw new ApiException(400, "VALIDATION_FAILED", "文件内容不能为空");
        if (bytes.length > maxBytes) throw new ApiException(413, "VALIDATION_FAILED", "文件超过平台上传限制");
        String name = rawName == null ? "file" : rawName.replace('\\', '/');
        name = name.substring(name.lastIndexOf('/') + 1).replaceAll("[\\p{Cntrl}]", "_");
        if (name.isBlank()) name = "file";
        if (name.length() > 240) name = name.substring(name.length() - 240);
        String id = Values.id();
        String detected = new Tika().detect(bytes, name);
        String type = mime == null || mime.isBlank() ? detected : mime;
        KnowledgeTypes.FileEntry file = new KnowledgeTypes.FileEntry(id, name, bytes.length, type, hash(bytes), actor.userId(),
                runId, category, Instant.now().toString(), storage.newReference(id));
        // 先保存完整后端引用；远端成功但数据库失败时，重启能核对对象并补全元数据。
        Map<String, Object> staged = new LinkedHashMap<>(Map.of("id", id, "status", "STAGED", "file", support.map(file)));
        if (relativePath != null) staged.put("relativePath", relativePath);
        data.createFileWriteJob( id, actor.userId(), "", staged);
        try {
            storage.write(reference(file), bytes, type, file.sha256());
            // 文件记录与虚拟目录在同一短事务中可见，崩溃恢复从冻结相对路径补齐，而不是丢回根目录。
            support.locked("personal-files:" + actor.userId(), () -> {
                data.createFile( id, actor.userId(), "", support.map(file));
                if (relativePath != null) catalog.uploaded(actor, id, file.name(), relativePath);
                return null;
            });
            writeState(file, "SUCCEEDED", "", "");
            return publicEntry(file);
        } catch (RuntimeException failure) {
            // 不删除已写成功的对象；持久任务保留真实失败供下次恢复，数据库不可用时仍保留原STAGED。
            try { writeState(file, "FAILED", errorCode(failure), "文件持久化失败：" + failure.getClass().getSimpleName()); }
            catch (RuntimeException stateFailure) { failure.addSuppressed(stateFailure); }
            throw failure;
        }
    }

    private void writeState(KnowledgeTypes.FileEntry file, String status, String errorCode, String error) {
        Map<String, Object> state = new LinkedHashMap<>(data.getFileWriteJob( file.id()).data());
        state.putAll(Map.of("id", file.id(), "status", status, "file", support.map(file),
                "errorCode", errorCode, "error", error, "updatedAt", Instant.now().toString()));
        data.saveFileWriteJob( file.id(), file.ownerId(), "", state);
    }

    private StorageReference reference(KnowledgeTypes.FileEntry file) {
        if(file.storage()==null)throw new ApiException(500,"FILE_STORAGE_NOT_CONFIGURED","文件缺少数据库存储引用");
        return file.storage();
    }

    private String errorCode(RuntimeException failure) {
        return failure instanceof ApiException api ? api.code() : "FILE_STORAGE_FAILED";
    }

    private Path directory(Path path) {
        try {
            Files.createDirectories(path);
            for (Path current = path; current != null && current.startsWith(root); current = current.getParent())
                if (Files.isSymbolicLink(current)) throw new ApiException(400, "VALIDATION_FAILED", "文件目录不能为符号链接");
            return path;
        } catch (IOException e) { throw new ApiException(500, "FILE_STORAGE_FAILED", "无法创建文件目录"); }
    }

    private void safeId(String id) {
        if (id == null || !id.matches("[A-Za-z0-9_-]{1,128}"))
            throw new ApiException(400, "VALIDATION_FAILED", "文件或运行标识不合法");
    }

    private void validateArtifact(String name, byte[] bytes) {
        if (bytes == null || bytes.length == 0) throw new ApiException(400, "VALIDATION_FAILED", "成果内容为空");
        String lower = name == null ? "" : name.toLowerCase(java.util.Locale.ROOT);
        if (lower.endsWith(".pdf") && (bytes.length < 5 || !new String(bytes, 0, 5, java.nio.charset.StandardCharsets.US_ASCII).equals("%PDF-")))
            throw new ApiException(422, "ARTIFACT_INVALID", "生成的 PDF 缺少合法文件头");
        if (lower.endsWith(".pdf")) {
            try (var pdf = org.apache.pdfbox.Loader.loadPDF(bytes)) {
                if (pdf.getNumberOfPages() < 1) throw new ApiException(422, "ARTIFACT_INVALID", "生成的 PDF 没有页面");
            } catch (IOException e) { throw new ApiException(422, "ARTIFACT_INVALID", "生成的 PDF 无法打开"); }
        }
        String required = lower.endsWith(".docx") ? "word/document.xml" : lower.endsWith(".xlsx") ? "xl/workbook.xml"
                : lower.endsWith(".pptx") ? "ppt/presentation.xml" : "";
        if (!required.isEmpty()) {
            List<String> names = new ArrayList<>();
            try (var zip = new ZipInputStream(new ByteArrayInputStream(bytes))) {
                for (var item = zip.getNextEntry(); item != null && names.size() < 10000; item = zip.getNextEntry()) names.add(item.getName());
            } catch (IOException e) { throw new ApiException(422, "ARTIFACT_INVALID", "生成的 Office 文件不是有效 ZIP 容器"); }
            if (!names.contains(required) || !names.contains("[Content_Types].xml"))
                throw new ApiException(422, "ARTIFACT_INVALID", "生成的 Office 文件缺少必需内容");
            try (var office = org.apache.poi.openxml4j.opc.OPCPackage.open(new ByteArrayInputStream(bytes))) {
                office.getParts();
            } catch (Exception e) { throw new ApiException(422, "ARTIFACT_INVALID", "生成的 Office 文件结构无法打开"); }
        }
    }

    /** 计算正文摘要以便来源核对和遗忘审计，不存储凭证。 */
    static String hash(byte[] content) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content)); }
        catch (java.security.NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }
}
