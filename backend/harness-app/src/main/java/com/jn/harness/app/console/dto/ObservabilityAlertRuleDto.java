package com.jn.harness.app.console.dto;

import com.jn.harness.observability.alert.AlertRecord;
import com.jn.harness.observability.alert.AlertRule;

/** 告警规则视图：规则名称、指标、阈值、连续样本数、级别与通知通道。 */
public record ObservabilityAlertRuleDto(
        String name,
        String metric,
        double threshold,
        int breachSamples,
        int healthySamples,
        String severity,
        String channel) {

    public static final String CHANNEL_RECORDING = "RECORDING";

    public static ObservabilityAlertRuleDto from(AlertRule rule) {
        if (rule == null) {
            return null;
        }
        String metric = rule.metric() == null ? null : rule.metric().name();
        return new ObservabilityAlertRuleDto(
                rule.name(),
                metric,
                rule.threshold(),
                rule.breachSamples(),
                rule.healthySamples(),
                severity(rule.metric()),
                CHANNEL_RECORDING);
    }

    private static String severity(AlertRecord.MetricType metric) {
        if (metric == null) {
            return "WARNING";
        }
        return switch (metric) {
            case MODEL_ERROR_RATE, QUOTA_UTILIZATION -> "CRITICAL";
            case TOOL_REJECTION_RATE, HEARTBEAT_LOSS, QUEUE_BACKLOG -> "WARNING";
        };
    }
}
