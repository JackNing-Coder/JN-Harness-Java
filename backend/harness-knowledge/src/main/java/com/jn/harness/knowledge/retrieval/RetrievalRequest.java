package com.jn.harness.knowledge.retrieval;

import com.jn.harness.knowledge.model.Classification;
import com.jn.harness.knowledge.model.GraphPathQuery;
import com.jn.harness.knowledge.model.MetricQuery;

/**
 * 统一检索请求：限定租户与密级上限，按需组合向量、图谱（路径或关键字节点）与指标聚合召回。
 * 默认仅开启向量与图谱关键字检索；指定图谱路径查询或指标查询后相应来源一起参与聚合。
 */
public record RetrievalRequest(
        String tenantId,
        String query,
        Classification classification,
        int topK,
        double minSimilarity,
        boolean includeVector,
        boolean includeGraph,
        boolean includeMetric,
        GraphPathQuery graphQuery,
        MetricQuery metricQuery) {

    public static final int DEFAULT_TOP_K = 5;

    public RetrievalRequest {
        classification = classification == null ? Classification.INTERNAL : classification;
        topK = topK <= 0 ? DEFAULT_TOP_K : topK;
    }

    public static RetrievalRequest of(String tenantId, String query) {
        return new RetrievalRequest(tenantId, query, Classification.INTERNAL, DEFAULT_TOP_K, 0.0d,
                true, true, false, null, null);
    }

    public RetrievalRequest withClassification(Classification classification) {
        return new RetrievalRequest(tenantId, query, classification, topK, minSimilarity,
                includeVector, includeGraph, includeMetric, graphQuery, metricQuery);
    }

    public RetrievalRequest withTopK(int topK) {
        return new RetrievalRequest(tenantId, query, classification, topK, minSimilarity,
                includeVector, includeGraph, includeMetric, graphQuery, metricQuery);
    }

    public RetrievalRequest withMinSimilarity(double minSimilarity) {
        return new RetrievalRequest(tenantId, query, classification, topK, minSimilarity,
                includeVector, includeGraph, includeMetric, graphQuery, metricQuery);
    }

    public RetrievalRequest withSources(boolean vector, boolean graph, boolean metric) {
        return new RetrievalRequest(tenantId, query, classification, topK, minSimilarity,
                vector, graph, metric, graphQuery, metricQuery);
    }

    public RetrievalRequest withGraphQuery(GraphPathQuery graphQuery) {
        return new RetrievalRequest(tenantId, query, classification, topK, minSimilarity,
                includeVector, true, includeMetric, graphQuery, metricQuery);
    }

    public RetrievalRequest withMetricQuery(MetricQuery metricQuery) {
        return new RetrievalRequest(tenantId, query, classification, topK, minSimilarity,
                includeVector, includeGraph, true, graphQuery, metricQuery);
    }
}
