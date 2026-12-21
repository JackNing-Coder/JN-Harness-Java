package com.jn.harness.app.console.dto;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 评测历史与趋势视图：按时间升序的任务列表与按指标名聚合的趋势点序列。 */
public record EvaluationTrendsDto(
        List<EvaluationTaskDto> tasks,
        Map<String, List<MetricPointDto>> trends) {

    public EvaluationTrendsDto {
        tasks = tasks == null ? List.of() : List.copyOf(tasks);
        if (trends == null || trends.isEmpty()) {
            trends = Map.of();
        } else {
            Map<String, List<MetricPointDto>> copy = new LinkedHashMap<>();
            trends.forEach((metric, points) -> copy.put(metric,
                    points == null ? List.of() : List.copyOf(points)));
            trends = Collections.unmodifiableMap(copy);
        }
    }
}
