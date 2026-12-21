package com.jn.harness.app.console.dto;

import com.jn.harness.observability.alert.AlertRecord;

import java.util.List;

/** 告警记录视图：规则、指标、租户、资源、阈值、观测值、状态与通知记录。 */
public record ObservabilityAlertDto(
        String alertId,
        String ruleName,
        String metric,
        String tenantId,
        String resource,
        String message,
        double threshold,
        double observedValue,
        long triggeredAtMillis,
        Long resolvedAtMillis,
        String status,
        List<ObservabilityAlertNotificationDto> notifications) {

    public ObservabilityAlertDto {
        notifications = notifications == null ? List.of() : List.copyOf(notifications);
    }

    public static ObservabilityAlertDto from(AlertRecord record) {
        if (record == null) {
            return null;
        }
        List<ObservabilityAlertNotificationDto> notifications = record.notifications() == null
                ? List.of()
                : record.notifications().stream().map(ObservabilityAlertNotificationDto::from).toList();
        return new ObservabilityAlertDto(
                record.id(),
                record.ruleName(),
                record.metric() == null ? null : record.metric().name(),
                record.tenantId(),
                record.resource(),
                record.message(),
                record.threshold(),
                record.observedValue(),
                record.triggeredAt() == null ? 0L : record.triggeredAt().toEpochMilli(),
                record.resolvedAt() == null ? null : record.resolvedAt().toEpochMilli(),
                record.status() == null ? null : record.status().name(),
                notifications);
    }
}
