package com.jn.harness.app.console.dto;

import java.util.List;

/**
 * 知识图谱聚合视图：返回围绕主题锚点聚合出的节点、关系边与路径，
 * confidence 为返回路径的算术平均置信度（无路径时为 0）。
 */
public record KnowledgeGraphDto(
        String tenantId,
        String topic,
        int depth,
        int limit,
        double confidence,
        int nodeCount,
        int edgeCount,
        int pathCount,
        List<KnowledgeGraphNodeDto> nodes,
        List<KnowledgeGraphEdgeDto> edges,
        List<KnowledgeGraphPathDto> paths) {

    public KnowledgeGraphDto {
        nodes = nodes == null ? List.of() : List.copyOf(nodes);
        edges = edges == null ? List.of() : List.copyOf(edges);
        paths = paths == null ? List.of() : List.copyOf(paths);
    }
}
