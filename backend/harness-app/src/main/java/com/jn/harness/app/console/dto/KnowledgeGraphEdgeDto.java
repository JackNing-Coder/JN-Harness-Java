package com.jn.harness.app.console.dto;

import com.jn.harness.knowledge.model.GraphEdge;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/** 知识图谱关系边：连接起止节点、关系类型、来源文档、密级与业务属性。 */
public record KnowledgeGraphEdgeDto(
        String id,
        String tenantId,
        String documentId,
        String type,
        String fromId,
        String toId,
        String classification,
        Map<String, Object> properties) {

    public KnowledgeGraphEdgeDto {
        properties = immutable(properties);
    }

    public static KnowledgeGraphEdgeDto from(GraphEdge edge) {
        if (edge == null) {
            return null;
        }
        return new KnowledgeGraphEdgeDto(edge.id(), edge.tenantId(), edge.documentId(), edge.type(),
                edge.fromId(), edge.toId(), edge.classification() == null ? null : edge.classification().name(),
                edge.properties());
    }

    private static Map<String, Object> immutable(Map<String, Object> source) {
        if (source == null || source.isEmpty()) {
            return Map.of();
        }
        return Collections.unmodifiableMap(new LinkedHashMap<>(source));
    }
}
