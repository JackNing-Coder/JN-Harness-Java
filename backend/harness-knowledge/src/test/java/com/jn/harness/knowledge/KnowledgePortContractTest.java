package com.jn.harness.knowledge;

import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.error.HarnessException;
import com.jn.harness.knowledge.local.HashedTextEmbedder;
import com.jn.harness.knowledge.local.LocalDocumentStore;
import com.jn.harness.knowledge.local.LocalGraphStore;
import com.jn.harness.knowledge.local.LocalMetricStore;
import com.jn.harness.knowledge.local.LocalVectorStore;
import com.jn.harness.knowledge.model.Classification;
import com.jn.harness.knowledge.model.GraphEdge;
import com.jn.harness.knowledge.model.GraphNode;
import com.jn.harness.knowledge.model.GraphPath;
import com.jn.harness.knowledge.model.GraphPathQuery;
import com.jn.harness.knowledge.model.MetricAggregate;
import com.jn.harness.knowledge.model.MetricPoint;
import com.jn.harness.knowledge.model.MetricQuery;
import com.jn.harness.knowledge.model.MetricQueryResult;
import com.jn.harness.knowledge.model.StoredDocument;
import com.jn.harness.knowledge.model.VectorHit;
import com.jn.harness.knowledge.model.VectorRecord;
import com.jn.harness.knowledge.model.VectorSearchRequest;
import com.jn.harness.knowledge.port.DocumentStorePort;
import com.jn.harness.knowledge.port.TextEmbedder;
import com.jn.harness.knowledge.port.VectorStorePort;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 知识中枢端口契约测试：在 local 适配器上验证向量、图谱、指标与对象存储契约。 */
class KnowledgePortContractTest {

    private static final Instant JAN_FIRST = Instant.parse("2026-01-01T00:00:00Z");
    private static final Instant FEB_FIRST = Instant.parse("2026-02-01T00:00:00Z");

    @Test
    void vectorStoreContract_tenantIsolationClassificationFilterAndUpsert() {
        TextEmbedder embedder = new HashedTextEmbedder();
        double[] policyVector = embedder.embed("安全基线 政策条款 登录认证");
        assertThat(policyVector).hasSize(HashedTextEmbedder.DIMENSIONS);
        double norm = 0d;
        for (double v : policyVector) {
            norm += v * v;
        }
        assertThat(Math.sqrt(norm)).isCloseTo(1.0d, org.assertj.core.data.Offset.offset(1e-6));
        assertThat(embedder.embed("安全基线 政策条款 登录认证")).isEqualTo(policyVector);

        VectorStorePort store = new LocalVectorStore();
        store.upsert(List.of(
                record("tenant-a", "doc-a", "chunk-0", Classification.INTERNAL, policyVector, "安全基线要求所有登录认证启用多因素校验"),
                record("tenant-a", "doc-a", "chunk-1", Classification.INTERNAL,
                        embedder.embed("审计日志留存要求"), "审计日志需留存不少于六个月"),
                record("tenant-a", "doc-b", "chunk-0", Classification.CONFIDENTIAL, policyVector, "机密级安全基线补充条款"),
                record("tenant-b", "doc-c", "chunk-0", Classification.PUBLIC, policyVector, "租户B私有文档片段")));
        // 相同记录标识再次写入应覆盖而非产生重复索引
        store.upsert(List.of(record("tenant-a", "doc-a", "chunk-0", Classification.INTERNAL, policyVector,
                "安全基线要求所有登录认证启用多因素校验（修订）")));
        assertThat(((LocalVectorStore) store).size()).isEqualTo(4);
        assertThat(store.findByDocument("tenant-a", "doc-a")).hasSize(2);

        List<VectorHit> internalHits = store.search(new VectorSearchRequest(
                "tenant-a", policyVector, 5, 0.0d, Classification.INTERNAL));
        assertThat(internalHits).isNotEmpty();
        assertThat(internalHits.get(0).similarity()).isGreaterThan(0.9d);
        assertThat(internalHits.get(0).record().documentId()).isEqualTo("doc-a");
        assertThat(internalHits).allSatisfy(hit -> {
            assertThat(hit.record().tenantId()).isEqualTo("tenant-a");
            assertThat(hit.record().classification().level()).isLessThanOrEqualTo(Classification.INTERNAL.level());
            assertThat(hit.record().source()).isNotBlank();
            assertThat(hit.record().locator()).isNotBlank();
        });
        assertThat(internalHits).noneMatch(hit -> hit.record().documentId().equals("doc-b"));
        assertThat(internalHits).noneMatch(hit -> hit.record().documentId().equals("doc-c"));

        // 低密级请求不可见 INTERNAL/CONFIDENTIAL 文档
        List<VectorHit> publicHits = store.search(new VectorSearchRequest(
                "tenant-a", policyVector, 5, 0.0d, Classification.PUBLIC));
        assertThat(publicHits).isEmpty();
        // 提高密级上限后可见 CONFIDENTIAL 文档
        List<VectorHit> confidentialHits = store.search(new VectorSearchRequest(
                "tenant-a", policyVector, 5, 0.0d, Classification.CONFIDENTIAL));
        assertThat(confidentialHits).anyMatch(hit -> hit.record().documentId().equals("doc-b"));
        // 跨租户隔离
        List<VectorHit> tenantBHits = store.search(new VectorSearchRequest(
                "tenant-b", policyVector, 5, 0.0d, Classification.SECRET));
        assertThat(tenantBHits).hasSize(1);
        assertThat(tenantBHits.get(0).record().documentId()).isEqualTo("doc-c");

        assertThat(store.deleteByDocument("tenant-a", "doc-a")).isTrue();
        assertThat(store.findByDocument("tenant-a", "doc-a")).isEmpty();
        assertThat(store.findByDocument("tenant-a", "doc-b")).hasSize(1);
        assertThat(store.deleteByDocument("tenant-a", "doc-a")).isFalse();
    }

