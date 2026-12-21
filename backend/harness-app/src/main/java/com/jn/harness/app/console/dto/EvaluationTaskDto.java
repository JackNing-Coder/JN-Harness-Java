package com.jn.harness.app.console.dto;

import com.jn.harness.evaluation.model.EvalTask;

import java.util.Map;

/** 评测任务视图：固定数据集版本、触发来源、状态、耗时、指标与失败信息。 */
public record EvaluationTaskDto(
        String taskId,
        String tenantId,
        String layer,
        String datasetId,
        int datasetVersion,
        String agentId,
        String changeId,
        String trigger,
        String status,
        long createdAtMillis,
        Long startedAtMillis,
        Long finishedAtMillis,
        Long durationMillis,
        Map<String, Double> metrics,
        String reportId,
        String failureStage,
        String failureReason) {

    public EvaluationTaskDto {
        metrics = metrics == null ? Map.of() : Map.copyOf(metrics);
    }

    public static EvaluationTaskDto from(EvalTask task) {
        if (task == null) {
            return null;
        }
        return new EvaluationTaskDto(
                task.taskId(),
                task.tenantId(),
                task.layer() == null ? null : task.layer().name(),
                task.datasetId(),
                task.datasetVersion(),
                task.agentId(),
                task.changeId(),
                task.trigger() == null ? null : task.trigger().name(),
                task.status() == null ? null : task.status().name(),
                task.createdAtMillis(),
                task.startedAtMillis(),
                task.finishedAtMillis(),
                task.durationMillis(),
                task.metrics(),
                task.reportId(),
                task.failureStage(),
                task.failureReason());
    }
}
