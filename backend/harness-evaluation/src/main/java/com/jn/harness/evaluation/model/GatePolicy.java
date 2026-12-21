package com.jn.harness.evaluation.model;

import java.util.Collections;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 评测门禁策略：按评测层配置关键指标的最低阈值，并控制指标达标时是否将结果记录为新基线。
 */
public final class GatePolicy {

    private final Map<EvaluationLayer, Map<String, Double>> thresholds;
    private final boolean updateBaselineOnPass;

    public GatePolicy(Map<EvaluationLayer, Map<String, Double>> thresholds, boolean updateBaselineOnPass) {
        Map<EvaluationLayer, Map<String, Double>> copy = new EnumMap<>(EvaluationLayer.class);
        if (thresholds != null) {
            thresholds.forEach((layer, layerThresholds) -> {
                if (layer == null || layerThresholds == null) {
                    return;
                }
                Map<String, Double> layerCopy = new LinkedHashMap<>();
                layerThresholds.forEach((metric, value) -> {
                    if (metric != null && value != null) {
                        layerCopy.put(metric, value);
                    }
                });
                copy.put(layer, Collections.unmodifiableMap(layerCopy));
            });
        }
        this.thresholds = Collections.unmodifiableMap(copy);
        this.updateBaselineOnPass = updateBaselineOnPass;
    }

    /** 默认门禁：RAG 召回准确率不低于 0.7、上下文相关性不低于 0.5；Agent 完成率/工具正确率不低于 0.7、结论质量不低于 0.6；达标更新基线。 */
    public static GatePolicy defaults() {
        Map<EvaluationLayer, Map<String, Double>> map = new EnumMap<>(EvaluationLayer.class);
        Map<String, Double> rag = new LinkedHashMap<>();
        rag.put(EvaluationMetricNames.RAG_RECALL_ACCURACY, 0.7d);
        rag.put(EvaluationMetricNames.CONTEXT_RELEVANCE, 0.5d);
        map.put(EvaluationLayer.RAG, rag);
        Map<String, Double> agent = new LinkedHashMap<>();
        agent.put(EvaluationMetricNames.AGENT_TASK_COMPLETION_RATE, 0.7d);
        agent.put(EvaluationMetricNames.TOOL_CALL_ACCURACY, 0.7d);
        agent.put(EvaluationMetricNames.CONCLUSION_QUALITY, 0.6d);
        map.put(EvaluationLayer.AGENT, agent);
        return new GatePolicy(map, true);
    }

    public Map<String, Double> thresholdsFor(EvaluationLayer layer) {
        return thresholds.getOrDefault(layer, Map.of());
    }

    public boolean updateBaselineOnPass() {
        return updateBaselineOnPass;
    }

    /** 返回低于门禁阈值的指标及阈值（指标值 + 容差仍小于阈值）。 */
    public Map<String, Double> failedThresholds(EvaluationLayer layer, Map<String, Double> metrics) {
        Map<String, Double> failed = new LinkedHashMap<>();
        if (metrics == null) {
            return failed;
        }
        thresholdsFor(layer).forEach((metric, threshold) -> {
            Double actual = metrics.get(metric);
            if (actual != null && actual + 1e-9 < threshold) {
                failed.put(metric, threshold);
            }
        });
        return failed;
    }
}
