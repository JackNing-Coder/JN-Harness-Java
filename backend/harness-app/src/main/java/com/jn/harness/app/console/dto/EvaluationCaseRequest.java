package com.jn.harness.app.console.dto;

import java.util.List;

/** 评测用例创建请求：输入与期望依据，enabled 缺省为启用。 */
public record EvaluationCaseRequest(
        String caseId,
        String input,
        List<String> expectedEvidenceIds,
        List<String> expectedKeywords,
        List<String> expectedTools,
        Boolean enabled) {

    public EvaluationCaseRequest {
        expectedEvidenceIds = expectedEvidenceIds == null ? null : List.copyOf(expectedEvidenceIds);
        expectedKeywords = expectedKeywords == null ? null : List.copyOf(expectedKeywords);
        expectedTools = expectedTools == null ? null : List.copyOf(expectedTools);
    }
}
