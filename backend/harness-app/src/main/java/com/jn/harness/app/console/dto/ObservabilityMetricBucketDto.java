package com.jn.harness.app.console.dto;

import com.jn.harness.observability.metrics.MetricsSnapshot;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/** 指标时间桶视图：桶起止时间与桶内聚合的模型、工具、队列、心跳与配额指标。 */
public record ObservabilityMetricBucketDto(
        long bucketStartMillis,
        long bucketEndMillis,
        long modelCalls,
        long modelErrors,
        double avgLatency,
        long totalTokens,
        long cacheHits,
        long toolDecisions,
        long toolRejections,
        Map<String, Long> shortCircuit,
        long maxQueue,
        double avgWait,
        long lostHeartbeats,
        long forceEnds,
        double maxQuotaUtilization) {

    public ObservabilityMetricBucketDto {
        shortCircuit = shortCircuit == null
                ? Map.of()
                : Collections.unmodifiableMap(new LinkedHashMap<>(shortCircuit));
    }

    public static ObservabilityMetricBucketDto from(long bucketStartMillis, long bucketEndMillis,
                                                    MetricsSnapshot snapshot) {
        if (snapshot == null) {
            return new ObservabilityMetricBucketDto(bucketStartMillis, bucketEndMillis, 0L, 0L, 0.0d,
                    0L, 0L, 0L, 0L, Map.of(), 0L, 0.0d, 0L, 0L, 0.0d);
        }
        return new ObservabilityMetricBucketDto(
                bucketStartMillis,
                bucketEndMillis,
                snapshot.modelCalls(),
                snapshot.modelErrors(),
                snapshot.avgLatencyMs(),
                snapshot.totalTokens(),
                snapshot.cacheHits(),
                snapshot.toolDecisions(),
                snapshot.toolRejections(),
                snapshot.shortCircuitByRing(),
                snapshot.maxQueueLength(),
                snapshot.avgQueueWaitMs(),
                snapshot.heartbeatLosts(),
                snapshot.forceEnds(),
                snapshot.maxQuotaUtilization());
    }
}
