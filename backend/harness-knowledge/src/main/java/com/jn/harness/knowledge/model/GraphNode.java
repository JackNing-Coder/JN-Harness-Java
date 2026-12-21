package com.jn.harness.knowledge.model;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/** 图谱实体节点：租户归属、来源文档、类型、名称、密级与业务属性。 */
public record GraphNode(
        String id,
        String tenantId,
        String documentId,
        String type,
        String name,
        Classification classification,
        Map<String, Object> properties) {

    public GraphNode {
        classification = classification == null ? Classification.INTERNAL : classification;
        properties = immutable(properties);
    }

    public static String nodeId(String tenantId, String type, String name) {
        return tenantId + ":" + type + ":" + name;
    }

    public static GraphNode of(String tenantId, String documentId, String type, String name,
                               Classification classification, Map<String, Object> properties) {
        return new GraphNode(nodeId(tenantId, type, name), tenantId, documentId, type, name,
                classification, properties);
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
