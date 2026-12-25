package com.shenzhenenergy.newplatform.persistence.knowledge.migration;

/**
 * 附件迁移台账的固定列；来源历史与当前关联分开保存。
 */
public final class AttachmentRows {
    private AttachmentRows() {
    }

    public static class Original {
        public String id;
        public String resourceId;
        public String sha256;
        public long sizeBytes;
        public String fileId;
        public String documentId;
    }

    public static class Source {
        public String id;
        public String resourceId;
        public String sourceKey;
        public String kind;
        public long currentRevision;
        public boolean active;
    }

    public static class Version {
        public String sourceId;
        public long revision;
        public String resourceId;
        public String kind;
        public String originalId;
        public String fileId;
        public String documentId;
        public long sourceVersion;
        public String jobId;
        public String sha256;
        public long sizeBytes;
        public String etag;
        public String projectId;
        public String projectName;
        public Integer stageCode;
        public String stageName;
        public String nodeName;
        public String externalId;
        public String sourcePath;
        public String category;
        public String fileName;
        public String updatedAt;
    }
}
