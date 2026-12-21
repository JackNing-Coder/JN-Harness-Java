package com.jn.harness.app.console.dto;

/** 注册回归映射请求：变更类型、评测层、目标数据集（可选固定版本与 Agent）。 */
public record RegressionMappingCreateRequest(
        String changeType,
        String layer,
        String targetAgentId,
        String datasetId,
        Integer datasetVersion) {
}
