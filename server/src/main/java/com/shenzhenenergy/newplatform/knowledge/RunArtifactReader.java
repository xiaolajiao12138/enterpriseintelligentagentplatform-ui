package com.shenzhenenergy.newplatform.knowledge;

import com.shenzhenenergy.newplatform.core.ApiException;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.concurrent.*;

/** 使用平台固定读取器逐级固定目录句柄，兼容不提供 SecureDirectoryStream 的文件系统。 */
final class RunArtifactReader {
    private RunArtifactReader() {}

    static byte[] read(Path working, Path relative, int limit) {
        String script;
        try (var resource = RunArtifactReader.class.getResourceAsStream("/scripts/read_run_artifact.py")) {
            if (resource == null) throw new ApiException(503, "FILE_READ_FAILED", "固定成果读取器不可用");
            script = new String(resource.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) { throw new ApiException(503, "FILE_READ_FAILED", "无法读取固定成果读取器"); }
        Process process;
        try {
            String python = System.getProperty("os.name", "").startsWith("Mac") ? "/usr/bin/python3" : "python3";
            // 解释器与源码均由平台固定，模型只能提供已校验的文件引用，不经过 Shell。
            ProcessBuilder builder = new ProcessBuilder(python, "-I", "-c", script,
                    working.toString(), relative.toString(), Integer.toString(limit));
            builder.environment().keySet().removeIf(key -> !java.util.Set.of("PATH", "LANG", "LC_ALL", "TMPDIR", "SYSTEMROOT", "WINDIR").contains(key));
            process = builder.redirectError(ProcessBuilder.Redirect.DISCARD).start();
        } catch (IOException e) { throw new ApiException(503, "FILE_READ_FAILED", "固定成果读取器需要可用的 Python 3"); }
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<byte[]> output = executor.submit(() -> process.getInputStream().readNBytes(limit + 1));
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
            try {
                if (!process.waitFor(30, TimeUnit.SECONDS)) throw new ApiException(504, "FILE_READ_FAILED", "成果文件读取超时");
                byte[] bytes = output.get(Math.max(1, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
                if (process.exitValue() == 3 || bytes.length > limit)
                    throw new ApiException(413, "VALIDATION_FAILED", "成果文件超过大小限制");
                if (process.exitValue() != 0) throw new ApiException(422, "ARTIFACT_INVALID", "成果文件必须是当前运行内可读取的普通文件，且路径不能包含符号链接");
                return bytes;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new ApiException(409, "FILE_READ_FAILED", "成果文件读取已中断");
            } catch (ExecutionException | TimeoutException e) {
                throw new ApiException(422, "FILE_READ_FAILED", "无法读取当前运行中的成果文件");
            } finally {
                if (process.isAlive()) process.destroyForcibly();
                output.cancel(true);
                try { process.getInputStream().close(); } catch (IOException ignored) { /* 读取已结束或已取消。 */ }
            }
        }
    }
}
