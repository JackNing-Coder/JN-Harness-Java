package com.jn.harness.knowledge.port;

import com.jn.harness.knowledge.model.MetricPoint;
import com.jn.harness.knowledge.model.MetricQuery;
import com.jn.harness.knowledge.model.MetricQueryResult;

import java.util.List;

/** 指标数据端口（prod: ClickHouse，local: 本地指标数据）。 */
public interface MetricStorePort {

    void write(List<MetricPoint> points);

    /** 按时间范围与维度聚合指标；请求必须携带租户标识，跨租户数据不可见。 */
    MetricQueryResult aggregate(MetricQuery query);
}
