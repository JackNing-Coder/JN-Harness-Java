package com.jn.harness.evaluation.model;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 单层评测执行结果：整体指标与逐用例明细。 */
public record EvaluationOutcome(
        Map<String, Double> metrics,
        List<CaseMetricResult> caseResults) {

    public EvaluationOutcome {
        if (metrics == null || metrics.isEmpty()) {
            metrics = Map.of();
        } else {
            Map<String, Double> copy = new LinkedHashMap<>();
            metrics.forEach((k, v) -> {
                if (k != null && v != null) {
                    copy.put(k, v);
                }
            });
            metrics = Collections.unmodifiableMap(copy);
        }
        caseResults = caseResults == null ? List.of() : List.copyOf(caseResults);
    }
}
