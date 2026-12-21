package com.jn.harness.app.console.dto;

import com.jn.harness.evaluation.model.RegressionMapping;

/** 回归触发映射视图：变更类型到评测层、目标数据集版本与可选 Agent 的映射。 */
public record RegressionMappingDto(
        String mappingId,
        String tenantId,
        String changeType,
        String layer,
        String targetAgentId,
        String datasetId,
        Integer datasetVersion,
        boolean enabled) {

    public static RegressionMappingDto from(RegressionMapping mapping) {
        if (mapping == null) {
            return null;
        }
        return new RegressionMappingDto(
                mapping.mappingId(),
                mapping.tenantId(),
                mapping.changeType() == null ? null : mapping.changeType().name(),
                mapping.layer() == null ? null : mapping.layer().name(),
                mapping.targetAgentId(),
                mapping.datasetId(),
                mapping.datasetVersion(),
                mapping.enabled());
    }
}
