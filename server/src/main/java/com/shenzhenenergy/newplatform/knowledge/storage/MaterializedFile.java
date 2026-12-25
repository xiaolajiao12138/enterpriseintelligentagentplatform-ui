package com.shenzhenenergy.newplatform.knowledge.storage;

import com.shenzhenenergy.newplatform.core.ApiException;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/** 一次读取的本地句柄；数据库与S3的临时副本由调用方在完成或取消后释放。 */
public final class MaterializedFile implements AutoCloseable {
    private final Path path;
    private final boolean temporary;
    private boolean closed;

    /** 标记路径是否属于本次读取的临时副本，避免误删持久文件。 */
    public MaterializedFile(Path path, boolean temporary) { this.path = path; this.temporary = temporary; }

    /** 返回解析或响应写出期间有效的本地路径，关闭后不能继续使用。 */
    public synchronized Path path() {
        if (closed) throw new IllegalStateException("文件读取句柄已关闭");
        return path;
    }

    /** 幂等释放本次读取的副本；清理失败明确报错，不把远端正文当永久本地缓存。 */
    @Override
    public synchronized void close() {
        if (closed) return;
        try {
            if (temporary) Files.deleteIfExists(path);
            closed = true;
        } catch (IOException failure) {
            throw new ApiException(500, "FILE_STORAGE_FAILED", "文件读取临时副本清理失败");
        }
    }
}
