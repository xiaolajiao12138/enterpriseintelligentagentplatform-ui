package com.shenzhenenergy.newplatform.knowledge.storage;

import com.shenzhenenergy.newplatform.core.ApiException;
import com.shenzhenenergy.newplatform.core.SecretService;
import com.shenzhenenergy.newplatform.persistence.storage.ContentData;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.nio.file.Path;
import java.util.Locale;

/** 管理新文件默认后端；历史读取始终使用元数据冻结的位置与凭证引用。 */
@Service
public class FileStorageService {
    private final FileStorage database;
    private final S3FileStorage s3;
    private final StorageReference defaults;
    private final String prefix;

    /** 配置S3兼容endpoint、region、bucket、前缀与凭证引用；默认正文保存在数据库。 */
    @Autowired
    public FileStorageService(ContentData contentData,
                             SecretService secrets,
                             @Value("${platform.runtime-directory}") String directory,
                             @Value("${platform.files.backend:database}") String backend,
                             @Value("${platform.files.s3.endpoint:}") String endpoint,
                             @Value("${platform.files.s3.region:us-east-1}") String region,
                             @Value("${platform.files.s3.bucket:}") String bucket,
                             @Value("${platform.files.s3.prefix:newplatform/}") String prefix,
                             @Value("${platform.files.s3.path-style:true}") boolean pathStyle,
                             @Value("${platform.files.s3.access-key-credential-ref:}") String accessRef,
                             @Value("${platform.files.s3.secret-key-credential-ref:}") String secretRef) {
        Path root = Path.of(directory).toAbsolutePath().normalize();
        this.database = new DatabaseFileStorage(contentData);
        this.s3 = new S3FileStorage(root, secrets);
        String selectedBackend = backend.toLowerCase(Locale.ROOT);
        this.defaults = new StorageReference(selectedBackend, endpoint, region, bucket, "", pathStyle, accessRef, secretRef);
        this.prefix = prefix == null || prefix.isBlank() ? "" : prefix.replaceAll("^/+|/+$", "") + "/";
        backend(defaults);
    }

    /** 文件ID而非上传名称组成对象key，用户同名上传不会互相覆盖。 */
    public StorageReference newReference(String fileId) {
        if ("database".equals(defaults.backend())) return StorageReference.database(fileId);
        StorageReference reference = new StorageReference("s3", defaults.endpoint(), defaults.region(), defaults.bucket(),
                prefix + fileId, defaults.pathStyle(), defaults.accessKeyCredentialRef(), defaults.secretKeyCredentialRef());
        S3FileStorage.validate(reference);
        return reference;
    }

    /** 写入后必须通过同一冻结引用重新读取校验，成功元数据不能依赖ETag。 */
    public void write(StorageReference reference, byte[] content, String mimeType, String sha256) {
        FileStorage storage = backend(reference);
        storage.write(reference, content, mimeType, sha256);
        try (MaterializedFile verified = storage.open(reference, content.length, sha256)) {
            verified.path();
        }
    }

    /**
     * 迁移S3原件采用原子条件创建；数据库继续使用既有事务内不可变正文写入。
     */
    public void writeMigration(StorageReference reference, byte[] content, String mimeType, String sha256) {
        if ("s3".equals(reference.backend())) s3.writeMigration(reference, content, mimeType, sha256);
        else write(reference, content, mimeType, sha256);
    }

    /** 返回必须由调用方关闭的读取句柄，不创建永久S3本地缓存。 */
    public MaterializedFile open(StorageReference reference, long size, String sha256) {
        return backend(reference).open(reference, size, sha256);
    }

    private FileStorage backend(StorageReference reference) {
        return switch (reference.backend()) {
            case "database" -> database;
            case "s3" -> s3;
            default -> throw new ApiException(400, "VALIDATION_FAILED", "不支持的文件存储后端");
        };
    }
}
