package com.jn.harness.knowledge.retrieval;

import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.error.HarnessException;
import com.jn.harness.knowledge.model.GraphEdge;
import com.jn.harness.knowledge.model.GraphNode;
import com.jn.harness.knowledge.model.GraphPath;
import com.jn.harness.knowledge.model.MetricAggregate;
import com.jn.harness.knowledge.model.MetricQueryResult;
import com.jn.harness.knowledge.model.VectorRecord;

import java.math.BigDecimal;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * 证据引用：统一承载向量、图谱与指标三种召回来路，包含来源标识、原始片段、定位信息，
 * 以及相似度（向量）或置信度（图谱/指标）等可追溯字段。
 */
public record EvidenceReference(
        String evidenceId,
        String type,
        String source,
        String snippet,
        String locator,
        Double similarity,
        Double confidence,
        Map<String, Object> metadata) {

    public static final String TYPE_VECTOR = "VECTOR";
    public static final String TYPE_GRAPH = "GRAPH";
    public static final String TYPE_METRIC = "METRIC";

    public EvidenceReference {
        if (evidenceId == null || evidenceId.isBlank()) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "证据引用缺少标识",
                    Map.<String, Object>of("field", "evidenceId"));
        }
        if (type == null || type.isBlank()) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "证据引用缺少类型",
                    Map.<String, Object>of("field", "type"));
        }
        metadata = immutable(metadata);
    }

    /** 由向量召回记录构造证据引用：保留来源、原始片段、字符定位与相似度。 */
    public static EvidenceReference vector(VectorRecord record, double similarity) {
        Map<String, Object> metadata = new LinkedHashMap<>();
        if (record.metadata() != null) {
            metadata.putAll(record.metadata());
        }
        metadata.put("documentId", record.documentId());
        metadata.put("chunkId", record.chunkId());
        metadata.put("classification", record.classification().name());
        return new EvidenceReference("vec:" + record.id(), TYPE_VECTOR,
                nvl(record.source(), record.documentId()), nvl(record.snippet(), ""),
                nvl(record.locator(), record.chunkId()), similarity, null, metadata);
    }

    /** 由图谱路径查询结果构造证据引用：片段为路径摘要，定位为路径边序列，置信度为路径综合置信度。 */
    public static EvidenceReference graphPath(GraphPath path, String tenantId) {
        String firstSource = path.nodes().isEmpty() ? tenantId : path.nodes().get(0).documentId();
        String edgeIds = path.edges().stream().map(GraphEdge::id).collect(Collectors.joining("->"));
        String locator = edgeIds.isBlank() && !path.nodes().isEmpty()
                ? "node:" + path.nodes().get(0).id() : edgeIds;
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("tenantId", tenantId);
        metadata.put("confidence", path.confidence());
        metadata.put("nodeIds", path.nodes().stream().map(GraphNode::id).toList());
        metadata.put("edgeIds", path.edges().stream().map(GraphEdge::id).toList());
        metadata.put("nodeTypes", path.nodes().stream().map(GraphNode::type).toList());
        metadata.put("relationTypes", path.edges().stream().map(GraphEdge::type).toList());
        metadata.put("nodes", path.nodes().stream().map(EvidenceReference::nodeSummary).toList());
        metadata.put("edges", path.edges().stream().map(EvidenceReference::edgeSummary).toList());
        String evidenceId = "graph:path:" + (locator.isBlank() ? nvl(firstSource, tenantId) : locator);
        return new EvidenceReference(evidenceId, TYPE_GRAPH, nvl(firstSource, "graph:" + tenantId),
                path.describe(), nvl(locator, "graph:path"), null, path.confidence(), metadata);
    }

    /** 由图谱节点检索结果构造证据引用：保留实体类型、名称与节点属性。 */
    public static EvidenceReference graphNode(GraphNode node) {
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("tenantId", node.tenantId());
        metadata.put("documentId", node.documentId());
        metadata.put("entityType", node.type());
        metadata.put("name", node.name());
        metadata.put("classification", node.classification().name());
        metadata.put("properties", node.properties());
        String snippet = node.type() + "[" + node.name() + "]";
        String locator = "node:" + node.id();
        return new EvidenceReference("graph:node:" + node.id(), TYPE_GRAPH,
                nvl(node.documentId(), "graph:" + node.tenantId()), snippet, locator, null, 1.0d, metadata);
    }

    /** 由指标聚合分组构造证据引用：包含指标名、时间范围、分组键与聚合值。 */
    public static EvidenceReference metric(MetricQueryResult result, MetricAggregate aggregate) {
        String groupKeyText = aggregate.groupKey().isEmpty() ? "all" : aggregate.groupKey().toString();
        String source = "metric:" + result.metricName();
        String locator = source + "[" + result.from() + "," + result.to() + ")"
                + (aggregate.groupKey().isEmpty() ? "" : aggregate.groupKey());
        String snippet = result.metricName() + " " + groupKeyText + " sum=" + format(aggregate.sum())
                + " avg=" + format(aggregate.avg()) + " count=" + aggregate.count();
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("metricName", result.metricName());
        metadata.put("from", result.from());
        metadata.put("to", result.to());
        metadata.put("groupBy", result.groupBy());
        metadata.put("groupKey", aggregate.groupKey());
        metadata.put("sum", aggregate.sum());
        metadata.put("avg", aggregate.avg());
        metadata.put("count", aggregate.count());
        metadata.put("totalPoints", result.totalPoints());
        String evidenceId = source + ":" + groupKeyText + ":" + result.from() + ":" + result.to();
        return new EvidenceReference(evidenceId, TYPE_METRIC, source, snippet, locator, null, 1.0d, metadata);
    }

    private static Map<String, Object> nodeSummary(GraphNode node) {
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("id", node.id());
        summary.put("type", node.type());
        summary.put("name", node.name());
        summary.put("documentId", node.documentId());
        summary.put("classification", node.classification().name());
        summary.put("properties", node.properties());
        return filterNulls(summary);
    }

    private static Map<String, Object> edgeSummary(GraphEdge edge) {
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("id", edge.id());
        summary.put("type", edge.type());
        summary.put("fromId", edge.fromId());
        summary.put("toId", edge.toId());
        summary.put("documentId", edge.documentId());
        summary.put("classification", edge.classification().name());
        summary.put("properties", edge.properties());
        return filterNulls(summary);
    }

    private static String format(double value) {
        return BigDecimal.valueOf(value).stripTrailingZeros().toPlainString();
    }

    private static String nvl(String value, String fallback) {
        return value == null || value.isBlank() ? fallback : value;
    }

    private static Map<String, Object> immutable(Map<String, Object> source) {
        if (source == null || source.isEmpty()) {
            return Map.of();
        }
        Map<String, Object> copy = new LinkedHashMap<>();
        source.forEach((k, v) -> {
            if (k != null && v != null) {
                copy.put(k, v);
            }
        });
        return Collections.unmodifiableMap(copy);
    }

    private static Map<String, Object> filterNulls(Map<String, Object> source) {
        Map<String, Object> copy = new LinkedHashMap<>();
        source.forEach((k, v) -> {
            if (k != null && v != null) {
                copy.put(k, v);
            }
        });
        return Collections.unmodifiableMap(copy);
    }
}
