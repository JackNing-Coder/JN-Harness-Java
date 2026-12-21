package com.jn.harness.observability.alert;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/** 告警记录：包含触发规则、时间、关联租户、涉及资源、阈值、观测值与通知记录。 */
public class AlertRecord {

    public enum MetricType {
        MODEL_ERROR_RATE,
        QUOTA_UTILIZATION,
        TOOL_REJECTION_RATE,
        HEARTBEAT_LOSS,
        QUEUE_BACKLOG
    }

    private final String id;
    private final String ruleName;
    private final MetricType metric;
    private final String tenantId;
    private final String resource;
    private final String message;
    private final double threshold;
    private double observedValue;
    private final Instant triggeredAt;
    private Instant resolvedAt;
    private AlertStatus status = AlertStatus.FIRING;
    private final List<NotificationRecord> notifications = new ArrayList<>();

    public AlertRecord(String id, String ruleName, MetricType metric, String tenantId, String resource,
                       String message, double threshold, double observedValue, Instant triggeredAt) {
        this.id = id;
        this.ruleName = ruleName;
        this.metric = metric;
        this.tenantId = tenantId;
        this.resource = resource;
        this.message = message;
        this.threshold = threshold;
        this.observedValue = observedValue;
        this.triggeredAt = triggeredAt;
    }

    public void updateObserved(double value) {
        this.observedValue = value;
    }

    public void resolve(Instant at) {
        this.status = AlertStatus.RESOLVED;
        this.resolvedAt = at;
    }

    public void addNotification(NotificationRecord notification) {
        notifications.add(notification);
    }

    public String id() { return id; }
    public String ruleName() { return ruleName; }
    public MetricType metric() { return metric; }
    public String tenantId() { return tenantId; }
    public String resource() { return resource; }
    public String message() { return message; }
    public double threshold() { return threshold; }
    public double observedValue() { return observedValue; }
    public Instant triggeredAt() { return triggeredAt; }
    public Instant resolvedAt() { return resolvedAt; }
    public AlertStatus status() { return status; }
    public List<NotificationRecord> notifications() { return List.copyOf(notifications); }

    /** 通知记录。 */
    public record NotificationRecord(String receiver, String message, Instant sentAt) {
    }
}
