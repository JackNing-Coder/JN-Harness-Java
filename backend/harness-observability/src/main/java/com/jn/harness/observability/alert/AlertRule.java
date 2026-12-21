package com.jn.harness.observability.alert;

/** 告警规则：指标超过阈值并连续满足 breachSamples 次后触发；回落到阈值内连续 healthySamples 次后恢复。 */
public record AlertRule(
        String name,
        AlertRecord.MetricType metric,
        double threshold,
        int breachSamples,
        int healthySamples) {

    public AlertRule(String name, AlertRecord.MetricType metric, double threshold) {
        this(name, metric, threshold, 1, 1);
    }
}
