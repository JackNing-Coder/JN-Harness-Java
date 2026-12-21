package com.jn.harness.evaluation.model;

/**
 * 回归触发映射：将某类变更按租户映射到指定评测层、数据集版本与目标 Agent。
 * targetAgentId 为空表示该租户下该层所有数据集/Agent 均参与回归。
 */
public record RegressionMapping(
        String mappingId,
        String tenantId,
        ChangeType changeType,
        EvaluationLayer layer,
        String targetAgentId,
        String datasetId,
        Integer datasetVersion,
        boolean enabled) {

    public RegressionMapping {
        targetAgentId = targetAgentId == null || targetAgentId.isBlank() ? null : targetAgentId;
    }

    public RegressionMapping withEnabled(boolean value) {
        return new RegressionMapping(mappingId, tenantId, changeType, layer, targetAgentId,
                datasetId, datasetVersion, value);
    }
}
