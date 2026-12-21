package com.jn.harness.app.console.dto;

import com.jn.harness.evaluation.model.CaseMetricResult;

import java.util.List;
import java.util.Map;

/** 逐用例评测结果视图：输入、判定、期望与实际、判定依据、执行轨迹标识与用例指标。 */
public record EvaluationCaseResultDto(
        String caseId,
        String input,
        boolean passed,
        Map<String, Object> expected,
        Map<String, Object> actual,
        String decisionBasis,
        String executionId,
        String traceId,
        List<String> toolsInvoked,
        String failureReason,
        Map<String, Double> metrics) {

    public EvaluationCaseResultDto {
        expected = expected == null ? Map.of() : Map.copyOf(expected);
        actual = actual == null ? Map.of() : Map.copyOf(actual);
        toolsInvoked = toolsInvoked == null ? List.of() : List.copyOf(toolsInvoked);
        metrics = metrics == null ? Map.of() : Map.copyOf(metrics);
    }

    public static EvaluationCaseResultDto from(CaseMetricResult result) {
        if (result == null) {
            return null;
        }
        return new EvaluationCaseResultDto(
                result.caseId(),
                result.input(),
                result.passed(),
                result.expected(),
                result.actual(),
                result.decisionBasis(),
                result.executionId(),
                result.traceId(),
                result.toolsInvoked(),
                result.failureReason(),
                result.metrics());
    }
}
