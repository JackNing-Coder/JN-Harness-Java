package com.jn.harness.app.console.dto;

import com.jn.harness.observability.metrics.MetricsSnapshot;

/** 指标维度统计视图：按 Agent 或模型聚合的调用次数、错误数、Token 与平均延迟。 */
public record ObservabilityDimensionStatsDto(
        long calls,
        long errors,
        long tokens,
        double avgLatencyMs) {

    public static ObservabilityDimensionStatsDto from(MetricsSnapshot.DimensionStats stats) {
        if (stats == null) {
            return null;
        }
        return new ObservabilityDimensionStatsDto(stats.calls(), stats.errors(), stats.tokens(),
                stats.avgLatencyMs());
    }
}
