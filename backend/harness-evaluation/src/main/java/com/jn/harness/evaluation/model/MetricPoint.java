package com.jn.harness.evaluation.model;

/** 指标趋势点：某个评测任务的创建时间与指标值。 */
public record MetricPoint(long timestampMillis, String taskId, double value) {
}
