package com.jn.harness.app.console.dto;

import com.jn.harness.evaluation.model.EvalCase;

import java.util.List;

/** 评测用例视图：用例输入与期望依据（RAG 期望证据/关键词、Agent 期望关键词/工具）。 */
public record EvaluationCaseDto(
        String caseId,
        String input,
        List<String> expectedEvidenceIds,
        List<String> expectedKeywords,
        List<String> expectedTools,
        boolean enabled) {

    public EvaluationCaseDto {
        expectedEvidenceIds = expectedEvidenceIds == null ? List.of() : List.copyOf(expectedEvidenceIds);
        expectedKeywords = expectedKeywords == null ? List.of() : List.copyOf(expectedKeywords);
        expectedTools = expectedTools == null ? List.of() : List.copyOf(expectedTools);
    }

    public static EvaluationCaseDto from(EvalCase evalCase) {
        if (evalCase == null) {
            return null;
        }
        return new EvaluationCaseDto(
                evalCase.caseId(),
                evalCase.input(),
                evalCase.expectedEvidenceIds().stream().sorted().toList(),
                evalCase.expectedKeywords(),
                evalCase.expectedTools().stream().sorted().toList(),
                evalCase.enabled());
    }
}
