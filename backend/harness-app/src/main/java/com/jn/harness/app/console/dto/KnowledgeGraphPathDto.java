package com.jn.harness.app.console.dto;

import com.jn.harness.knowledge.model.GraphPath;

import java.util.List;

/** 知识图谱路径：路径摘要、综合置信度与依次经过的节点和关系边。 */
public record KnowledgeGraphPathDto(
        String summary,
        double confidence,
        List<KnowledgeGraphNodeDto> nodes,
        List<KnowledgeGraphEdgeDto> edges) {

    public KnowledgeGraphPathDto {
        nodes = nodes == null ? List.of() : List.copyOf(nodes);
        edges = edges == null ? List.of() : List.copyOf(edges);
    }

    public static KnowledgeGraphPathDto from(GraphPath path) {
        if (path == null) {
            return null;
        }
        List<KnowledgeGraphNodeDto> nodeDtos = path.nodes().stream()
                .map(KnowledgeGraphNodeDto::from)
                .filter(node -> node != null)
                .toList();
        List<KnowledgeGraphEdgeDto> edgeDtos = path.edges().stream()
                .map(KnowledgeGraphEdgeDto::from)
                .filter(edge -> edge != null)
                .toList();
        return new KnowledgeGraphPathDto(path.describe(), path.confidence(), nodeDtos, edgeDtos);
    }
}
