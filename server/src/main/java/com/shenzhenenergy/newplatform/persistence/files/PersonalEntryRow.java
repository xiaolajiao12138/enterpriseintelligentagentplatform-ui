package com.shenzhenenergy.newplatform.persistence.files;
import com.shenzhenenergy.newplatform.persistence.shared.DomainRow;
import java.sql.Timestamp;
/** file_personal_entry 的明确列模型；公共版本及墓碑继承 DomainRow。 */
public final class PersonalEntryRow extends DomainRow {
    public String fileId;
    public String ownerPrincipalId;
    public String folderId;
    public String displayName;
    /** 入口业务生命周期，独立于status_cd逻辑删除墓碑。 */
    public String placementLifecycle;
    /** 个人入口业务更新时间，独立于行updated_at。 */
    public String placementUpdatedAtIso;
}
