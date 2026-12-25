package com.shenzhenenergy.newplatform.persistence.files;
import com.shenzhenenergy.newplatform.persistence.shared.DomainRow;
import java.sql.Timestamp;
/** file_write_job 的明确列模型；公共版本及墓碑继承 DomainRow。 */
public final class FileWriteJobRow extends DomainRow {
    public String fileId;
    public String targetFileId;
    public String ownerPrincipalId;
    public String runId;
    public String executionRef;
    public String fileName;
    public String mimeType;
    public String fileCategory;
    public Timestamp fileCreatedAt;
    public String relativeUploadPath;
    public String jobStatus;
    public String stage;
    public Integer attempts;
    public String expectedSha256;
    public long expectedSize;
    public String storageBackend;
    public String endpoint;
    public String region;
    public String bucket;
    public String objectKey;
    public Boolean pathStyle;
    public String accessKeyCredentialRef;
    public String secretKeyCredentialRef;
    public String errorCode;
    public String errorMessage;
    /** 待提交文件的原始创建ISO时间，不受数据库时间精度影响。 */
    public String fileCreatedAtIso;
    /** 写入任务原始状态更新时间，未更新时可为空。 */
    public String stateUpdatedAtIso;
}
