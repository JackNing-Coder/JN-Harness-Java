package com.jn.harness.llm.quota;

/** 租户配额策略：每分钟请求数（RPM）与月度 token 上限；0 表示不限制。 */
public record QuotaPolicy(long rpm, long monthlyTokens) {

    public static final QuotaPolicy DEFAULT = new QuotaPolicy(60, 1_000_000L);

    public QuotaPolicy {
        rpm = Math.max(0L, rpm);
        monthlyTokens = Math.max(0L, monthlyTokens);
    }
}
