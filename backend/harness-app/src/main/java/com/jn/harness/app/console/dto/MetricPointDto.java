package com.jn.harness.app.console.dto;

import com.jn.harness.evaluation.model.MetricPoint;

/** 指标趋势点视图：评测任务创建时间、任务标识与指标值。 */
public record MetricPointDto(
        long timestampMillis,
        String taskId,
        double value) {

    public static MetricPointDto from(MetricPoint point) {
        if (point == null) {
            return null;
        }
        return new MetricPointDto(point.timestampMillis(), point.taskId(), point.value());
    }
}
