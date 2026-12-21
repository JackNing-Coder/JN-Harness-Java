package com.jn.harness.llm.metering;

import java.util.Map;

/** 按租户/时间范围/模型聚合的计量汇总。 */
public record MeteringSummary(
        String tenantId,
        long calls,
        long cacheHits,
        long inputTokens,
        long outputTokens,
        long totalTokens,
        long savedTokens,
        double totalCost,
        Map<String, ModelUsage> byModel) {

    public MeteringSummary {
        byModel = byModel == null ? Map.of() : Map.copyOf(byModel);
    }

    /** 单个逻辑模型维度的用量汇总。 */
    public record ModelUsage(
            long calls,
            long inputTokens,
            long outputTokens,
            long totalTokens,
            long cacheHits,
            double cost) {
    }
}
