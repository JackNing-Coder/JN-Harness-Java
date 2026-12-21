package com.jn.harness.observability.alert;

import com.jn.harness.observability.metrics.MetricsService;
import com.jn.harness.observability.metrics.MetricsSnapshot;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 告警规则引擎：基于租户指标快照评估阈值规则，维护触发/恢复状态与通知记录。
 */
public class AlertEngine {

    private final MetricsService metricsService;
    private final List<AlertRule> rules = new ArrayList<>();
    private final NotificationChannel notificationChannel;
    private final String defaultReceiver;
    private final Clock clock;

    private final Map<String, AlertRecord> activeAlerts = new LinkedHashMap<>();
    private final Map<String, Integer> breachStreaks = new LinkedHashMap<>();
    private final Map<String, Integer> healthyStreaks = new LinkedHashMap<>();
    private final List<AlertRecord> history = new ArrayList<>();

    public AlertEngine(MetricsService metricsService, List<AlertRule> rules,
                       NotificationChannel notificationChannel, String defaultReceiver) {
        this(metricsService, rules, notificationChannel, defaultReceiver, Clock.systemUTC());
    }

    public AlertEngine(MetricsService metricsService, List<AlertRule> rules,
                       NotificationChannel notificationChannel, String defaultReceiver, Clock clock) {
        this.metricsService = metricsService;
        if (rules != null) {
            this.rules.addAll(rules);
        }
        this.clock = clock == null ? Clock.systemUTC() : clock;
        this.notificationChannel = notificationChannel == null
                ? NotificationChannel.recording(this.clock) : notificationChannel;
        this.defaultReceiver = defaultReceiver == null ? "platform-ops" : defaultReceiver;
    }

    /** 默认告警规则：覆盖模型错误率、配额将尽、工具拒绝率异常、心跳丢失与会话队列积压。 */
    public static List<AlertRule> defaultRules() {
        return List.of(
                new AlertRule("model-error-rate", AlertRecord.MetricType.MODEL_ERROR_RATE, 0.2, 3, 2),
                new AlertRule("quota-near-exhausted", AlertRecord.MetricType.QUOTA_UTILIZATION, 0.9, 2, 2),
                new AlertRule("tool-rejection-abnormal", AlertRecord.MetricType.TOOL_REJECTION_RATE, 0.3, 3, 2),
                new AlertRule("heartbeat-lost", AlertRecord.MetricType.HEARTBEAT_LOSS, 0, 1, 1),
                new AlertRule("queue-backlog", AlertRecord.MetricType.QUEUE_BACKLOG, 10, 2, 2));
    }

    public synchronized List<AlertRecord> evaluate(String tenantId, Instant from, Instant to) {
        MetricsSnapshot snapshot = metricsService.aggregate(tenantId, from, to);
        List<AlertRecord> changed = new ArrayList<>();
        Instant now = Instant.now(clock);
        for (AlertRule rule : rules) {
            String key = rule.name() + "|" + tenantId;
            double observed = observedValue(rule.metric(), snapshot);
            AlertRecord active = activeAlerts.get(key);
            if (observed > rule.threshold()) {
                healthyStreaks.put(key, 0);
                int streak = breachStreaks.merge(key, 1, Integer::sum);
                if (active != null) {
                    active.updateObserved(observed);
                } else if (streak >= rule.breachSamples()) {
                    AlertRecord alert = new AlertRecord("alert-" + UUID.randomUUID(), rule.name(), rule.metric(),
                            tenantId, resource(rule.metric(), tenantId),
                            message(rule.metric(), tenantId, observed, rule.threshold()), rule.threshold(), observed, now);
                    String notify = "告警触发: 规则=" + rule.name() + " 租户=" + tenantId
                            + " 当前值=" + format(observed) + " 阈值=" + rule.threshold();
                    notificationChannel.send(alert, defaultReceiver, notify);
                    activeAlerts.put(key, alert);
                    history.add(alert);
                    changed.add(alert);
                }
            } else {
                breachStreaks.put(key, 0);
                int healthy = healthyStreaks.merge(key, 1, Integer::sum);
                if (active != null && healthy >= rule.healthySamples()) {
                    active.resolve(now);
                    notificationChannel.send(active, defaultReceiver,
                            "告警恢复: 规则=" + rule.name() + " 租户=" + tenantId + " 当前值=" + format(observed));
                    activeAlerts.remove(key);
                    changed.add(active);
                }
            }
        }
        return changed;
    }

    private double observedValue(AlertRecord.MetricType metric, MetricsSnapshot snapshot) {
        return switch (metric) {
            case MODEL_ERROR_RATE -> snapshot.modelErrorRate();
            case QUOTA_UTILIZATION -> snapshot.maxQuotaUtilization();
            case TOOL_REJECTION_RATE -> snapshot.toolRejectionRate();
            case HEARTBEAT_LOSS -> snapshot.heartbeatLosts();
            case QUEUE_BACKLOG -> snapshot.maxQueueLength();
        };
    }

    private String resource(AlertRecord.MetricType metric, String tenantId) {
        return switch (metric) {
            case QUEUE_BACKLOG -> "tenant:" + tenantId + "/session-queue";
            case HEARTBEAT_LOSS -> "tenant:" + tenantId + "/execution-heartbeat";
            case QUOTA_UTILIZATION -> "tenant:" + tenantId + "/llm-quota";
            case TOOL_REJECTION_RATE -> "tenant:" + tenantId + "/tool-governance";
            case MODEL_ERROR_RATE -> "tenant:" + tenantId + "/model-gateway";
        };
    }

    private String message(AlertRecord.MetricType metric, String tenantId, double observed, double threshold) {
        String label = switch (metric) {
            case QUEUE_BACKLOG -> "会话队列积压";
            case HEARTBEAT_LOSS -> "心跳丢失";
            case QUOTA_UTILIZATION -> "配额即将耗尽";
            case TOOL_REJECTION_RATE -> "工具拒绝率异常";
            case MODEL_ERROR_RATE -> "模型调用错误率升高";
        };
        return label + ": 租户=" + tenantId + " 当前值=" + format(observed) + " 阈值=" + threshold;
    }

    private String format(double value) {
        return String.format("%.4f", value);
    }

    public synchronized List<AlertRecord> activeAlerts() {
        return List.copyOf(activeAlerts.values());
    }

    public synchronized List<AlertRecord> history() {
        return List.copyOf(history);
    }

    public List<AlertRule> rules() {
        return List.copyOf(rules);
    }
}
