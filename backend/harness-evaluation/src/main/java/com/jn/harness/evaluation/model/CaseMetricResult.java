package com.jn.harness.evaluation.model;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 逐用例评测结果明细：记录输入、期望依据、实际召回/执行情况、判定依据、
 * 执行轨迹标识（Agent 层为执行标识与轨迹标识，工具调用列表）与失败原因。
 */
public record CaseMetricResult(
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

    public CaseMetricResult {
        expected = immutableObjects(expected);
        actual = immutableObjects(actual);
        decisionBasis = decisionBasis == null ? "" : decisionBasis;
        executionId = blankToNull(executionId);
        traceId = blankToNull(traceId);
        toolsInvoked = toolsInvoked == null ? List.of() : List.copyOf(toolsInvoked);
        failureReason = blankToNull(failureReason);
        metrics = immutableDoubles(metrics);
    }

    private static Map<String, Object> immutableObjects(Map<String, Object> source) {
        if (source == null || source.isEmpty()) {
            return Map.of();
        }
        Map<String, Object> copy = new LinkedHashMap<>();
        source.forEach((k, v) -> {
            if (k != null && v != null) {
                copy.put(k, v);
            }
        });
        return Collections.unmodifiableMap(copy);
    }

    private static Map<String, Double> immutableDoubles(Map<String, Double> source) {
        if (source == null || source.isEmpty()) {
            return Map.of();
        }
        Map<String, Double> copy = new LinkedHashMap<>();
        source.forEach((k, v) -> {
            if (k != null && v != null) {
                copy.put(k, v);
            }
        });
        return Collections.unmodifiableMap(copy);
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value;
    }
}
