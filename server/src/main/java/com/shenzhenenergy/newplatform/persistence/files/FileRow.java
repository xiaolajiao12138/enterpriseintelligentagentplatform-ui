package com.shenzhenenergy.newplatform.persistence.files;
import com.shenzhenenergy.newplatform.persistence.shared.DomainRow;
import java.sql.Timestamp;
/** file_object 的明确列模型；公共版本及墓碑继承 DomainRow。 */
public final class FileRow extends DomainRow {
    public String ownerPrincipalId;
    public String runId;
    public String executionRef;
    public String name;
    public long sizeBytes;
    public String mimeType;
    public String sha256;
    public String category;
    public String storageBackend;
    public String endpoint;
    public String region;
    public String bucket;
    public String objectKey;
    public Boolean pathStyle;
    public String accessKeyCredentialRef;
    public String secretKeyCredentialRef;
    /** 文件原始创建ISO时间，独立于行created_at。 */
    public String fileCreatedAtIso;
}
