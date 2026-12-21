package com.jn.harness.knowledge;

import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.error.HarnessException;
import com.jn.harness.knowledge.local.LocalGraphStore;
import com.jn.harness.knowledge.local.LocalMetricStore;
import com.jn.harness.knowledge.model.Classification;
import com.jn.harness.knowledge.model.GraphEdge;
import com.jn.harness.knowledge.model.GraphNode;
import com.jn.harness.knowledge.model.GraphPath;
import com.jn.harness.knowledge.model.GraphPathQuery;
import com.jn.harness.knowledge.model.MetricAggregate;
import com.jn.harness.knowledge.model.MetricPoint;
import com.jn.harness.knowledge.model.MetricQuery;
import com.jn.harness.knowledge.model.MetricQueryResult;
import com.jn.harness.knowledge.query.GraphQueryService;
import com.jn.harness.knowledge.query.MetricQueryService;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 图谱路径查询与指标聚合服务测试：关系路径返回、时间范围聚合与租户范围保护。 */
class GraphAndMetricQueryServiceTest {

    private static final Instant JAN_FIRST = Instant.parse("2026-01-01T00:00:00Z");
    private static final Instant FEB_FIRST = Instant.parse("2026-02-01T00:00:00Z");
    private static final Instant MAR_FIRST = Instant.parse("2026-03-01T00:00:00Z");
    private static final Instant JAN_TENTH = Instant.parse("2026-01-10T00:00:00Z");
    private static final Instant JAN_TWENTIETH = Instant.parse("2026-01-20T00:00:00Z");
    private static final Instant JAN_TWENTY_FIFTH = Instant.parse("2026-01-25T00:00:00Z");
    private static final Instant FEB_FIFTH = Instant.parse("2026-02-05T00:00:00Z");

    @Test
    void graphPathQuery_returnsRelationPathsPropertiesAndEnforcesTenantScope() {
        LocalGraphStore graphStore = new LocalGraphStore();
        GraphNode login = GraphNode.of("tenant-a", "doc-a", "测评项", "登录认证", Classification.INTERNAL,
                Map.of("owner", "security-team"));
        GraphNode baseline = GraphNode.of("tenant-a", "doc-a", "政策条款", "安全基线", Classification.INTERNAL,
                Map.of("clause", "4.2"));
        GraphNode object = GraphNode.of("tenant-a", "doc-b", "业务对象", "统一登录", Classification.INTERNAL,
                Map.of("domain", "identity"));
        GraphNode secret = GraphNode.of("tenant-a", "doc-secret", "政策条款", "机密条款",
                Classification.CONFIDENTIAL, Map.of("clause", "9.9"));
        graphStore.upsertNodes(List.of(login, baseline, object, secret));
        graphStore.upsertEdges(List.of(
                GraphEdge.of("tenant-a", "doc-a", login, "依据", baseline, Classification.INTERNAL,
                        Map.of("weight", 0.9d)),
                GraphEdge.of("tenant-a", "doc-b", object, "遵循", baseline, Classification.INTERNAL,
                        Map.of("weight", 0.8d)),
                GraphEdge.of("tenant-a", "doc-secret", login, "参考", secret, Classification.CONFIDENTIAL,
                        Map.of("weight", 0.8d))));
        GraphQueryService service = new GraphQueryService(graphStore);

        // 起止实体 + 关系类型过滤返回路径与节点属性
        GraphPathQuery query = GraphPathQuery.of("tenant-a", "测评项", "登录认证", "政策条款", "安全基线")
                .withRelationType("依据");
        List<GraphPath> paths = service.findPaths("tenant-a", query);
        assertThat(paths).hasSize(1);
        GraphPath path = paths.get(0);
        assertThat(path.nodes()).hasSize(2);
        assertThat(path.edges()).hasSize(1);
        assertThat(path.edges().get(0).type()).isEqualTo("依据");
        assertThat(path.edges().get(0).properties()).containsEntry("weight", 0.9d);
        assertThat(path.nodes().get(0).properties()).containsEntry("owner", "security-team");
        assertThat(path.nodes().get(1).properties()).containsEntry("clause", "4.2");
        assertThat(path.confidence()).isEqualTo(0.9d);
        assertThat(path.describe()).contains("测评项[登录认证]").contains("-[依据]->").contains("政策条款[安全基线]");
        assertThat(service.findPaths("tenant-a", "测评项", "登录认证", "政策条款", "安全基线")).hasSize(1);

        // 关系类型不匹配返回为空
        assertThat(service.findPaths("tenant-a", query.withRelationType("遵循"))).isEmpty();

        // 密级上限：默认 INTERNAL 看不到 CONFIDENTIAL 目标；提升至 CONFIDENTIAL 后可见
        GraphPathQuery secretQuery = GraphPathQuery.of("tenant-a", "测评项", "登录认证", "政策条款", "机密条款");
        assertThat(service.findPaths("tenant-a", secretQuery)).isEmpty();
        List<GraphPath> secretPaths = service.findPaths("tenant-a",
                secretQuery.withMaxClassification(Classification.CONFIDENTIAL));
        assertThat(secretPaths).hasSize(1);
        assertThat(secretPaths.get(0).edges().get(0).type()).isEqualTo("参考");
        assertThat(secretPaths.get(0).confidence()).isEqualTo(0.8d);

        // 租户隔离：跨租户条件被拒绝，其他租户看不到数据
        assertThatThrownBy(() -> service.findPaths("tenant-b", query))
                .isInstanceOfSatisfying(HarnessException.class, ex -> {
                    assertThat(ex.errorCode()).isEqualTo(ErrorCode.FORBIDDEN);
                    assertThat(ex.detail("field")).contains("tenantId");
                });
        assertThat(service.findPaths("tenant-b",
                GraphPathQuery.of("tenant-b", "测评项", "登录认证", "政策条款", "安全基线"))).isEmpty();
        assertThat(service.searchNodes("tenant-a", "登录", null, Classification.INTERNAL, 10)).hasSize(2);
        assertThat(service.searchNodes("tenant-a", "登录", null, Classification.PUBLIC, 10)).isEmpty();
        assertThat(service.searchNodes("tenant-b", "登录", "测评项", Classification.INTERNAL, 10)).isEmpty();

        // 参数校验
        assertThatThrownBy(() -> service.findPaths(" ", query))
                .isInstanceOfSatisfying(HarnessException.class, ex -> {
                    assertThat(ex.errorCode()).isEqualTo(ErrorCode.VALIDATION_ERROR);
                    assertThat(ex.detail("field")).contains("tenantId");
                });
        assertThatThrownBy(() -> service.findPaths((GraphPathQuery) null))
                .isInstanceOfSatisfying(HarnessException.class, ex ->
                        assertThat(ex.errorCode()).isEqualTo(ErrorCode.VALIDATION_ERROR));
    }