    @Test
    void graphStoreContract_pathQueryNodePropertiesTenantAndClassificationProtection() {
        LocalGraphStore store = new LocalGraphStore();
        GraphNode item = GraphNode.of("tenant-a", "doc-a", "测评项", "登录认证", Classification.INTERNAL,
                Map.of("owner", "security-team"));
        GraphNode policy = GraphNode.of("tenant-a", "doc-a", "政策条款", "安全基线", Classification.INTERNAL,
                Map.of("clause", "4.2"));
        GraphNode business = GraphNode.of("tenant-a", "doc-a", "业务对象", "统一登录", Classification.INTERNAL,
                Map.of("system", "sso"));
        GraphNode secret = GraphNode.of("tenant-a", "doc-secret", "政策条款", "机密条款", Classification.CONFIDENTIAL,
                Map.of("clause", "9.9"));
        store.upsertNodes(List.of(item, policy, business, secret));
        store.upsertEdges(List.of(
                GraphEdge.of("tenant-a", "doc-a", item, "依据", policy, Classification.INTERNAL, Map.of("weight", 0.9)),
                GraphEdge.of("tenant-a", "doc-a", item, "关联", business, Classification.INTERNAL, Map.of("weight", 0.8)),
                GraphEdge.of("tenant-a", "doc-a", business, "遵循", policy, Classification.INTERNAL, Map.of("weight", 0.9)),
                GraphEdge.of("tenant-a", "doc-secret", item, "参考", secret, Classification.CONFIDENTIAL, Map.of())));

        List<GraphNode> matches = store.searchNodes("tenant-a", "登录", null, Classification.INTERNAL, 10);
        assertThat(matches).extracting(GraphNode::name).containsExactlyInAnyOrder("登录认证", "统一登录");

        List<GraphPath> paths = store.findPaths(GraphPathQuery.of("tenant-a", "测评项", "登录认证",
                "政策条款", "安全基线"));
        assertThat(paths).hasSize(2);
        GraphPath first = paths.get(0);
        assertThat(first.confidence()).isEqualTo(0.9d);
        assertThat(first.edges()).hasSize(1);
        assertThat(first.edges().get(0).type()).isEqualTo("依据");
        assertThat(first.nodes().get(0).properties()).containsEntry("owner", "security-team");
        assertThat(first.nodes().get(1).properties()).containsEntry("clause", "4.2");
        assertThat(first.describe()).contains("测评项[登录认证]").contains("-[依据]->").contains("政策条款[安全基线]");
        GraphPath second = paths.get(1);
        assertThat(second.edges()).hasSize(2);
        assertThat(second.confidence()).isCloseTo(0.72d, org.assertj.core.data.Offset.offset(1e-9));

        List<GraphPath> onlyEvidence = store.findPaths(GraphPathQuery.of("tenant-a", "测评项", "登录认证",
                "政策条款", "安全基线").withRelationType("依据"));
        assertThat(onlyEvidence).hasSize(1);
        assertThat(onlyEvidence.get(0).edges().get(0).type()).isEqualTo("依据");

        // 密级与租户保护
        assertThat(store.findPaths(GraphPathQuery.of("tenant-a", "测评项", "登录认证",
                "政策条款", "安全基线").withMaxClassification(Classification.PUBLIC))).isEmpty();
        assertThat(store.findPaths(GraphPathQuery.of("tenant-b", "测评项", "登录认证",
                "政策条款", "安全基线").withMaxClassification(Classification.SECRET))).isEmpty();

        // 高密级条款仅在高密级上限下可见
        List<GraphPath> secretPaths = store.findPaths(GraphPathQuery.of("tenant-a", "测评项", "登录认证",
                "政策条款", "机密条款").withMaxClassification(Classification.CONFIDENTIAL));
        assertThat(secretPaths).hasSize(1);
        assertThat(secretPaths.get(0).edges().get(0).type()).isEqualTo("参考");

        assertThat(store.deleteByDocument("tenant-a", "doc-a")).isTrue();
        assertThat(store.findPaths(GraphPathQuery.of("tenant-a", "测评项", "登录认证",
                "政策条款", "安全基线"))).isEmpty();
        // 共享节点被删除后，指向该节点的其他文档关系边一并清理，避免悬挂边
        assertThat(store.findPaths(GraphPathQuery.of("tenant-a", "测评项", "登录认证",
                "政策条款", "机密条款").withMaxClassification(Classification.CONFIDENTIAL))).isEmpty();
    }

