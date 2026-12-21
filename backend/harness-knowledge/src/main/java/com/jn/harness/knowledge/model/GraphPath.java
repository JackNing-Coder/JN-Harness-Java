package com.jn.harness.knowledge.model;

import java.util.List;

/** 图谱关系路径：包含路径上依次经过的节点、关系边与综合置信度。 */
public record GraphPath(List<GraphNode> nodes, List<GraphEdge> edges, double confidence) {

    public GraphPath {
        nodes = nodes == null ? List.of() : List.copyOf(nodes);
        edges = edges == null ? List.of() : List.copyOf(edges);
    }

    /** 生成可读的路径摘要，例如：测评项[登录] -[依据]-> 政策条款[安全基线]。 */
    public String describe() {
        if (nodes.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        sb.append(nodes.get(0).type()).append('[').append(nodes.get(0).name()).append(']');
        for (int i = 0; i < edges.size(); i++) {
            GraphEdge edge = edges.get(i);
            GraphNode next = i + 1 < nodes.size() ? nodes.get(i + 1) : null;
            sb.append(" -[").append(edge.type()).append("]-> ");
            if (next != null) {
                sb.append(next.type()).append('[').append(next.name()).append(']');
            }
        }
        return sb.toString();
    }
}
