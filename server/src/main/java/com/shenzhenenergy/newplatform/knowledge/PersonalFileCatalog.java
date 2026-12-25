package com.shenzhenenergy.newplatform.knowledge;

import com.shenzhenenergy.newplatform.core.ApiException;
import com.shenzhenenergy.newplatform.core.RecordDocument;
import com.shenzhenenergy.newplatform.persistence.files.FileData;
import com.shenzhenenergy.newplatform.persistence.knowledge.KnowledgeData;
import com.shenzhenenergy.newplatform.persistence.runtime.RuntimeData;
import com.shenzhenenergy.newplatform.persistence.assets.AssetData;
import com.shenzhenenergy.newplatform.persistence.shared.PersistenceSupport;
import com.shenzhenenergy.newplatform.core.Values;
import com.shenzhenenergy.newplatform.identity.AccessService;
import com.shenzhenenergy.newplatform.identity.Actor;
import org.springframework.stereotype.Service;
import java.time.Instant;
import java.util.*;

/** 个人虚拟目录和生命周期投影；目录路径只作元数据，不参与任何存储路径拼接。 */
@Service
public class PersonalFileCatalog {
    private final FileData data;
    private final PersistenceSupport support;
    private final KnowledgeData knowledge;
    private final RuntimeData runtime;
    private final AssetData assets;
    private final AccessService access;

    /** 注入文件关系表和跨域只读引用查询，保留既有个人所有权规则。 */
    public PersonalFileCatalog(FileData data, PersistenceSupport support, AccessService access, KnowledgeData knowledge, RuntimeData runtime, AssetData assets) { this.data=data; this.support=support; this.access=access; this.knowledge=knowledge; this.runtime=runtime; this.assets=assets; }

    /** 校验浏览器显式提交的相对路径，拒绝绝对路径、穿越和控制字符。 */
    public static String path(String raw) {
        if (raw == null || raw.isBlank()) return "";
        String value = raw.replace('\\', '/');
        if (value.length() > 2048 || value.startsWith("/") || value.endsWith("/") || value.matches("^[A-Za-z]:.*"))
            throw invalidPath();
        for (String part : value.split("/", -1))
            if (part.isBlank() || part.equals(".") || part.equals("..") || part.length() > 240
                    || part.chars().anyMatch(c -> Character.isISOControl(c))) throw invalidPath();
        return value;
    }

    /** 文件名必须是单一名称，显示重命名不修改知识版本中的原始名称。 */
    public static String name(String raw) {
        String value = path(raw);
        if (value.isBlank() || value.contains("/")) throw invalidPath();
        return value;
    }

    /** 补充个人入口字段；旧文件默认位于根目录且为有效状态。 */
    public Map<String, Object> metadata(KnowledgeTypes.FileEntry file) {
        var found = data.findPersonalEntryState( file.id());
        return found.map(RecordDocument::data).orElseGet(() -> placement(file.id(), file.name(), "", "ACTIVE"));
    }

    /** 保存上传时明确选择的相对路径，并建立所需的虚拟父目录。 */
    public void uploaded(Actor actor, String id, String fileName, String relativePath) {
        uploadedOwner(actor.userId(), id, fileName, relativePath);
    }

    /** 文件写入恢复仅补齐缺失的个人元数据，不重新激活用户已经移除的入口。 */
    void recoverUpload(KnowledgeTypes.FileEntry file, String relativePath) {
        if (data.findPersonalEntryState( file.id()).isEmpty()) uploadedOwner(file.ownerId(), file.id(), file.name(), relativePath);
    }

    private void uploadedOwner(String ownerId, String id, String fileName, String relativePath) {
        String relative = path(relativePath);
        String directory = relative.contains("/") ? relative.substring(0, relative.lastIndexOf('/')) : "";
        if (!relative.isBlank() && !name(relative.substring(relative.lastIndexOf('/') + 1)).equals(fileName))
            throw new ApiException(400, "VALIDATION_FAILED", "相对路径的文件名与上传文件不一致");
        support.locked("personal-files:" + ownerId, () -> {
            ensureFolders(ownerId, directory);
            data.savePersonalEntry( id, ownerId, "", placement(id, fileName, directory, "ACTIVE"));
            return null;
        });
    }

    /** 只列出本人有效虚拟目录，不扫描本机目录。 */
    public List<Map<String, Object>> folders(Actor actor) {
        return data.listFileFoldersByOwner(actor.userId()).stream()
                .map(RecordDocument::data).sorted(Comparator.comparing(r -> Values.text(r, "path"))).toList();
    }

    /** 显式创建目录及其父目录，返回该虚拟目录的元数据。 */
    public Map<String, Object> createFolder(Actor actor, String raw) {
        String directory = path(raw);
        if (directory.isBlank()) throw invalidPath();
        return support.locked("personal-files:" + actor.userId(), () -> {
            ensureFolders(actor, directory);
            return folders(actor).stream().filter(r -> directory.equals(Values.text(r, "path"))).findFirst().orElseThrow();
        });
    }

    /** 重命名或移动本人文件；原件 ID、对象存储键和已有业务引用均保持稳定。 */
    public Map<String, Object> update(Actor actor, String id, String displayName, String directoryPath) {
        String fileName = name(displayName), directory = path(directoryPath);
        return support.locked("personal-files:" + actor.userId(), () -> {
            var file = owned(actor, id);
            if ("DELETED".equals(Values.text(metadata(support.convert(file.data(), KnowledgeTypes.FileEntry.class)), "lifecycle")))
                throw new ApiException(404, "NO_DATA", "个人文件入口已移除");
            ensureFolders(actor, directory);
            return data.savePersonalEntry( id, actor.userId(), "", placement(id, fileName, directory, "ACTIVE")).data();
        });
    }