    @Test
    void metricStoreContract_aggregateByTimeRangeAndDimensionsWithTenantProtection() {
        LocalMetricStore store = new LocalMetricStore();
        store.write(List.of(
                new MetricPoint("tenant-a", "defect_count", Instant.parse("2026-01-05T08:00:00Z"),
                        Map.of("module", "pay", "severity", "high"), 2),
                new MetricPoint("tenant-a", "defect_count", Instant.parse("2026-01-20T08:00:00Z"),
                        Map.of("module", "pay", "severity", "low"), 3),
                new MetricPoint("tenant-a", "defect_count", Instant.parse("2026-02-02T08:00:00Z"),
                        Map.of("module", "order", "severity", "high"), 1),
                new MetricPoint("tenant-a", "defect_count", Instant.parse("2025-12-31T23:59:59Z"),
                        Map.of("module", "pay", "severity", "high"), 50),
                new MetricPoint("tenant-b", "defect_count", Instant.parse("2026-01-05T08:00:00Z"),
                        Map.of("module", "pay", "severity", "high"), 99)));

        MetricQueryResult byModule = store.aggregate(new MetricQuery("tenant-a", "defect_count",
                JAN_FIRST, FEB_FIRST, List.of("module"), Map.of()));
        assertThat(byModule.totalPoints()).isEqualTo(2);
        assertThat(byModule.groupBy()).containsExactly("module");
        assertThat(byModule.from()).isEqualTo(JAN_FIRST);
        assertThat(byModule.to()).isEqualTo(FEB_FIRST);
        assertThat(byModule.aggregates()).hasSize(1);
        MetricAggregate pay = byModule.aggregates().get(0);
        assertThat(pay.groupKey()).containsEntry("module", "pay");
        assertThat(pay.sum()).isEqualTo(5.0d);
        assertThat(pay.avg()).isEqualTo(2.5d);
        assertThat(pay.count()).isEqualTo(2);

        MetricQueryResult byModuleAndSeverity = store.aggregate(new MetricQuery("tenant-a", "defect_count",
                JAN_FIRST, FEB_FIRST, List.of("module", "severity"), Map.of()));
        assertThat(byModuleAndSeverity.aggregates()).hasSize(2);
        assertThat(byModuleAndSeverity.aggregates()).anySatisfy(agg -> {
            assertThat(agg.groupKey()).containsEntry("module", "pay").containsEntry("severity", "high");
            assertThat(agg.sum()).isEqualTo(2.0d);
        });
        assertThat(byModuleAndSeverity.aggregates()).anySatisfy(agg -> {
            assertThat(agg.groupKey()).containsEntry("module", "pay").containsEntry("severity", "low");
            assertThat(agg.sum()).isEqualTo(3.0d);
        });

        MetricQueryResult filtered = store.aggregate(new MetricQuery("tenant-a", "defect_count",
                JAN_FIRST, FEB_FIRST, List.of("severity"), Map.of("severity", "high")));
        assertThat(filtered.totalPoints()).isEqualTo(1);
        assertThat(filtered.aggregates().get(0).sum()).isEqualTo(2.0d);
        assertThat(filtered.filters()).containsEntry("severity", "high");

        MetricQueryResult tenantB = store.aggregate(new MetricQuery("tenant-b", "defect_count",
                JAN_FIRST, FEB_FIRST, List.of("module"), Map.of()));
        assertThat(tenantB.totalPoints()).isEqualTo(1);
        assertThat(tenantB.aggregates().get(0).sum()).isEqualTo(99.0d);

        assertThatThrownBy(() -> store.aggregate(new MetricQuery(null, "defect_count",
                JAN_FIRST, FEB_FIRST, List.of(), Map.of())))
                .isInstanceOf(HarnessException.class)
                .satisfies(ex -> {
                    HarnessException harness = (HarnessException) ex;
                    assertThat(harness.errorCode()).isEqualTo(ErrorCode.VALIDATION_ERROR);
                    assertThat(harness.details()).containsEntry("field", "tenantId");
                });
        assertThatThrownBy(() -> store.aggregate(new MetricQuery("tenant-a", "defect_count",
                FEB_FIRST, JAN_FIRST, List.of(), Map.of())))
                .isInstanceOf(HarnessException.class)
                .satisfies(ex -> assertThat(((HarnessException) ex).errorCode()).isEqualTo(ErrorCode.VALIDATION_ERROR));
    }

