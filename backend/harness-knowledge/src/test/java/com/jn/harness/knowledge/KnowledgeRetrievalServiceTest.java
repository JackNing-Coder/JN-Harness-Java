package com.jn.harness.knowledge;

import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.error.HarnessException;
import com.jn.harness.knowledge.local.HashedTextEmbedder;
import com.jn.harness.knowledge.local.LocalGraphStore;
import com.jn.harness.knowledge.local.LocalMetricStore;
import com.jn.harness.knowledge.local.LocalVectorStore;
import com.jn.harness.knowledge.model.Classification;
import com.jn.harness.knowledge.model.GraphEdge;
import com.jn.harness.knowledge.model.GraphNode;
import com.jn.harness.knowledge.model.GraphPathQuery;
import com.jn.harness.knowledge.model.MetricPoint;
import com.jn.harness.knowledge.model.MetricQuery;
import com.jn.harness.knowledge.model.VectorRecord;
import com.jn.harness.knowledge.port.TextEmbedder;
import com.jn.harness.knowledge.retrieval.EvidenceReference;
import com.jn.harness.knowledge.retrieval.KnowledgeRetrievalService;
import com.jn.harness.knowledge.retrieval.RetrievalRequest;
import com.jn.harness.knowledge.retrieval.RetrievalResult;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 统一检索聚合测试：多源组合、跨租户不可见与低密级请求过滤。 */
class KnowledgeRetrievalServiceTest {

    private static final Instant JAN_FIRST = Instant.parse("2026-01-01T00:00:00Z");
    private static final Instant FEB_FIRST = Instant.parse("2026-02-01T00:00:00Z");

