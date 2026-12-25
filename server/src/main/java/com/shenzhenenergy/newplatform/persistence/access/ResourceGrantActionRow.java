package com.shenzhenenergy.newplatform.persistence.access;
import com.shenzhenenergy.newplatform.persistence.shared.DomainRow;
/** 直接授权动作，多值字段独立成行并保留顺序及来源元数据。 */
public final class ResourceGrantActionRow extends DomainRow {
    /** 是否仍属于直接授权最后一次业务快照，不以逻辑删除状态推断成员。 */
    public boolean snapshotMember;
    public String grantId;
    public String actionCode;
    public int ordinal;
}
