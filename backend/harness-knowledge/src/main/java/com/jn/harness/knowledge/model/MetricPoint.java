package com.jn.harness.knowledge.model;

import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.error.HarnessException;

import java.time.Instant;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/** 指标数据点：归属租户、指标名、时间戳、维度键值与数值。 */
public record MetricPoint(
        String tenantId,
        String metricName,
        Instant timestamp,
        Map<String, String> dimensions,
        double value) {

    public MetricPoint {
        if (tenantId == null || tenantId.isBlank()) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "指标点缺少租户标识",
                    Map.<String, Object>of("field", "tenantId"));
        }
        if (metricName == null || metricName.isBlank()) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "指标点缺少指标名称",
                    Map.<String, Object>of("field", "metricName"));
        }
        if (timestamp == null) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "指标点缺少时间戳",
                    Map.<String, Object>of("field", "timestamp"));
        }
        dimensions = immutable(dimensions);
    }

    private static Map<String, String> immutable(Map<String, String> source) {
        if (source == null || source.isEmpty()) {
            return Map.of();
        }
        Map<String, String> copy = new LinkedHashMap<>();
        source.forEach((k, v) -> {
            if (k != null && v != null) {
                copy.put(k, v);
            }
        });
        return Collections.unmodifiableMap(copy);
    }
}