    @Test
    void combinedRetrieval_aggregatesVectorGraphAndMetricEvidences() {
        Fixture fixture = new Fixture();
        MetricQuery metricQuery = new MetricQuery("tenant-a", "login_success_rate", JAN_FIRST, FEB_FIRST,
                List.of("module"), Map.of());
        RetrievalRequest request = RetrievalRequest.of("tenant-a", "登录认证 安全基线")
                .withTopK(5)
                .withClassification(Classification.INTERNAL)
                .withGraphQuery(GraphPathQuery.of("tenant-a", "测评项", "登录认证", "政策条款", "安全基线")
                        .withLimit(5))
                .withMetricQuery(metricQuery);

        RetrievalResult result = fixture.service.retrieve(request);

        assertThat(result.tenantId()).isEqualTo("tenant-a");
        assertThat(result.query()).isEqualTo("登录认证 安全基线");
        assertThat(result.classification()).isEqualTo(Classification.INTERNAL);
        assertThat(result.hasEvidence()).isTrue();
        assertThat(result.evidences()).hasSize(result.vectorEvidences().size()
                + result.graphEvidences().size() + result.metricEvidences().size());

        // 向量证据：携带来源、片段、定位与相似度，且密级/租户过滤生效
        assertThat(result.vectorEvidences()).isNotEmpty();
        assertThat(result.vectorEvidences()).allSatisfy(evidence -> {
            assertThat(evidence.type()).isEqualTo(EvidenceReference.TYPE_VECTOR);
            assertThat(evidence.source()).isNotBlank();
            assertThat(evidence.snippet()).isNotBlank();
            assertThat(evidence.locator()).isNotBlank();
            assertThat(evidence.similarity()).isNotNull();
            assertThat(evidence.confidence()).isNull();
        });
        assertThat(result.vectorEvidences()).anyMatch(evidence ->
                "doc-a".equals(evidence.metadata().get("documentId"))
                        && "security.md".equals(evidence.source())
                        && evidence.snippet().contains("多因素校验")
                        && "chars[0,120)".equals(evidence.locator())
                        && evidence.similarity() > 0.5d);
        assertThat(result.vectorEvidences()).noneMatch(e -> "doc-secret".equals(e.metadata().get("documentId")));
        assertThat(result.vectorEvidences()).noneMatch(e -> "doc-cb".equals(e.metadata().get("documentId")));

        // 图谱证据：路径摘要、关系类型、定位与置信度，元数据含节点属性
        assertThat(result.graphEvidences()).hasSize(1);
        EvidenceReference graphEvidence = result.graphEvidences().get(0);
        assertThat(graphEvidence.type()).isEqualTo(EvidenceReference.TYPE_GRAPH);
        assertThat(graphEvidence.source()).isEqualTo("doc-a");
        assertThat(graphEvidence.snippet()).contains("测评项[登录认证]").contains("依据").contains("政策条款[安全基线]");
        assertThat(graphEvidence.locator()).contains("|依据|");
        assertThat(graphEvidence.similarity()).isNull();
        assertThat(graphEvidence.confidence()).isEqualTo(0.9d);
        assertThat(graphEvidence.metadata()).containsEntry("tenantId", "tenant-a")
                .containsEntry("relationTypes", List.of("依据"))
                .containsEntry("confidence", 0.9d);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> nodesMeta = (List<Map<String, Object>>) graphEvidence.metadata().get("nodes");
        assertThat(nodesMeta).hasSize(2);
        @SuppressWarnings("unchecked")
        Map<String, Object> firstNodeProps = (Map<String, Object>) nodesMeta.get(0).get("properties");
        assertThat(firstNodeProps).containsEntry("owner", "security-team");

        // 指标证据：时间范围聚合结果与分组信息
        assertThat(result.metricEvidences()).hasSize(2);
        assertThat(result.metricEvidences()).allSatisfy(evidence -> {
            assertThat(evidence.type()).isEqualTo(EvidenceReference.TYPE_METRIC);
            assertThat(evidence.source()).isEqualTo("metric:login_success_rate");
            assertThat(evidence.snippet()).contains("login_success_rate");
            assertThat(evidence.locator()).contains("[2026-01-01T00:00:00Z,2026-02-01T00:00:00Z)");
            assertThat(evidence.similarity()).isNull();
            assertThat(evidence.confidence()).isEqualTo(1.0d);
        });
        EvidenceReference payMetric = result.metricEvidences().stream()
                .filter(e -> e.snippet().contains("module=pay"))
                .findFirst().orElseThrow();
        assertThat(payMetric.snippet()).contains("sum=190").contains("avg=95").contains("count=2");
        assertThat(payMetric.metadata()).containsEntry("metricName", "login_success_rate")
                .containsEntry("sum", 190.0d)
                .containsEntry("avg", 95.0d)
                .containsEntry("count", 2L)
                .containsEntry("totalPoints", 3L);
        assertThat(result.metricEvidences()).anyMatch(e -> e.snippet().contains("module=order")
                && e.snippet().contains("sum=80") && e.snippet().contains("count=1"));

        // 聚合列表包含三种来源
        assertThat(result.evidences()).anyMatch(e -> e.type().equals(EvidenceReference.TYPE_VECTOR));
        assertThat(result.evidences()).anyMatch(e -> e.type().equals(EvidenceReference.TYPE_GRAPH));
        assertThat(result.evidences()).anyMatch(e -> e.type().equals(EvidenceReference.TYPE_METRIC));
    }

