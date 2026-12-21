package com.jn.harness.knowledge.query;

import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.error.HarnessException;
import com.jn.harness.knowledge.model.MetricQuery;
import com.jn.harness.knowledge.model.MetricQueryResult;
import com.jn.harness.knowledge.port.MetricStorePort;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/** 指标查询聚合服务：校验时间范围（左闭右开）并强制施加租户范围保护，跨租户条件直接拒绝。 */
public class MetricQueryService {

    private final MetricStorePort metricStore;

    public MetricQueryService(MetricStorePort metricStore) {
        if (metricStore == null) {
            throw new IllegalArgumentException("指标查询服务依赖端口不能为空");
        }
        this.metricStore = metricStore;
    }

    /** 按显式租户执行指标聚合：查询条件租户为空时补齐，不一致时按越权拒绝。 */
    public MetricQueryResult aggregate(String tenantId, MetricQuery query) {
        requireTenant(tenantId);
        if (query == null) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "指标查询不能为空",
                    Map.<String, Object>of("field", "metricQuery"));
        }
        String normalizedTenant = tenantId.trim();
        if (query.tenantId() != null && !query.tenantId().isBlank()
                && !normalizedTenant.equals(query.tenantId().trim())) {
            throw new HarnessException(ErrorCode.FORBIDDEN, "跨租户指标查询被拒绝",
                    Map.<String, Object>of("field", "tenantId", "tenantId", normalizedTenant,
                            "requestTenant", query.tenantId()));
        }
        if (query.metricName() == null || query.metricName().isBlank()) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "指标查询缺少指标名称",
                    Map.<String, Object>of("field", "metricName"));
        }
        if (query.from() == null) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "指标查询缺少起始时间",
                    Map.<String, Object>of("field", "from"));
        }
        if (query.to() == null) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "指标查询缺少结束时间",
                    Map.<String, Object>of("field", "to"));
        }
        if (query.from().isAfter(query.to())) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "指标查询时间范围非法：起始时间晚于结束时间",
                    Map.<String, Object>of("field", "from"));
        }
        return metricStore.aggregate(query.withTenantId(normalizedTenant));
    }

    /** 便捷聚合查询：按时间范围、分组维度与维度过滤条件聚合指标。 */
    public MetricQueryResult aggregate(String tenantId, String metricName, Instant from, Instant to,
                                       List<String> groupBy, Map<String, String> filters) {
        requireTenant(tenantId);
        return aggregate(tenantId, new MetricQuery(tenantId, metricName, from, to, groupBy, filters));
    }

    private static void requireTenant(String tenantId) {
        if (tenantId == null || tenantId.isBlank()) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "指标查询缺少租户标识",
                    Map.<String, Object>of("field", "tenantId"));
        }
    }
}
