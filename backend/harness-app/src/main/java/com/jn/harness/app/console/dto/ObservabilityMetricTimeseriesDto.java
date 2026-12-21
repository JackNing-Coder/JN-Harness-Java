package com.jn.harness.app.console.dto;

import java.util.List;

/** 指标时间序列视图：查询窗口、桶大小与按时间排列的桶序列。 */
public record ObservabilityMetricTimeseriesDto(
        String tenantId,
        long fromMillis,
        long toMillis,
        long bucketMs,
        int bucketCount,
        List<ObservabilityMetricBucketDto> buckets) {

    public ObservabilityMetricTimeseriesDto {
        buckets = buckets == null ? List.of() : List.copyOf(buckets);
    }
}
