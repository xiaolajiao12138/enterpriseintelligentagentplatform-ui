package com.shenzhenenergy.newplatform.knowledge.migration;

import java.util.function.Function;

/**
 * 清单采集与目标知识库登记之间的边界，下载延迟至原件和试点限额检查后。
 */
public interface MigrationSink {
    void target(String kind, String projectId, String projectName);

    void accept(AttachmentSource source, Function<String, MigrationDownload> fetch);

    void withdraw(AttachmentSource source);

    void skipped(String kind, String scope, String name, String reason);

    void failure(String kind, String scope, String message);

    default void failure(String kind, String scope, String message, String diagnostic) {
        failure(kind, scope, message, diagnostic, null);
    }

    /**
     * diagnostic 仅使用可以写入日志的固定原因及状态值。
     */
    default void failure(String kind, String scope, String message, String diagnostic, RuntimeException error) {
        failure(kind, scope, message);
    }

    boolean full(String kind);
}
