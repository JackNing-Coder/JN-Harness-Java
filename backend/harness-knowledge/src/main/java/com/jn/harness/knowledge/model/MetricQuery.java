package com.jn.harness.knowledge.model;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 指标聚合查询：强制租户范围，按时间范围（左闭右开）与维度分组过滤聚合。 */
public record MetricQuery(
        String tenantId,
        String metricName,
        Instant from,
        Instant to,
        List<String> groupBy,
        Map<String, String> filters) {

    public MetricQuery {
        groupBy = groupBy == null ? List.of() : List.copyOf(new ArrayList<>(groupBy));
        if (filters == null || filters.isEmpty()) {
            filters = Map.of();
        } else {
            Map<String, String> copy = new LinkedHashMap<>();
            filters.forEach((k, v) -> {
                if (k != null && v != null) {
                    copy.put(k, v);
                }
            });
            filters = Collections.unmodifiableMap(copy);
        }
    }

    public MetricQuery withTenantId(String tenantId) {
        return new MetricQuery(tenantId, metricName, from, to, groupBy, filters);
    }
}
