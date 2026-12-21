package com.jn.harness.evaluation.model;

import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.error.HarnessException;

import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 评测用例：一条输入与判定依据。RAG 用例以期望证据与期望关键词判定召回，
 * Agent 用例以期望关键词与期望工具判定结论质量与工具调用正确性。
 */
public record EvalCase(
        String caseId,
        String input,
        Set<String> expectedEvidenceIds,
        List<String> expectedKeywords,
        Set<String> expectedTools,
        boolean enabled) {

    public EvalCase {
        if (caseId == null || caseId.isBlank()) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "评测用例缺少用例标识",
                    Map.<String, Object>of("field", "caseId"));
        }
        if (input == null || input.isBlank()) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "评测用例缺少输入",
                    Map.<String, Object>of("field", "input", "caseId", caseId));
        }
        expectedEvidenceIds = expectedEvidenceIds == null ? Set.of() : Set.copyOf(expectedEvidenceIds);
        expectedKeywords = expectedKeywords == null ? List.of() : List.copyOf(expectedKeywords);
        expectedTools = expectedTools == null ? Set.of() : Set.copyOf(expectedTools);
    }

    /** 构造 RAG 检索层评测用例。 */
    public static EvalCase rag(String caseId, String input, Set<String> expectedEvidenceIds,
                               List<String> expectedKeywords) {
        return new EvalCase(caseId, input, expectedEvidenceIds, expectedKeywords, Set.of(), true);
    }

    /** 构造 Agent 端到端评测用例。 */
    public static EvalCase agent(String caseId, String input, List<String> expectedKeywords,
                                 Set<String> expectedTools) {
        return new EvalCase(caseId, input, Set.of(), expectedKeywords, expectedTools, true);
    }

    public EvalCase withEnabled(boolean value) {
        return new EvalCase(caseId, input, expectedEvidenceIds, expectedKeywords, expectedTools, value);
    }
}