    @Test
    void crossTenantRequests_cannotSeeOtherTenantDataAndConflictingQueriesAreForbidden() {
        Fixture fixture = new Fixture();

        // 租户 B 只能看到自己的文档与图谱节点
        RetrievalResult tenantB = fixture.service.retrieve(
                RetrievalRequest.of("tenant-b", "登录认证").withClassification(Classification.INTERNAL));
        assertThat(tenantB.vectorEvidences()).isNotEmpty();
        assertThat(tenantB.vectorEvidences()).allSatisfy(evidence ->
                assertThat(evidence.metadata()).containsEntry("documentId", "doc-cb"));
        assertThat(tenantB.graphEvidences()).isNotEmpty();
        assertThat(tenantB.graphEvidences()).allSatisfy(evidence ->
                assertThat(evidence.metadata()).containsEntry("tenantId", "tenant-b"));
        assertThat(tenantB.graphEvidences()).anyMatch(e -> "doc-cb".equals(e.metadata().get("documentId")));

        // 租户 B 传入租户 A 的图谱路径条件被拒绝
        assertThatThrownBy(() -> fixture.service.retrieve(
                RetrievalRequest.of("tenant-b", "安全基线")
                        .withSources(false, true, false)
                        .withGraphQuery(GraphPathQuery.of("tenant-a", "测评项", "登录认证", "政策条款", "安全基线"))))
                .isInstanceOfSatisfying(HarnessException.class, ex -> {
                    assertThat(ex.errorCode()).isEqualTo(ErrorCode.FORBIDDEN);
                    assertThat(ex.detail("field")).contains("graphQuery.tenantId");
                });

        // 租户 B 传入租户 A 的指标条件被拒绝
        MetricQuery tenantAMetric = new MetricQuery("tenant-a", "login_success_rate", JAN_FIRST, FEB_FIRST,
                List.of("module"), Map.of());
        assertThatThrownBy(() -> fixture.service.retrieve(
                RetrievalRequest.of("tenant-b", "安全基线")
                        .withSources(false, false, true)
                        .withMetricQuery(tenantAMetric)))
                .isInstanceOfSatisfying(HarnessException.class, ex -> {
                    assertThat(ex.errorCode()).isEqualTo(ErrorCode.FORBIDDEN);
                    assertThat(ex.detail("field")).contains("metricQuery.tenantId");
                });

        // 租户 B 自身指标聚合只看到自己的数据
        RetrievalResult tenantBMetric = fixture.service.retrieve(
                RetrievalRequest.of("tenant-b", "安全基线")
                        .withSources(false, false, true)
                        .withMetricQuery(tenantAMetric.withTenantId("tenant-b")));
        assertThat(tenantBMetric.metricEvidences()).hasSize(1);
        assertThat(tenantBMetric.metricEvidences().get(0).snippet()).contains("sum=999");
        assertThat(tenantBMetric.metricEvidences().get(0).metadata()).containsEntry("sum", 999.0d);

        // 无数据租户所有来源均召回为空
        RetrievalResult tenantC = fixture.service.retrieve(
                RetrievalRequest.of("tenant-c", "登录认证 安全基线")
                        .withGraphQuery(GraphPathQuery.of("tenant-c", "测评项", "登录认证", "政策条款", "安全基线"))
                        .withMetricQuery(tenantAMetric.withTenantId("tenant-c")));
        assertThat(tenantC.vectorEvidences()).isEmpty();
        assertThat(tenantC.graphEvidences()).isEmpty();
        assertThat(tenantC.metricEvidences()).isEmpty();
        assertThat(tenantC.evidences()).isEmpty();
        assertThat(tenantC.hasEvidence()).isFalse();
    }

