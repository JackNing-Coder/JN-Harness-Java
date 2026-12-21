package com.jn.harness.knowledge.model;

/** 向量检索请求：限定租户、返回条数、最低相似度与请求方可访问的最高密级。 */
public record VectorSearchRequest(
        String tenantId,
        double[] queryVector,
        int topK,
        double minSimilarity,
        Classification maxClassification) {

    public static final int DEFAULT_TOP_K = 5;

    public VectorSearchRequest {
        queryVector = queryVector == null ? new double[0] : queryVector.clone();
        topK = topK <= 0 ? DEFAULT_TOP_K : topK;
        maxClassification = maxClassification == null ? Classification.INTERNAL : maxClassification;
    }

    @Override
    public double[] queryVector() {
        return queryVector.clone();
    }
}
