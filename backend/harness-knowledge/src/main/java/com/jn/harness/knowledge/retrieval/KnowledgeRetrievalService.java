package com.jn.harness.knowledge.retrieval;

import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.error.HarnessException;
import com.jn.harness.knowledge.model.Classification;
import com.jn.harness.knowledge.model.GraphNode;
import com.jn.harness.knowledge.model.GraphPath;
import com.jn.harness.knowledge.model.GraphPathQuery;
import com.jn.harness.knowledge.model.MetricAggregate;
import com.jn.harness.knowledge.model.MetricQuery;
import com.jn.harness.knowledge.model.MetricQueryResult;
import com.jn.harness.knowledge.model.VectorHit;
import com.jn.harness.knowledge.model.VectorSearchRequest;
import com.jn.harness.knowledge.port.GraphStorePort;
import com.jn.harness.knowledge.port.MetricStorePort;
import com.jn.harness.knowledge.port.TextEmbedder;
import com.jn.harness.knowledge.port.VectorStorePort;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;

/**
 * 统一检索聚合服务：组合向量、图谱与指标召回，所有来源在召回前均施加租户隔离与密级过滤，
 * 跨租户的图谱/指标条件会被直接拒绝，低密级请求不可见高密级文档与图谱实体。
 */
public class KnowledgeRetrievalService {

    private final VectorStorePort vectorStore;
    private final GraphStorePort graphStore;
    private final MetricStorePort metricStore;
    private final TextEmbedder embedder;

    public KnowledgeRetrievalService(VectorStorePort vectorStore, GraphStorePort graphStore,
                                     MetricStorePort metricStore, TextEmbedder embedder) {
        if (vectorStore == null || graphStore == null || metricStore == null || embedder == null) {
            throw new IllegalArgumentException("统一检索服务依赖端口不能为空");
        }
        this.vectorStore = vectorStore;
        this.graphStore = graphStore;
        this.metricStore = metricStore;
        this.embedder = embedder;
    }

    public RetrievalResult retrieve(RetrievalRequest request) {
        if (request == null) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "检索请求不能为空");
        }
        if (request.tenantId() == null || request.tenantId().isBlank()) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "检索请求缺少租户标识",
                    Map.<String, Object>of("field", "tenantId"));
        }
        String tenantId = request.tenantId().trim();
        Classification maxClassification = request.classification() == null
                ? Classification.INTERNAL : request.classification();
        boolean queryRequired = request.includeVector()
                || (request.includeGraph() && request.graphQuery() == null);
        if (queryRequired && (request.query() == null || request.query().isBlank())) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "检索请求缺少查询内容",
                    Map.<String, Object>of("field", "query"));
        }

        List<EvidenceReference> vectorEvidences = request.includeVector()
                ? retrieveVector(tenantId, request, maxClassification) : List.of();
        List<EvidenceReference> graphEvidences = request.includeGraph()
                ? retrieveGraph(tenantId, request, maxClassification) : List.of();
        List<EvidenceReference> metricEvidences = request.includeMetric()
                ? retrieveMetric(tenantId, request) : List.of();

        List<EvidenceReference> combined = new ArrayList<>(vectorEvidences.size()
                + graphEvidences.size() + metricEvidences.size());
        combined.addAll(vectorEvidences);
        combined.addAll(graphEvidences);
        combined.addAll(metricEvidences);
        return new RetrievalResult(tenantId, request.query(), maxClassification, combined,
                vectorEvidences, graphEvidences, metricEvidences);
    }

    private List<EvidenceReference> retrieveVector(String tenantId, RetrievalRequest request,
                                                   Classification maxClassification) {
        double[] queryVector = embedder.embed(request.query());
        List<VectorHit> hits = vectorStore.search(new VectorSearchRequest(tenantId, queryVector,
                request.topK(), request.minSimilarity(), maxClassification));
        List<EvidenceReference> evidences = new ArrayList<>(hits.size());
        for (VectorHit hit : hits) {
            evidences.add(EvidenceReference.vector(hit.record(), hit.similarity()));
        }
        evidences.sort(Comparator.comparing((EvidenceReference e) ->
                        e.similarity() == null ? 0d : e.similarity()).reversed()
                .thenComparing(EvidenceReference::evidenceId));
        return List.copyOf(evidences);
    }

    private List<EvidenceReference> retrieveGraph(String tenantId, RetrievalRequest request,
                                                  Classification maxClassification) {
        GraphPathQuery graphQuery = request.graphQuery();
        if (graphQuery != null) {
            if (graphQuery.tenantId() != null && !graphQuery.tenantId().isBlank()
                    && !tenantId.equals(graphQuery.tenantId().trim())) {
                throw new HarnessException(ErrorCode.FORBIDDEN, "跨租户图谱查询被拒绝",
                        Map.<String, Object>of("field", "graphQuery.tenantId",
                                "tenantId", tenantId, "requestTenant", graphQuery.tenantId()));
            }
            Classification effectiveMax = stricter(maxClassification, graphQuery.maxClassification());
            GraphPathQuery safeQuery = new GraphPathQuery(tenantId, graphQuery.fromType(),
                    graphQuery.fromName(), graphQuery.toType(), graphQuery.toName(),
                    graphQuery.relationType(), graphQuery.maxDepth(), effectiveMax, graphQuery.limit());
            List<GraphPath> paths = graphStore.findPaths(safeQuery);
            List<EvidenceReference> evidences = new ArrayList<>(paths.size());
            for (GraphPath path : paths) {
                evidences.add(EvidenceReference.graphPath(path, tenantId));
            }
            evidences.sort(Comparator.comparing((EvidenceReference e) ->
                            e.confidence() == null ? 0d : e.confidence()).reversed()
                    .thenComparing(EvidenceReference::evidenceId));
            return List.copyOf(evidences);
        }
        List<GraphNode> nodes = graphStore.searchNodes(tenantId, request.query(), null,
                maxClassification, request.topK());
        List<EvidenceReference> evidences = new ArrayList<>(nodes.size());
        for (GraphNode node : nodes) {
            evidences.add(EvidenceReference.graphNode(node));
        }
        return List.copyOf(evidences);
    }

    private List<EvidenceReference> retrieveMetric(String tenantId, RetrievalRequest request) {
        MetricQuery metricQuery = request.metricQuery();
        if (metricQuery == null) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "指标检索缺少查询条件",
                    Map.<String, Object>of("field", "metricQuery"));
        }
        if (metricQuery.tenantId() != null && !metricQuery.tenantId().isBlank()
                && !tenantId.equals(metricQuery.tenantId().trim())) {
            throw new HarnessException(ErrorCode.FORBIDDEN, "跨租户指标查询被拒绝",
                    Map.<String, Object>of("field", "metricQuery.tenantId",
                            "tenantId", tenantId, "requestTenant", metricQuery.tenantId()));
        }
        MetricQuery safeQuery = metricQuery.withTenantId(tenantId);
        MetricQueryResult result = metricStore.aggregate(safeQuery);
        List<EvidenceReference> evidences = new ArrayList<>(result.aggregates().size());
        for (MetricAggregate aggregate : result.aggregates()) {
            evidences.add(EvidenceReference.metric(result, aggregate));
        }
        return List.copyOf(evidences);
    }

    private static Classification stricter(Classification requesterMax, Classification queryMax) {
        Classification effectiveQueryMax = queryMax == null ? Classification.INTERNAL : queryMax;
        return effectiveQueryMax.level() <= requesterMax.level() ? effectiveQueryMax : requesterMax;
    }
}
