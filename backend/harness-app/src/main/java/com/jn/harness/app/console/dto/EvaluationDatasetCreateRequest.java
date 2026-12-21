package com.jn.harness.app.console.dto;

import java.util.List;

/** 创建评测数据集请求：名称、评测层、目标 Agent、初始用例与版本说明。 */
public record EvaluationDatasetCreateRequest(
        String name,
        String description,
        String layer,
        String targetAgentId,
        List<EvaluationCaseRequest> cases,
        String note) {

    public EvaluationDatasetCreateRequest {
        cases = cases == null ? null : List.copyOf(cases);
    }
}