    @Test
    void metricAggregation_respectsTimeRangeDimensionsAndTenantProtection() {
        LocalMetricStore metricStore = new LocalMetricStore();
        metricStore.write(List.of(
                new MetricPoint("tenant-a", "api_latency", JAN_TENTH,
                        Map.of("module", "pay", "severity", "high"), 120d),
                new MetricPoint("tenant-a", "api_latency", JAN_TWENTIETH,
                        Map.of("module", "pay", "severity", "low"), 80d),
                new MetricPoint("tenant-a", "api_latency", JAN_TWENTY_FIFTH,
                        Map.of("module", "order", "severity", "high"), 200d),
                new MetricPoint("tenant-a", "api_latency", FEB_FIFTH,
                        Map.of("module", "pay", "severity", "high"), 300d),
                new MetricPoint("tenant-b", "api_latency", JAN_TENTH,
                        Map.of("module", "pay", "severity", "high"), 999d)));
        MetricQueryService service = new MetricQueryService(metricStore);

        // 按时间范围 + 维度分组聚合，租户 A 仅统计自身数据
        MetricQueryResult january = service.aggregate("tenant-a", new MetricQuery("tenant-a", "api_latency",
                JAN_FIRST, FEB_FIRST, List.of("module"), Map.of()));
        assertThat(january.tenantId()).isEqualTo("tenant-a");
        assertThat(january.metricName()).isEqualTo("api_latency");
        assertThat(january.totalPoints()).isEqualTo(3L);
        assertThat(january.aggregates()).hasSize(2);
        MetricAggregate pay = january.aggregates().stream()
                .filter(a -> "pay".equals(a.groupKey().get("module"))).findFirst().orElseThrow();
        assertThat(pay.groupKey()).containsEntry("module", "pay");
        assertThat(pay.sum()).isEqualTo(200.0d);
        assertThat(pay.avg()).isEqualTo(100.0d);
        assertThat(pay.count()).isEqualTo(2L);
        MetricAggregate order = january.aggregates().stream()
                .filter(a -> "order".equals(a.groupKey().get("module"))).findFirst().orElseThrow();
        assertThat(order.sum()).isEqualTo(200.0d);
        assertThat(order.avg()).isEqualTo(200.0d);
        assertThat(order.count()).isEqualTo(1L);

        // 时间范围左闭右开
        MetricQueryResult boundary = service.aggregate("tenant-a", new MetricQuery("tenant-a", "api_latency",
                JAN_TENTH, JAN_TWENTIETH, List.of("module"), Map.of()));
        assertThat(boundary.totalPoints()).isEqualTo(1L);
        assertThat(boundary.aggregates()).hasSize(1);
        assertThat(boundary.aggregates().get(0).sum()).isEqualTo(120.0d);

        // 多维度分组与维度过滤
        MetricQueryResult highSeverity = service.aggregate("tenant-a", new MetricQuery("tenant-a",
                "api_latency", JAN_FIRST, FEB_FIRST, List.of("module", "severity"),
                Map.of("severity", "high")));
        assertThat(highSeverity.totalPoints()).isEqualTo(2L);
        assertThat(highSeverity.aggregates()).hasSize(2);
        assertThat(highSeverity.aggregates()).anySatisfy(aggregate -> {
            assertThat(aggregate.groupKey()).containsEntry("module", "pay").containsEntry("severity", "high");
            assertThat(aggregate.sum()).isEqualTo(120.0d);
            assertThat(aggregate.count()).isEqualTo(1L);
        });
        assertThat(highSeverity.aggregates()).anySatisfy(aggregate -> {
            assertThat(aggregate.groupKey()).containsEntry("module", "order").containsEntry("severity", "high");
            assertThat(aggregate.sum()).isEqualTo(200.0d);
        });

        // 二月范围查询
        MetricQueryResult february = service.aggregate("tenant-a", "api_latency", FEB_FIRST, MAR_FIRST,
                List.of("module"), Map.of());
        assertThat(february.totalPoints()).isEqualTo(1L);
        assertThat(february.aggregates()).hasSize(1);
        assertThat(february.aggregates().get(0).sum()).isEqualTo(300.0d);

        // 查询条件租户为空时按显式租户补齐，租户 B 只看到自己的数据
        MetricQuery tenantless = new MetricQuery(null, "api_latency", JAN_FIRST, FEB_FIRST,
                List.of("module"), Map.of());
        MetricQueryResult tenantB = service.aggregate("tenant-b", tenantless);
        assertThat(tenantB.tenantId()).isEqualTo("tenant-b");
        assertThat(tenantB.totalPoints()).isEqualTo(1L);
        assertThat(tenantB.aggregates()).hasSize(1);
        assertThat(tenantB.aggregates().get(0).sum()).isEqualTo(999.0d);

        // 跨租户条件被拒绝
        assertThatThrownBy(() -> service.aggregate("tenant-b", new MetricQuery("tenant-a", "api_latency",
                JAN_FIRST, FEB_FIRST, List.of("module"), Map.of())))
                .isInstanceOfSatisfying(HarnessException.class, ex -> {
                    assertThat(ex.errorCode()).isEqualTo(ErrorCode.FORBIDDEN);
                    assertThat(ex.detail("field")).contains("tenantId");
                });

        // 租户范围与时间范围校验
        assertThatThrownBy(() -> service.aggregate(" ", new MetricQuery("tenant-a", "api_latency",
                JAN_FIRST, FEB_FIRST, List.of("module"), Map.of())))
                .isInstanceOfSatisfying(HarnessException.class, ex -> {
                    assertThat(ex.errorCode()).isEqualTo(ErrorCode.VALIDATION_ERROR);
                    assertThat(ex.detail("field")).contains("tenantId");
                });
        assertThatThrownBy(() -> service.aggregate("tenant-a", (MetricQuery) null))
                .isInstanceOfSatisfying(HarnessException.class, ex -> {
                    assertThat(ex.errorCode()).isEqualTo(ErrorCode.VALIDATION_ERROR);
                    assertThat(ex.detail("field")).contains("metricQuery");
                });
        assertThatThrownBy(() -> service.aggregate("tenant-a", new MetricQuery("tenant-a", " ",
                JAN_FIRST, FEB_FIRST, List.of(), Map.of())))
                .isInstanceOfSatisfying(HarnessException.class, ex -> {
                    assertThat(ex.errorCode()).isEqualTo(ErrorCode.VALIDATION_ERROR);
                    assertThat(ex.detail("field")).contains("metricName");
                });
        assertThatThrownBy(() -> service.aggregate("tenant-a", new MetricQuery("tenant-a", "api_latency",
                FEB_FIRST, JAN_FIRST, List.of(), Map.of())))
                .isInstanceOfSatisfying(HarnessException.class, ex -> {
                    assertThat(ex.errorCode()).isEqualTo(ErrorCode.VALIDATION_ERROR);
                    assertThat(ex.detail("field")).contains("from");
                });
        assertThatThrownBy(() -> service.aggregate("tenant-a", new MetricQuery("tenant-a", "api_latency",
                null, FEB_FIRST, List.of(), Map.of())))
                .isInstanceOfSatisfying(HarnessException.class, ex -> {
                    assertThat(ex.errorCode()).isEqualTo(ErrorCode.VALIDATION_ERROR);
                    assertThat(ex.detail("field")).contains("from");
                });
    }
}
