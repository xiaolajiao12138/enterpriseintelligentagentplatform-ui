package com.shenzhenenergy.newplatform.persistence.operations;

import java.sql.Timestamp;

/** 跨用户治理查询的运行元数据；刻意不读取input_text和result_data。 */
public final class TraceRow {
    public String id, sessionId, userId, resourceId, status, errorCode;
    public long sequence;
    public Timestamp acceptedAt, startedAt, finishedAt, createdAt, updatedAt;
}
