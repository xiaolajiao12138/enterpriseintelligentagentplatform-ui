package com.shenzhenenergy.newplatform.persistence.access;

import com.shenzhenenergy.newplatform.persistence.shared.DomainRow;
import java.sql.Timestamp;

/** 资源包的明确数据库列，不保存聚合JSON。 */
public final class ResourceBundleRow extends DomainRow {
    public String name;
    public String description;
    public String createdBy;
    public Timestamp businessUpdatedAt;
}
