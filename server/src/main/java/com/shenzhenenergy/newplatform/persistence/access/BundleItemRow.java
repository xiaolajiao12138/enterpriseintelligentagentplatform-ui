package com.shenzhenenergy.newplatform.persistence.access;
import com.shenzhenenergy.newplatform.persistence.shared.DomainRow;
/** 资源包成员，多值字段独立成行并保留顺序及来源元数据。 */
public final class BundleItemRow extends DomainRow {
    /** 是否仍属于资源包最后一次业务快照，区别于父包墓碑及更早移除项。 */
    public boolean snapshotMember;
    public String bundleId;
    public String resourceId;
    public int ordinal;
}
