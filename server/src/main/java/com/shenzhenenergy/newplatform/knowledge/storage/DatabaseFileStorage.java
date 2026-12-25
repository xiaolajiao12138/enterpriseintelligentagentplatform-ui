package com.shenzhenenergy.newplatform.knowledge.storage;

import com.shenzhenenergy.newplatform.core.ApiException;
import com.shenzhenenergy.newplatform.persistence.storage.ContentData;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/** PostgreSQL保存文件正文；临时副本只在调用方读取期间存在。 */
public final class DatabaseFileStorage implements FileStorage {
    private static final String CATEGORY = "file";
    private final ContentData contentData;
    private final Path materializationDirectory;

    public DatabaseFileStorage(ContentData contentData) {
        this.contentData = java.util.Objects.requireNonNull(contentData, "contentData");
        this.materializationDirectory = createPrivateDirectory();
    }

    @Override
    public void write(StorageReference reference, byte[] content, String mimeType, String sha256) {
        validateKey(reference);
        if (content == null || !digest(content).equals(sha256))
            throw new ApiException(502, "FILE_INTEGRITY_FAILED", "文件上传摘要与正文不一致");
        contentData.create(CATEGORY, reference.key(), content);
    }

    @Override
    public MaterializedFile open(StorageReference reference, long size, String sha256) {
        validateKey(reference);
        byte[] content = contentData.require(CATEGORY, reference.key());
        if (content.length != size || !digest(content).equals(sha256))
            throw new ApiException(502, "FILE_INTEGRITY_FAILED", "文件实际内容与元数据不一致");

        Path temporary = null;
        try {
            checkPrivateDirectory();
            temporary = createPrivateFile();
            checkPrivateFile(temporary);
            Files.write(temporary, content, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING,
                    LinkOption.NOFOLLOW_LINKS);
            checkPrivateFile(temporary);
            return new MaterializedFile(temporary, true);
        } catch (IOException failure) {
            deleteAfterFailure(temporary);
            throw new ApiException(500, "FILE_STORAGE_FAILED", "数据库文件临时副本写入失败");
        } catch (RuntimeException failure) {
            deleteAfterFailure(temporary);
            throw failure;
        }
    }

    private Path createPrivateFile() throws IOException {
        try {
            return Files.createTempFile(materializationDirectory, "file-", ".read",
                    PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        } catch (UnsupportedOperationException unsupported) {
            Path path = Files.createTempFile(materializationDirectory, "file-", ".read");
            restrictPermissions(path, "rw-------");
            return path;
        }
    }

    private static Path createPrivateDirectory() {
        try {
            // 系统临时目录是受信任的根；规范化它后，只检查本实例目录及其文件。
            Path tempRoot = Path.of(System.getProperty("java.io.tmpdir")).toRealPath();
            try {
                Path directory = Files.createTempDirectory(tempRoot, "newplatform-file-",
                        PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
                checkPrivateDirectory(directory);
                return directory;
            } catch (UnsupportedOperationException unsupported) {
                Path directory = Files.createTempDirectory(tempRoot, "newplatform-file-");
                restrictPermissions(directory, "rwx------");
                checkPrivateDirectory(directory);
                return directory;
            }
        } catch (IOException failure) {
            throw new ApiException(500, "FILE_STORAGE_FAILED", "数据库文件临时目录创建失败");
        }
    }

    private static void restrictPermissions(Path path, String permissions) throws IOException {
        try { Files.setPosixFilePermissions(path, PosixFilePermissions.fromString(permissions)); }
        catch (UnsupportedOperationException ignored) { /* 非POSIX文件系统沿用系统临时目录的访问控制。 */ }
    }

    private void checkPrivateDirectory() {
        checkPrivateDirectory(materializationDirectory);
    }

    private static void checkPrivateDirectory(Path directory) {
        if (Files.isSymbolicLink(directory) || !Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS))
            throw new ApiException(500, "FILE_STORAGE_FAILED", "数据库文件临时目录无效");
    }

    private void checkPrivateFile(Path file) {
        if (!file.toAbsolutePath().normalize().getParent().equals(materializationDirectory)
                || Files.isSymbolicLink(file) || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS))
            throw new ApiException(500, "FILE_STORAGE_FAILED", "数据库文件临时副本无效");
    }

    private static void validateKey(StorageReference reference) {
        if (reference == null || reference.key() == null || !reference.key().matches("[A-Za-z0-9_-]{1,128}"))
            throw new ApiException(400, "VALIDATION_FAILED", "数据库文件存储引用无效");
    }

    private static String digest(byte[] content) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content)); }
        catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }

    private static void deleteAfterFailure(Path path) {
        if (path == null) return;
        try { Files.deleteIfExists(path); }
        catch (IOException ignored) { /* The original materialization error is more useful to the caller. */ }
    }
}
