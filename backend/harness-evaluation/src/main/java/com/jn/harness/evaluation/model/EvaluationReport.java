package com.jn.harness.evaluation.model;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 评测报告：包含指标、与基线的指标差值、逐用例明细、失败用例判定与门禁结论。
 * 关键指标低于门禁阈值时 passed=false 且 blocksRelease=true 阻断对应变更发布。
 */
public record EvaluationReport(
        String reportId,
        String taskId,
        String tenantId,
        EvaluationLayer layer,
        String datasetId,
        int datasetVersion,
        String agentId,
        String changeId,
        Map<String, Double> metrics,
        String baselineTaskId,
        Map<String, Double> baselineMetrics,
        Map<String, Double> metricDeltas,
        List<CaseMetricResult> caseResults,
        boolean passed,
        boolean blocksRelease,
        boolean baselineUpdated,
        String conclusion,
        long generatedAtMillis) {

    public EvaluationReport {
        agentId = blankToNull(agentId);
        changeId = blankToNull(changeId);
        metrics = immutableDoubles(metrics);
        baselineTaskId = blankToNull(baselineTaskId);
        baselineMetrics = immutableDoubles(baselineMetrics);
        metricDeltas = immutableDoubles(metricDeltas);
        caseResults = caseResults == null ? List.of() : List.copyOf(caseResults);
        conclusion = conclusion == null ? "" : conclusion;
    }

    public List<CaseMetricResult> failedCases() {
        return caseResults.stream().filter(r -> !r.passed()).toList();
    }

    public List<String> failedCaseIds() {
        return failedCases().stream().map(CaseMetricResult::caseId).toList();
    }

    /** 相对基线是否出现指标下降（任一差值为负）。 */
    public boolean regressed() {
        return metricDeltas.values().stream().anyMatch(delta -> delta < -1e-9);
    }

    public Optional<Double> delta(String metricName) {
        return Optional.ofNullable(metricDeltas.get(metricName));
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
