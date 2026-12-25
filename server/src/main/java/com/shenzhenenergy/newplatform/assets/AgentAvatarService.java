package com.shenzhenenergy.newplatform.assets;

import com.shenzhenenergy.newplatform.core.ApiException;
import com.shenzhenenergy.newplatform.core.Values;
import com.shenzhenenergy.newplatform.identity.AccessService;
import com.shenzhenenergy.newplatform.identity.Actor;
import com.shenzhenenergy.newplatform.knowledge.FileService;
import com.shenzhenenergy.newplatform.knowledge.storage.MaterializedFile;
import com.shenzhenenergy.newplatform.persistence.assets.AssetData;
import org.springframework.stereotype.Service;
import org.springframework.web.util.UriUtils;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

/** 智能体头像引用和按版本读取；可见头像不授予私人原文件的通用下载权。 */
@Service
public class AgentAvatarService {
    /** 头像仅输出浏览器可直接显示的栅格图像，沿用上传时探测的真实 MIME。 */
    private static final Set<String> IMAGE_TYPES = Set.of("image/png", "image/jpeg", "image/gif", "image/webp");
    private static final List<String> VISIBLE_ACTIONS = List.of("USE", "VIEW", "EDIT", "PUBLISH", "ASSIGN");
    private final AssetData assets;
    private final FileService files;
    private final AccessService access;

    /** 注入资源版本、文件读取及既有资源权限服务。 */
    public AgentAvatarService(AssetData assets, FileService files, AccessService access) {
        this.assets = assets; this.files = files; this.access = access;
    }

    /** 校验主子分类；历史未设置的角色保持缺省，由目录按 MAIN 展示。 */
    public void validateConfig(Map<String, Object> config) {
        if (config.get("agentRole") != null && !Set.of("MAIN", "SUB").contains(Values.text(config, "agentRole")))
            throw new ApiException(400, "VALIDATION_FAILED", "智能体类型必须为 MAIN 或 SUB");
    }

    /** 在新文件所属目录锁内写入引用；保留已有头像时不要求编辑者另有原文件权限。 */
    public <T> T withReference(Actor actor, Map<String, Object> data, Map<String, Object> previous, Supplier<T> write) {
        if (!"AGENT".equals(Values.text(data, "type"))) return write.get();
        String fileId = Values.text(Values.object(data, "config"), "avatarFileId");
        String oldFileId = previous == null ? "" : Values.text(Values.object(previous, "config"), "avatarFileId");
        if (fileId.isBlank() || fileId.equals(oldFileId)) return write.get();
        // 与个人文件删除使用同一目录事务锁，避免校验通过后原文件被并发移除。
        return files.withAttachmentReferences(actor, List.of(fileId), () -> {
            requireImage(files.entry(fileId).mimeType());
            return write.get();
        });
    }

    /** 按精确发布号读取头像；0 表示草稿，只有独立查看或编辑权限可以读取。 */
    public AvatarSource open(Actor actor, String agentId, long publishedVersion) {
        var resource = assets.getResource(agentId);
        if (!"AGENT".equals(Values.text(resource.data(), "type")))
            throw new ApiException(404, "NO_DATA", "智能体不存在");
        boolean allowed = publishedVersion == 0
                ? access.can(actor, agentId, "VIEW") || access.can(actor, agentId, "EDIT")
                : VISIBLE_ACTIONS.stream().anyMatch(action -> access.can(actor, agentId, action));
        if (!allowed) throw new ApiException(403, "PERMISSION_DENIED", "没有该智能体头像的访问权限");
        Map<String, Object> snapshot = publishedVersion == 0 ? resource.data()
                : assets.getResourceVersion(agentId + ":" + publishedVersion).data();
        String fileId = Values.text(Values.object(snapshot, "config"), "avatarFileId");
        if (fileId.isBlank()) throw new ApiException(404, "NO_DATA", "智能体未设置头像");
        String mime = files.entry(fileId).mimeType(); requireImage(mime);
        return new AvatarSource(files.openSource(fileId), mime);
    }

    /** 由服务端构造头像链接，目录读取保持纯投影且不逐个查询文件表。 */
    public static String url(String agentId, Map<String, Object> config, long publishedVersion, long recordVersion) {
        if (Values.text(config, "avatarFileId").isBlank()) return "";
        return "/api/agents/" + UriUtils.encodePathSegment(agentId, StandardCharsets.UTF_8)
                + "/avatar?publishedVersion=" + publishedVersion + (publishedVersion == 0 ? "&revision=" + recordVersion : "");
    }

    private static void requireImage(String mime) {
        if (!IMAGE_TYPES.contains(mime)) throw new ApiException(400, "VALIDATION_FAILED", "头像支持 PNG、JPEG、GIF、WebP 图片");
    }

    /** 将图像类型与本次读取句柄绑定，确保取消或响应失败时也能释放临时文件。 */
    public record AvatarSource(MaterializedFile file, String mimeType) implements AutoCloseable {
        /** 幂等释放底层文件句柄，不删除持久原件。 */
        @Override public void close() { file.close(); }
    }
}
