package com.shenzhenenergy.newplatform.persistence.operations;

import com.shenzhenenergy.newplatform.persistence.shared.DomainRow;
import java.sql.Timestamp;

/** 归档清单仅保存源定位、版本、摘要与路径；归档正文仍是独立只读文件。 */
public final class ArchiveRow extends DomainRow {
    public String sourceDomain, sourceKind, sourceId, ownerRef, resourceRef;
    public long sourceVersion;
    public Timestamp anchorAt, archivedAt;
    public String contentHash, archivePath, archiveStatus, errorCode, sourceFormat;
    public boolean originalDataRetained;
}
