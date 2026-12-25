package com.shenzhenenergy.newplatform.knowledge.migration;

/**
 * 源端清单展开的一条业务附件关系，原始路径与业务节点保留给版本追溯。
 */
public record AttachmentSource(String kind, String projectId, String projectName, Integer stageCode,
                               String stageName, String nodeName, String externalId, String sourcePath,
                               String category, String fileName, String updatedAt) {
}
