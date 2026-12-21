package com.jn.harness.knowledge.ingest;

import com.jn.harness.knowledge.model.GraphEdge;
import com.jn.harness.knowledge.model.GraphNode;

import java.util.List;

/** 从文档原文抽取出的图谱节点与关系边。 */
public record ExtractedGraph(List<GraphNode> nodes, List<GraphEdge> edges) {

    public ExtractedGraph {
        nodes = nodes == null ? List.of() : List.copyOf(nodes);
        edges = edges == null ? List.of() : List.copyOf(edges);
    }

    public static ExtractedGraph empty() {
        return new ExtractedGraph(List.of(), List.of());
    }
}
