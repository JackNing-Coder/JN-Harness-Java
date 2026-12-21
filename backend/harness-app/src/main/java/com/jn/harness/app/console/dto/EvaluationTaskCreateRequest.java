package com.jn.harness.app.console.dto;

/** 手动创建评测任务请求：评测层、数据集（可选固定版本）与 Agent。 */
public record EvaluationTaskCreateRequest(
        String layer,
        String datasetId,
        Integer datasetVersion,
        String agentId) {
}
