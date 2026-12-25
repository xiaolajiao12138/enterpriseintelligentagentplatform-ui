package com.shenzhenenergy.newplatform.knowledge.storage;

import com.shenzhenenergy.newplatform.core.ApiException;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/** 两种后端共用的路径与内容检查，不依赖S3 ETag推断正文摘要。 */
final class StorageFiles {
    private StorageFiles() { }

    static Path directory(Path root, Path directory) throws IOException {
        // 创建前和创建后都拒绝符号链接，沿用文件区不能指向运行根目录之外的约定。
        checkParents(root, directory);
        Files.createDirectories(directory);
        checkParents(root, directory);
        return directory;
    }

    static void checkParents(Path root, Path path) {
        if (!path.startsWith(root)) throw new ApiException(400, "VALIDATION_FAILED", "文件路径超出存储目录");
        for (Path current = path; current != null && current.startsWith(root); current = current.getParent())
            if (Files.isSymbolicLink(current)) throw new ApiException(400, "VALIDATION_FAILED", "文件存储路径不能为符号链接");
    }

    static void verify(Path path, long expectedSize, String expectedHash) throws IOException {
        if (Files.size(path) != expectedSize)
            throw new ApiException(502, "FILE_INTEGRITY_FAILED", "文件实际大小与元数据不一致");
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            try (var input = Files.newInputStream(path)) {
                byte[] buffer = new byte[65536];
                for (int count; (count = input.read(buffer)) != -1;) digest.update(buffer, 0, count);
            }
            if (!HexFormat.of().formatHex(digest.digest()).equals(expectedHash))
                throw new ApiException(502, "FILE_INTEGRITY_FAILED", "文件实际SHA256与元数据不一致");
        } catch (NoSuchAlgorithmException failure) { throw new IllegalStateException(failure); }
    }
}
