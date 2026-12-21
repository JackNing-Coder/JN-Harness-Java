package com.jn.harness.knowledge.model;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/** 指标聚合结果：记录查询范围、分组维度与聚合分组列表。 */
public record MetricQueryResult(
        String tenantId,
        String metricName,
        Instant from,
        Instant to,
        List<String> groupBy,
        Map<String, String> filters,
        List<MetricAggregate> aggregates,
        long totalPoints) {

    public MetricQueryResult {
        groupBy = groupBy == null ? List.of() : List.copyOf(groupBy);
        filters = filters == null ? Map.of() : Map.copyOf(filters);
        aggregates = aggregates == null ? List.of() : List.copyOf(aggregates);
    }
}
