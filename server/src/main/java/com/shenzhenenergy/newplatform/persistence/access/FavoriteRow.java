package com.shenzhenenergy.newplatform.persistence.access;

import com.shenzhenenergy.newplatform.persistence.shared.DomainRow;
import java.sql.Timestamp;

/** 资源收藏的明确数据库列，不保存聚合JSON。 */
public final class FavoriteRow extends DomainRow {
    public String principalId;
    public String resourceId;
    public boolean enabled;
}
