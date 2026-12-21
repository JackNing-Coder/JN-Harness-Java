package com.jn.harness.knowledge.model;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/** 指标聚合分组结果：分组键、求和值、均值与参与点数。 */
public record MetricAggregate(
        Map<String, String> groupKey,
        double sum,
        double avg,
        long count) {

    public MetricAggregate {
        if (groupKey == null || groupKey.isEmpty()) {
            groupKey = Map.of();
        } else {
            Map<String, String> copy = new LinkedHashMap<>();
            groupKey.forEach((k, v) -> {
                if (k != null && v != null) {
                    copy.put(k, v);
                }
            });
            groupKey = Collections.unmodifiableMap(copy);
        }
    }
}
