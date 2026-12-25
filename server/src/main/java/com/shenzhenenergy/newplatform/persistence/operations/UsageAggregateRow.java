package com.shenzhenenergy.newplatform.persistence.operations;

/** 按调用主表聚合的统计结果，组织筛选用EXISTS避免多组织倍增。 */
public final class UsageAggregateRow {
    public String label;
    public long calls, succeeded, failed, tokens, reservedTokens, unknownCalls, configuredPrices;
}
