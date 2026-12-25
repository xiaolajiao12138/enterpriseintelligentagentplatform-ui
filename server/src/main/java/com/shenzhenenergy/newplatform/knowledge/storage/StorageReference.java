package com.shenzhenenergy.newplatform.knowledge.storage;

/** 每个文件冻结自己的存储位置；凭证只保存引用，切换默认后端不迁移历史文件。 */
public record StorageReference(String backend, String endpoint, String region, String bucket, String key,
                               boolean pathStyle, String accessKeyCredentialRef, String secretKeyCredentialRef) {
    /** 数据库正文使用服务端生成的文件ID作为内容键。 */
    public static StorageReference database(String fileId) {
        return new StorageReference("database", "", "", "", fileId, false, "", "");
    }
}