    @Test
    void lowClassificationRequests_filterOutHigherClassificationAssets() {
        Fixture fixture = new Fixture();

        // PUBLIC 请求只能看到 PUBLIC 文档，图谱中 INTERNAL 节点与路径不可见
        RetrievalRequest publicRequest = RetrievalRequest.of("tenant-a", "登录认证 安全基线")
                .withClassification(Classification.PUBLIC)
                .withGraphQuery(GraphPathQuery.of("tenant-a", "测评项", "登录认证", "政策条款", "安全基线")
                        .withMaxClassification(Classification.CONFIDENTIAL));
        RetrievalResult publicResult = fixture.service.retrieve(publicRequest);
        assertThat(publicResult.vectorEvidences()).isNotEmpty();
        assertThat(publicResult.vectorEvidences()).allSatisfy(evidence ->
                assertThat(evidence.metadata()).containsEntry("classification", "PUBLIC"));
        assertThat(publicResult.vectorEvidences()).anyMatch(e -> "doc-public".equals(e.metadata().get("documentId")));
        assertThat(publicResult.graphEvidences()).isEmpty();

        // INTERNAL 请求默认看不到 CONFIDENTIAL 文档与机密图谱路径
        RetrievalResult internalDefault = fixture.service.retrieve(
                RetrievalRequest.of("tenant-a", "登录认证 安全基线"));
        assertThat(internalDefault.vectorEvidences()).noneMatch(e ->
                "doc-secret".equals(e.metadata().get("documentId")));
        assertThat(internalDefault.vectorEvidences()).anyMatch(e ->
                "doc-a".equals(e.metadata().get("documentId")));
        RetrievalResult internalToSecret = fixture.service.retrieve(
                RetrievalRequest.of("tenant-a", "登录认证 安全基线")
                        .withSources(false, true, false)
                        .withGraphQuery(GraphPathQuery.of("tenant-a", "测评项", "登录认证", "政策条款", "机密条款")));
        assertThat(internalToSecret.graphEvidences()).isEmpty();

        // 提高密级上限后可见 CONFIDENTIAL 文档与机密路径
        RetrievalRequest confidentialRequest = RetrievalRequest.of("tenant-a", "登录认证 安全基线")
                .withClassification(Classification.CONFIDENTIAL)
                .withGraphQuery(GraphPathQuery.of("tenant-a", "测评项", "登录认证", "政策条款", "机密条款")
                        .withMaxClassification(Classification.CONFIDENTIAL));
        RetrievalResult confidentialResult = fixture.service.retrieve(confidentialRequest);
        assertThat(confidentialResult.vectorEvidences()).anyMatch(e ->
                "doc-secret".equals(e.metadata().get("documentId")));
        assertThat(confidentialResult.graphEvidences()).hasSize(1);
        assertThat(confidentialResult.graphEvidences().get(0).confidence()).isEqualTo(0.8d);
        assertThat(confidentialResult.graphEvidences().get(0).metadata())
                .containsEntry("relationTypes", List.of("参考"));

        // 未指定路径条件时按关键字召回图谱节点，节点属性随证据返回
        RetrievalResult nodeSearch = fixture.service.retrieve(
                RetrievalRequest.of("tenant-a", "登录").withSources(false, true, false)
                        .withClassification(Classification.INTERNAL));
        assertThat(nodeSearch.graphEvidences()).hasSize(2);
        assertThat(nodeSearch.graphEvidences()).allSatisfy(evidence -> {
            assertThat(evidence.type()).isEqualTo(EvidenceReference.TYPE_GRAPH);
            assertThat(evidence.locator()).startsWith("node:");
            assertThat(evidence.snippet()).contains("登录");
            assertThat(evidence.confidence()).isEqualTo(1.0d);
        });
        EvidenceReference loginNode = nodeSearch.graphEvidences().stream()
                .filter(e -> e.snippet().contains("登录认证"))
                .findFirst().orElseThrow();
        assertThat(loginNode.metadata()).containsEntry("entityType", "测评项")
                .containsEntry("name", "登录认证")
                .containsEntry("classification", "INTERNAL");
        @SuppressWarnings("unchecked")
        Map<String, Object> nodeProperties = (Map<String, Object>) loginNode.metadata().get("properties");
        assertThat(nodeProperties).containsEntry("owner", "security-team");

        RetrievalResult publicNodes = fixture.service.retrieve(
                RetrievalRequest.of("tenant-a", "登录").withSources(false, true, false)
                        .withClassification(Classification.PUBLIC));
        assertThat(publicNodes.graphEvidences()).isEmpty();
    }

    @Test
    void invalidRequests_areRejectedWithValidationErrors() {
        Fixture fixture = new Fixture();

        assertThatThrownBy(() -> fixture.service.retrieve(null))
                .isInstanceOfSatisfying(HarnessException.class, ex ->
                        assertThat(ex.errorCode()).isEqualTo(ErrorCode.VALIDATION_ERROR));
        assertThatThrownBy(() -> fixture.service.retrieve(RetrievalRequest.of(" ", "登录")))
                .isInstanceOfSatisfying(HarnessException.class, ex -> {
                    assertThat(ex.errorCode()).isEqualTo(ErrorCode.VALIDATION_ERROR);
                    assertThat(ex.detail("field")).contains("tenantId");
                });
        assertThatThrownBy(() -> fixture.service.retrieve(RetrievalRequest.of("tenant-a", " ")))
                .isInstanceOfSatisfying(HarnessException.class, ex -> {
                    assertThat(ex.errorCode()).isEqualTo(ErrorCode.VALIDATION_ERROR);
                    assertThat(ex.detail("field")).contains("query");
                });
        assertThatThrownBy(() -> fixture.service.retrieve(
                RetrievalRequest.of("tenant-a", "登录").withSources(false, false, true)))
                .isInstanceOfSatisfying(HarnessException.class, ex -> {
                    assertThat(ex.errorCode()).isEqualTo(ErrorCode.VALIDATION_ERROR);
                    assertThat(ex.detail("field")).contains("metricQuery");
                });
    }

    /** 公共测试夹具：在 local 端口上预置两租户的向量、图谱与指标数据。 */
    private static final class Fixture {