    /** 移除本人入口；被知识、运行附件、智能体头像或成果引用的原件继续保留。 */
    public Map<String, Object> remove(Actor actor, String id) {
        return support.locked("personal-files:" + actor.userId(), () -> removeOwned(actor, id));
    }

    /** 移动目录时同步更新后代元数据，拒绝移入自身子树及覆盖其他目录。 */
    public Map<String, Object> moveFolder(Actor actor, String id, String raw) {
        String target = path(raw);
        if (target.isBlank()) throw invalidPath();
        return support.locked("personal-files:" + actor.userId(), () -> {
            var folder = data.getFileFolder( id); access.requireOwner(actor, folder.ownerId());
            String old = Values.text(folder.data(), "path");
            if (old.equals(target)) return folder.data();
            if (target.startsWith(old + "/") || folders(actor).stream().anyMatch(r -> target.equals(Values.text(r, "path"))))
                throw new ApiException(409, "CONFLICT", "目标目录已存在或位于自身子目录");
            String parent = target.contains("/") ? target.substring(0, target.lastIndexOf('/')) : "";
            ensureFolders(actor, parent);
            // 子目录与个人入口引用目录ID；只移动根目录的父关联，后代展示路径由关系树推导。
            data.saveFileFolder(id, actor.userId(), "", folderData(id, target));
            return folderData(id, target);
        });
    }

    /** 递归移除个人目录入口，保留所有有业务引用的原件及审计。 */
    public Map<String, Object> removeFolder(Actor actor, String id) {
        return support.locked("personal-files:" + actor.userId(), () -> {
            var folder = data.getFileFolder( id); access.requireOwner(actor, folder.ownerId());
            String directory = Values.text(folder.data(), "path"); int removed = 0;
            for (var file : data.listFilesInFolderTree(actor.userId(), id)) {
                var meta = metadata(support.convert(file.data(), KnowledgeTypes.FileEntry.class));
                if (!"DELETED".equals(Values.text(meta, "lifecycle")) && within(Values.text(meta, "directoryPath"), directory)) {
                    removeOwned(actor, file.id()); removed++;
                }
            }
            for (var child : data.listFileFoldersByOwner(actor.userId()))
                if (within(Values.text(child.data(), "path"), directory)) data.deleteFileFolder(child.id());
            return Map.of("deleted", true, "removedFiles", removed);
        });
    }

    /** 计算既有业务引用类别，供删除决策及个人界面说明，不泄露其他资源正文。 */
    public List<String> references(KnowledgeTypes.FileEntry file) {
        List<String> result = new ArrayList<>();
        if (!knowledge.listDocumentsByFileId(file.id()).isEmpty() || !knowledge.listDocumentVersionsByFileId(file.id()).isEmpty()) result.add("KNOWLEDGE_SOURCE");
        if (runtime.hasFileAttachment(file.id())) result.add("RUN_ATTACHMENT");
        // 发布头像属于不可变版本，即使草稿已换图也不能误删旧版本仍需读取的原件。
        if (assets.hasAgentAvatarReference(file.id())) result.add("AGENT_AVATAR");
        if (!Objects.toString(file.runId(), "").isBlank() || "ARTIFACT".equals(file.category())) result.add("ARTIFACT");
        return List.copyOf(result);
    }

    private Map<String, Object> removeOwned(Actor actor, String id) {
        var record = owned(actor, id); var file = support.convert(record.data(), KnowledgeTypes.FileEntry.class);
        List<String> refs = references(file); var meta = metadata(file);
        if (!"DELETED".equals(Values.text(meta, "lifecycle")))
            data.savePersonalEntry(id, actor.userId(), "", placement(id, Values.text(meta, "displayName"), Values.text(meta, "directoryPath"), "DELETED"));
        // 无业务引用才删除原文件行；逻辑墓碑使预览、下载和后台读取保持一致。
        if (refs.isEmpty()) data.deleteFile( id);
        return Map.of("deleted", true, "lifecycle", "DELETED", "retainedForReferences", !refs.isEmpty(), "referenceKinds", refs);
    }

    private RecordDocument owned(Actor actor, String id) { var file = data.getFile( id); access.requireOwner(actor, file.ownerId()); return file; }
    private void ensureFolders(Actor actor, String directory) {
        ensureFolders(actor.userId(), directory);
    }
    private void ensureFolders(String ownerId, String directory) {
        if (directory.isBlank()) return;
        String prefix = "";
        for (String part : directory.split("/")) {
            prefix = prefix.isEmpty() ? part : prefix + "/" + part;
            if (data.findFileFolderByPath(ownerId, prefix).isEmpty()) { String id = Values.id(); data.createFileFolder(id, ownerId, "", folderData(id, prefix)); }
        }
    }
    private static boolean within(String value, String parent) { return value.equals(parent) || value.startsWith(parent + "/"); }
    private static Map<String, Object> folderData(String id, String path) { return Map.of("id", id, "path", path, "name", path.substring(path.lastIndexOf('/') + 1)); }
    private static Map<String, Object> placement(String id, String name, String directory, String lifecycle) {
        return Map.of("id", id, "displayName", name, "directoryPath", directory, "relativePath", directory.isEmpty() ? name : directory + "/" + name,
                "lifecycle", lifecycle, "updatedAt", Instant.now().toString());
    }
    private static ApiException invalidPath() { return new ApiException(400, "VALIDATION_FAILED", "只允许不含穿越、绝对路径或控制字符的相对目录和文件名"); }
}
