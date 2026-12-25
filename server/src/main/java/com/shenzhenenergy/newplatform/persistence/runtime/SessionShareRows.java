package com.shenzhenenergy.newplatform.persistence.runtime;

import com.shenzhenenergy.newplatform.persistence.shared.DomainRow;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.List;

/** 分享元数据与逐条冻结消息的独立持久化投影。 */
public final class SessionShareRows {
    private SessionShareRows(){}

    /** 分享主体保留来源、所有者和撤销墓碑；messages 仅由只读关联查询装配。 */
    public static final class ShareRow extends DomainRow {
        public String sessionId;
        public String ownerPrincipalId;
        public String title;
        public Timestamp revokedAt;
        public List<ShareMessageRow> messages=new ArrayList<>();
    }

    /** 冻结消息只存用户/助手角色及文本，ordinal 保留稳定显示顺序。 */
    public static final class ShareMessageRow {
        public int ordinal;
        public String role;
        public String content;
        public Timestamp sentAt;
    }
}