        private final LocalVectorStore vectorStore = new LocalVectorStore();
        private final LocalGraphStore graphStore = new LocalGraphStore();
        private final LocalMetricStore metricStore = new LocalMetricStore();
        private final KnowledgeRetrievalService service;

        private Fixture() {
            TextEmbedder embedder = new HashedTextEmbedder();
            service = new KnowledgeRetrievalService(vectorStore, graphStore, metricStore, embedder);

            vectorStore.upsert(List.of(
                    new VectorRecord("tenant-a:doc-a:chunk-0", "tenant-a", "doc-a", "chunk-0", "security.md",
                            "安全基线要求所有登录认证启用多因素校验", "chars[0,120)",
                            Classification.INTERNAL, embedder.embed("安全基线 登录认证 多因素校验"),
                            Map.of("author", "sec-team")),
                    new VectorRecord("tenant-a:doc-b:chunk-0", "tenant-a", "doc-b", "chunk-0", "faq.md",
                            "登录认证常见问题说明", "chars[0,80)", Classification.INTERNAL,
                            embedder.embed("登录认证 常见问题"), Map.of()),
                    new VectorRecord("tenant-a:doc-secret:chunk-0", "tenant-a", "doc-secret", "chunk-0",
                            "secret.md", "机密登录认证绕过分析", "chars[0,60)", Classification.CONFIDENTIAL,
                            embedder.embed("安全基线 登录认证 多因素校验"), Map.of()),
                    new VectorRecord("tenant-a:doc-public:chunk-0", "tenant-a", "doc-public", "chunk-0",
                            "public.md", "公开登录认证使用指南", "chars[0,50)", Classification.PUBLIC,
                            embedder.embed("登录认证 使用指南 公开"), Map.of()),
                    new VectorRecord("tenant-b:doc-cb:chunk-0", "tenant-b", "doc-cb", "chunk-0", "b.md",
                            "租户B安全基线登录认证", "chars[0,60)", Classification.INTERNAL,
                            embedder.embed("安全基线 登录认证 多因素校验"), Map.of())));

            GraphNode login = GraphNode.of("tenant-a", "doc-a", "测评项", "登录认证", Classification.INTERNAL,
                    Map.of("owner", "security-team"));
            GraphNode baseline = GraphNode.of("tenant-a", "doc-a", "政策条款", "安全基线", Classification.INTERNAL,
                    Map.of("clause", "4.2"));
            GraphNode unifiedLogin = GraphNode.of("tenant-a", "doc-b", "业务对象", "统一登录",
                    Classification.INTERNAL, Map.of());
            GraphNode secret = GraphNode.of("tenant-a", "doc-secret", "政策条款", "机密条款",
                    Classification.CONFIDENTIAL, Map.of("clause", "9.9"));
            GraphNode tenantBLogin = GraphNode.of("tenant-b", "doc-cb", "测评项", "登录认证",
                    Classification.INTERNAL, Map.of("owner", "tenant-b-team"));
            graphStore.upsertNodes(List.of(login, baseline, unifiedLogin, secret, tenantBLogin));
            graphStore.upsertEdges(List.of(
                    GraphEdge.of("tenant-a", "doc-a", login, "依据", baseline, Classification.INTERNAL,
                            Map.of("weight", 0.9d)),
                    GraphEdge.of("tenant-a", "doc-b", unifiedLogin, "遵循", baseline, Classification.INTERNAL,
                            Map.of("weight", 0.8d)),
                    GraphEdge.of("tenant-a", "doc-secret", login, "参考", secret, Classification.CONFIDENTIAL,
                            Map.of("weight", 0.8d))));

            Instant jan10 = Instant.parse("2026-01-10T00:00:00Z");
            Instant jan11 = Instant.parse("2026-01-11T00:00:00Z");
            Instant jan12 = Instant.parse("2026-01-12T00:00:00Z");
            metricStore.write(List.of(
                    new MetricPoint("tenant-a", "login_success_rate", jan10, Map.of("module", "pay"), 100d),
                    new MetricPoint("tenant-a", "login_success_rate", jan11, Map.of("module", "pay"), 90d),
                    new MetricPoint("tenant-a", "login_success_rate", jan12, Map.of("module", "order"), 80d),
                    new MetricPoint("tenant-b", "login_success_rate", jan10, Map.of("module", "pay"), 999d)));
        }
    }
}