    @Test
    void documentStoreContract_tenantScopedLocalFileStorage(@TempDir Path baseDir) {
        DocumentStorePort store = new LocalDocumentStore(baseDir);
        byte[] content = "安全基线原文内容".getBytes(StandardCharsets.UTF_8);
        StoredDocument stored = store.put("tenant-a", "documents/doc-1/source.md", content, "text/markdown");
        assertThat(stored.bucket()).isEqualTo(LocalDocumentStore.DEFAULT_BUCKET);
        assertThat(stored.key()).isEqualTo("documents/doc-1/source.md");
        assertThat(stored.location()).contains("tenant-a/documents/doc-1/source.md");
        assertThat(stored.contentType()).isEqualTo("text/markdown");
        assertThat(stored.sizeBytes()).isEqualTo(content.length);
        assertThat(store.exists("tenant-a", stored.key())).isTrue();
        assertThat(store.get("tenant-a", stored.key())).isPresent();
        assertThat(store.get("tenant-a", stored.key()).orElseThrow()).isEqualTo(content);
        assertThat(store.list("tenant-a", "documents/")).containsExactly("documents/doc-1/source.md");
        assertThat(store.list("tenant-b", "documents/")).isEmpty();

        // 不同租户相同键相互隔离
        byte[] other = "租户B文档".getBytes(StandardCharsets.UTF_8);
        store.put("tenant-b", stored.key(), other, "text/markdown");
        assertThat(store.get("tenant-b", stored.key()).orElseThrow()).isEqualTo(other);
        assertThat(store.delete("tenant-a", stored.key())).isTrue();
        assertThat(store.exists("tenant-a", stored.key())).isFalse();
        assertThat(store.exists("tenant-b", stored.key())).isTrue();

        assertThatThrownBy(() -> store.put("tenant-a", "../escape.md", content, "text/plain"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> store.put("../tenant", "ok.md", content, "text/plain"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private static VectorRecord record(String tenantId, String documentId, String chunkId,
                                       Classification classification, double[] vector, String snippet) {
        return new VectorRecord(tenantId + ":" + documentId + ":" + chunkId, tenantId, documentId, chunkId,
                documentId + ".md", snippet, "chunk-" + chunkId.substring(chunkId.indexOf('-') + 1) + ":offset",
                classification, vector, Map.of("documentId", documentId));
    }
}
