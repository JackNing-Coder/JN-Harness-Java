package com.jn.harness.app.console.dto;

import com.jn.harness.knowledge.model.GraphNode;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/** 知识图谱节点：实体标识、来源文档、类型、名称、密级与业务属性。 */
public record KnowledgeGraphNodeDto(
        String id,
        String tenantId,
        String documentId,
        String type,
        String name,
        String classification,
        Map<String, Object> properties) {

    public KnowledgeGraphNodeDto {
        properties = immutable(properties);
    }

    public static KnowledgeGraphNodeDto from(GraphNode node) {
        if (node == null) {
            return null;
        }
        return new KnowledgeGraphNodeDto(node.id(), node.tenantId(), node.documentId(), node.type(),
                node.name(), node.classification() == null ? null : node.classification().name(),
                node.properties());
    }

    private static Map<String, Object> immutable(Map<String, Object> source) {
        if (source == null || source.isEmpty()) {
            return Map.of();
        }
        return Collections.unmodifiableMap(new LinkedHashMap<>(source));
    }
}
