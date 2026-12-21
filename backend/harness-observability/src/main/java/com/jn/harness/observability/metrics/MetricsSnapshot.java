package com.jn.harness.observability.metrics;

import java.util.Map;

/** 按租户、时间窗口聚合后的运行指标快照。 */
public record MetricsSnapshot(
        String tenantId,
        long modelCalls,
        long modelErrors,
        double avgLatencyMs,
        long totalTokens,
        long cacheHits,
        long degradedCalls,
        long toolDecisions,
        long toolRejections,
        Map<String, Long> shortCircuitByRing,
        long maxQueueLength,
        double avgQueueWaitMs,
        long heartbeatLosts,
        long forceEnds,
        int sseConnections,
        double maxQuotaUtilization,
        Map<String, DimensionStats> byAgent,
        Map<String, DimensionStats> byModel) {

    public double modelErrorRate() {
        return modelCalls == 0 ? 0 : (double) modelErrors / modelCalls;
    }

    public double cacheHitRate() {
        return modelCalls == 0 ? 0 : (double) cacheHits / modelCalls;
    }

    public double toolRejectionRate() {
        return toolDecisions == 0 ? 0 : (double) toolRejections / toolDecisions;
    }

    /** 单一维度（Agent 或模型）的聚合统计。 */
    public record DimensionStats(long calls, long errors, long tokens, double avgLatencyMs) {
    }
}
