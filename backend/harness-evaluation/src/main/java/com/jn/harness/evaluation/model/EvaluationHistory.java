package com.jn.harness.evaluation.model;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 评测历史查询结果：按时间升序的评测任务列表与按指标名聚合的趋势点序列。 */
public record EvaluationHistory(
        List<EvalTask> tasks,
        Map<String, List<MetricPoint>> trends) {

    public EvaluationHistory {
        tasks = tasks == null ? List.of() : List.copyOf(tasks);
        if (trends == null || trends.isEmpty()) {
            trends = Map.of();
        } else {
            Map<String, List<MetricPoint>> copy = new LinkedHashMap<>();
            trends.forEach((metric, points) -> {
                if (metric != null) {
                    copy.put(metric, points == null ? List.of() : List.copyOf(points));
                }
            });
            trends = Collections.unmodifiableMap(copy);
        }
    }
}
