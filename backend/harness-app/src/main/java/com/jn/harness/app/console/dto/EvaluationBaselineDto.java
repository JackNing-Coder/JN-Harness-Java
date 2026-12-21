package com.jn.harness.app.console.dto;

import com.jn.harness.evaluation.model.EvaluationBaseline;

import java.util.Map;

/** 评测基线视图：同一租户、评测层、数据集与 Agent 下达标的指标快照。 */
public record EvaluationBaselineDto(
        String baselineId,
        String tenantId,
        String layer,
        String datasetId,
        String agentId,
        int datasetVersion,
        String taskId,
        Map<String, Double> metrics,
        long createdAtMillis) {

    public EvaluationBaselineDto {
        metrics = metrics == null ? Map.of() : Map.copyOf(metrics);
    }

    public static EvaluationBaselineDto from(EvaluationBaseline baseline) {
        if (baseline == null) {
            return null;
        }
        return new EvaluationBaselineDto(
                baseline.baselineId(),
                baseline.tenantId(),
                baseline.layer() == null ? null : baseline.layer().name(),
                baseline.datasetId(),
                baseline.agentId(),
                baseline.datasetVersion(),
                baseline.taskId(),
                baseline.metrics(),
                baseline.createdAtMillis());
    }
}
