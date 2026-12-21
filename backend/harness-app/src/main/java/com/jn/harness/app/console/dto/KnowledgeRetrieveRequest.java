package com.jn.harness.app.console.dto;

import java.util.List;
import java.util.Map;

/**
 * 统一检索请求：query 为问题或关键字，topK 与 minSimilarity 可省略，
 * sources 为来源标识列表（vector/graph/metric，省略时默认向量与图谱）。
 * 当 sources 包含 metric 时，需提供 metricName 与 ISO-8601 格式的 from/to，
 * groupBy 与 filters 可选。
 */
public record KnowledgeRetrieveRequest(
        String query,
        Integer topK,
        Double minSimilarity,
        List<String> sources,
        String metricName,
        String from,
        String to,
        List<String> groupBy,
        Map<String, String> filters) {

    public KnowledgeRetrieveRequest(String query, Integer topK, Double minSimilarity, List<String> sources) {
        this(query, topK, minSimilarity, sources, null, null, null, null, null);
    }
}
