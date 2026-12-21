package com.jn.harness.app.console.dto;

import com.jn.harness.observability.metrics.MetricsSnapshot;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/** 运行指标快照视图：模型、工具决策、队列、心跳、SSE 连接、配额利用率与按 Agent/模型聚合。 */
public record ObservabilityMetricSnapshotDto(
        String tenantId,
        Long fromMillis,
        Long toMillis,
        long modelCalls,
        long modelErrors,
        double modelErrorRate,
        double avgLatencyMs,
        long totalTokens,
        long cacheHits,
        double cacheHitRate,
        long degradedCalls,
        long toolDecisions,
        long toolRejections,
        double toolRejectionRate,
        Map<String, Long> shortCircuitByRing,
        long maxQueueLength,
        double avgQueueWaitMs,
        long heartbeatLosts,
        long forceEnds,
        int sseConnections,
        double maxQuotaUtilization,
        Map<String, ObservabilityDimensionStatsDto> byAgent,
        Map<String, ObservabilityDimensionStatsDto> byModel) {

    public ObservabilityMetricSnapshotDto {
        shortCircuitByRing = shortCircuitByRing == null
                ? Map.of()
                : Collections.unmodifiableMap(new LinkedHashMap<>(shortCircuitByRing));
        byAgent = byAgent == null
                ? Map.of()
                : Collections.unmodifiableMap(new LinkedHashMap<>(byAgent));
        byModel = byModel == null
                ? Map.of()
                : Collections.unmodifiableMap(new LinkedHashMap<>(byModel));
    }

    public static ObservabilityMetricSnapshotDto from(String tenantId, Long fromMillis, Long toMillis,
                                                      MetricsSnapshot snapshot) {
        if (snapshot == null) {
            return null;
        }
        Map<String, ObservabilityDimensionStatsDto> byAgent = dimensionMap(snapshot.byAgent());
        Map<String, ObservabilityDimensionStatsDto> byModel = dimensionMap(snapshot.byModel());
        return new ObservabilityMetricSnapshotDto(
                tenantId,
                fromMillis,
                toMillis,
                snapshot.modelCalls(),
                snapshot.modelErrors(),
                snapshot.modelErrorRate(),
                snapshot.avgLatencyMs(),
                snapshot.totalTokens(),
                snapshot.cacheHits(),
                snapshot.cacheHitRate(),
                snapshot.degradedCalls(),
                snapshot.toolDecisions(),
                snapshot.toolRejections(),
                snapshot.toolRejectionRate(),
                snapshot.shortCircuitByRing(),
                snapshot.maxQueueLength(),
                snapshot.avgQueueWaitMs(),
                snapshot.heartbeatLosts(),
                snapshot.forceEnds(),
                snapshot.sseConnections(),
                snapshot.maxQuotaUtilization(),
                byAgent,
                byModel);
    }

    private static Map<String, ObservabilityDimensionStatsDto> dimensionMap(
            Map<String, MetricsSnapshot.DimensionStats> source) {
        Map<String, ObservabilityDimensionStatsDto> result = new LinkedHashMap<>();
        if (source != null) {
            source.forEach((key, stats) -> {
                if (key != null && stats != null) {
                    result.put(key, ObservabilityDimensionStatsDto.from(stats));
                }
            });
        }
        return Collections.unmodifiableMap(result);
    }
}
