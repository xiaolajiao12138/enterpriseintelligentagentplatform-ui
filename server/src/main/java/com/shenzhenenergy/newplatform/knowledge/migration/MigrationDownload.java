package com.shenzhenenergy.newplatform.knowledge.migration;

/**
 * 条件下载返回 304 时沿用已核验的原件和来源版本。
 */
public record MigrationDownload(byte[] bytes, String etag, boolean notModified) {
}
