package com.shenzhenenergy.newplatform.runtime;

import java.util.Arrays;
import java.util.Optional;

/**
 * 服务端登记的内置HTTP目标；客户端不能登记任意URL或冒用这些计划ID。
 */
public enum SystemAttachmentSchedules {
    INVESTMENT("system-investment-attachments", "投资项目及全局附件同步"),
    METAL("system-metal-attachments", "金属监督附件同步");

    private final String id;
    private final String displayName;

    SystemAttachmentSchedules(String id, String displayName) {
        this.id = id;
        this.displayName = displayName;
    }

    public static Optional<SystemAttachmentSchedules> find(String id) {
        return Arrays.stream(values()).filter(value -> value.id.equals(id)).findFirst();
    }

    public String id() {
        return id;
    }

    public String displayName() {
        return displayName;
    }
}
