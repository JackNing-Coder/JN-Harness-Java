package com.jn.harness.app.console.dto;

import java.util.Map;

/** 质量评测概览：数据集数、任务按层/状态计数、最近门禁结果与回归映射数。 */
public record EvaluationOverviewDto(
        String tenantId,
        int datasetCount,
        int enabledDatasetCount,
        int taskCount,
        Map<String, Integer> tasksByLayer,
        Map<String, Integer> tasksByStatus,
        EvaluationGateDto latestGate,
        int regressionMappingCount) {

    public EvaluationOverviewDto {
        tasksByLayer = tasksByLayer == null ? Map.of() : Map.copyOf(tasksByLayer);
        tasksByStatus = tasksByStatus == null ? Map.of() : Map.copyOf(tasksByStatus);
    }
}
