package com.shenzhenenergy.newplatform.persistence.files;
import com.shenzhenenergy.newplatform.persistence.shared.DomainRow;
import java.sql.Timestamp;
/** file_folder 的明确列模型；公共版本及墓碑继承 DomainRow。 */
public final class FileFolderRow extends DomainRow {
    /** 递归目录查询推导出的展示路径，不参与INSERT或UPDATE。 */
    public String path;
    public String ownerPrincipalId;
    public String parentFolderId;
    public String name;
}
