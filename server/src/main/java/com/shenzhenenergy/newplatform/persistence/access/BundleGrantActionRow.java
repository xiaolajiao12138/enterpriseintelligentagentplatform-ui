package com.shenzhenenergy.newplatform.persistence.access;
import com.shenzhenenergy.newplatform.persistence.shared.DomainRow;
/** 资源包授权动作，多值字段独立成行并保留顺序及来源元数据。 */
public final class BundleGrantActionRow extends DomainRow {
    /** 是否仍属于包授权最后一次业务快照，不包含更早移除的动作。 */
    public boolean snapshotMember;
    public String grantId;
    public String actionCode;
    public int ordinal;
}
