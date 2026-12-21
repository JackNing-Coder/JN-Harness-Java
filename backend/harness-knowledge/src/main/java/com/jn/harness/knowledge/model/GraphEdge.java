package com.jn.harness.knowledge.model;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/** 图谱关系边：连接两个实体节点并标注关系类型、来源文档与密级。 */
public record GraphEdge(
        String id,
        String tenantId,
        String documentId,
        String fromId,
        String toId,
        String type,
        Classification classification,
        Map<String, Object> properties) {

    public GraphEdge {
        classification = classification == null ? Classification.INTERNAL : classification;
        properties = immutable(properties);
    }

    public static String edgeId(String tenantId, String fromId, String type, String toId) {
        return tenantId + "|" + fromId + "|" + type + "|" + toId;
    }

    public static GraphEdge of(String tenantId, String documentId, GraphNode from, String type,
                               GraphNode to, Classification classification, Map<String, Object> properties) {
        return new GraphEdge(edgeId(tenantId, from.id(), type, to.id()), tenantId, documentId,
                from.id(), to.id(), type, classification, properties);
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
}
