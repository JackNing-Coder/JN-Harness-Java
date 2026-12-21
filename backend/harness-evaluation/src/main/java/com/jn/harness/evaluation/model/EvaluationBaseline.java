package com.jn.harness.evaluation.model;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 评测基线：同一租户、评测层、数据集与 Agent 下达标的指标快照，用于后续评测对比。
 * 任务失败或门禁不通过不会覆盖已有基线。
 */
public record EvaluationBaseline(
        String baselineId,
        String tenantId,
        EvaluationLayer layer,
        String datasetId,
        String agentId,
        int datasetVersion,
        String taskId,
        Map<String, Double> metrics,
        long createdAtMillis) {

    public EvaluationBaseline {
        agentId = agentId == null || agentId.isBlank() ? null : agentId;
        metrics = immutableDoubles(metrics);
    }

    private static Map<String, Double> immutableDoubles(Map<String, Double> source) {
        if (source == null || source.isEmpty()) {
            return Map.of();
        }
        Map<String, Double> copy = new LinkedHashMap<>();
        source.forEach((k, v) -> {
            if (k != null && v != null) {
                copy.put(k, v);
            }
        });
        return Collections.unmodifiableMap(copy);
    }
}
