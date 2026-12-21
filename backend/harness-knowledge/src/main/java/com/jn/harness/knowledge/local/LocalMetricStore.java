package com.jn.harness.knowledge.local;

import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.error.HarnessException;
import com.jn.harness.knowledge.model.MetricAggregate;
import com.jn.harness.knowledge.model.MetricPoint;
import com.jn.harness.knowledge.model.MetricQuery;
import com.jn.harness.knowledge.model.MetricQueryResult;
import com.jn.harness.knowledge.port.MetricStorePort;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CopyOnWriteArrayList;

/** 本地指标数据存储：强制租户范围保护，支持按左闭右开时间范围与维度过滤聚合。 */
public class LocalMetricStore implements MetricStorePort {

    private final List<MetricPoint> points = new CopyOnWriteArrayList<>();

    @Override
    public void write(List<MetricPoint> batch) {
        if (batch == null || batch.isEmpty()) {
            return;
        }
        for (MetricPoint point : batch) {
            if (point == null) {
                throw new HarnessException(ErrorCode.VALIDATION_ERROR, "指标数据点不能为空");
            }
            points.add(point);
        }
    }

    @Override
    public MetricQueryResult aggregate(MetricQuery query) {
        if (query == null) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "指标查询请求不能为空");
        }
        if (query.tenantId() == null || query.tenantId().isBlank()) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "指标查询必须限定租户范围",
                    Map.<String, Object>of("field", "tenantId"));
        }
        if (query.metricName() == null || query.metricName().isBlank()) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "指标查询缺少指标名称",
                    Map.<String, Object>of("field", "metricName"));
        }
        if (query.from() != null && query.to() != null && query.from().isAfter(query.to())) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "指标查询时间范围非法：起始时间晚于结束时间",
                    Map.<String, Object>of("field", "from"));
        }
        Map<String, Accumulator> groups = new LinkedHashMap<>();
        long matched = 0;
        for (MetricPoint point : points) {
            if (!matches(query, point)) {
                continue;
            }
            matched++;
            Map<String, String> groupKey = new LinkedHashMap<>();
            for (String dimension : query.groupBy()) {
                if (dimension == null || dimension.isBlank()) {
                    continue;
                }
                groupKey.put(dimension, point.dimensions().getOrDefault(dimension, ""));
            }
            String key = canonicalGroupKey(query.groupBy(), groupKey);
            Accumulator accumulator = groups.computeIfAbsent(key, k -> new Accumulator(groupKey));
            accumulator.add(point.value());
        }
        List<MetricAggregate> aggregates = new ArrayList<>();
        groups.values().forEach(acc -> aggregates.add(acc.toAggregate()));
        aggregates.sort(Comparator.comparing(aggregate -> aggregate.groupKey().toString()));
        return new MetricQueryResult(query.tenantId(), query.metricName(), query.from(), query.to(),
                query.groupBy(), query.filters(), aggregates, matched);
    }

    private static boolean matches(MetricQuery query, MetricPoint point) {
        if (!query.tenantId().equals(point.tenantId())) {
            return false;
        }
        if (!query.metricName().equals(point.metricName())) {
            return false;
        }
        if (query.from() != null && point.timestamp().isBefore(query.from())) {
            return false;
        }
        if (query.to() != null && !point.timestamp().isBefore(query.to())) {
            return false;
        }
        for (Map.Entry<String, String> filter : query.filters().entrySet()) {
            if (!Objects.equals(filter.getValue(), point.dimensions().get(filter.getKey()))) {
                return false;
            }
        }
        return true;
    }

    private static String canonicalGroupKey(List<String> groupBy, Map<String, String> groupKey) {
        StringBuilder sb = new StringBuilder();
        for (String dimension : groupBy) {
            if (dimension == null || dimension.isBlank()) {
                continue;
            }
            sb.append(dimension).append('=').append(groupKey.getOrDefault(dimension, "")).append('\u0001');
        }
        return sb.toString();
    }

    private static final class Accumulator {
        private final Map<String, String> groupKey;
        private double sum;
        private long count;

        private Accumulator(Map<String, String> groupKey) {
            this.groupKey = groupKey;
        }

        private void add(double value) {
            sum += value;
            count++;
        }

        private MetricAggregate toAggregate() {
            double avg = count == 0 ? 0d : sum / count;
            return new MetricAggregate(groupKey, sum, avg, count);
        }
    }
}
