package com.shenzhenenergy.newplatform.persistence.operations;

import java.sql.Timestamp;

/** 治理用量白名单投影，不读取供应商raw_usage或任何模型正文。 */
public final class UsageRow {
    public String id, callId, runId, apiKeyId, requestId, userId, resourceId, modelId, modelName, model, capability;
    public Long modelVersion;
    public String priceVersion, status, outcome, errorCode, tokenEnforcement;
    public Timestamp startedAt, finishedAt;
    public Long durationMs, inputTokens, outputTokens, totalTokens;
    public long reservedTokens;
    public boolean tokenBoundVerified;
}
