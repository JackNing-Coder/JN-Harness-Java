package com.jn.harness.evaluation.model;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 评测任务：记录评测层、数据集固定版本、Agent、关联变更、触发来源、状态、耗时与指标结果。
 * 任务一旦创建，数据集版本即被固定，重跑沿用原版本。
 */
public record EvalTask(
        String taskId,
        String tenantId,
        EvaluationLayer layer,
        String datasetId,
        int datasetVersion,
        String agentId,
        String changeId,
        EvalTrigger trigger,
        EvalTaskStatus status,
        long createdAtMillis,
        Long startedAtMillis,
        Long finishedAtMillis,
        Long durationMillis,
        Map<String, Double> metrics,
        String reportId,
        String failureStage,
        String failureReason) {

    public EvalTask {
        metrics = metrics == null ? Map.of() : copyMetrics(metrics);
        agentId = blankToNull(agentId);
        changeId = blankToNull(changeId);
        reportId = blankToNull(reportId);
        failureStage = blankToNull(failureStage);
        failureReason = blankToNull(failureReason);
    }

    /** 构造等待执行的评测任务。 */
    public static EvalTask pending(String taskId, String tenantId, EvaluationLayer layer, String datasetId,
                                   int datasetVersion, String agentId, String changeId,
                                   EvalTrigger trigger, long createdAtMillis) {
        return new EvalTask(taskId, tenantId, layer, datasetId, datasetVersion, agentId, changeId,
                trigger, EvalTaskStatus.PENDING, createdAtMillis, null, null, null,
                Map.of(), null, null, null);
    }

    public EvalTask withRunning(long startMillis) {
        return new EvalTask(taskId, tenantId, layer, datasetId, datasetVersion, agentId, changeId,
                trigger, EvalTaskStatus.RUNNING, createdAtMillis, startMillis, null, null,
                Map.of(), null, null, null);
    }

    public EvalTask withCompleted(Map<String, Double> resultMetrics, String reportIdValue,
                                  long finishedAt, long duration) {
        return new EvalTask(taskId, tenantId, layer, datasetId, datasetVersion, agentId, changeId,
                trigger, EvalTaskStatus.COMPLETED, createdAtMillis, startedAtMillis, finishedAt, duration,
                resultMetrics, reportIdValue, null, null);
    }

    public EvalTask withFailed(String stage, String reason, long finishedAt, long duration) {
        return new EvalTask(taskId, tenantId, layer, datasetId, datasetVersion, agentId, changeId,
                trigger, EvalTaskStatus.FAILED, createdAtMillis, startedAtMillis, finishedAt, duration,
                metrics, null, stage, reason);
    }

    private static Map<String, Double> copyMetrics(Map<String, Double> source) {
        Map<String, Double> copy = new LinkedHashMap<>();
        source.forEach((k, v) -> {
            if (k != null && v != null) {
                copy.put(k, v);
            }
        });
        return java.util.Collections.unmodifiableMap(copy);
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value;
    }
}
