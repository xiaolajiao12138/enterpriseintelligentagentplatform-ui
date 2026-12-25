package com.shenzhenenergy.newplatform.persistence.memory;
import com.shenzhenenergy.newplatform.persistence.shared.DomainRow;
/** 按数组位置保存记忆标签，允许重复值；显式遗忘擦除所有有效项与历史墓碑。 */
public final class MemoryTagRow extends DomainRow {
    public String memoryId;
    public String tag;
    /** 原始标签数组顺序；新增、重排和恢复标签均更新此序号。 */
    public int ordinal;
}
