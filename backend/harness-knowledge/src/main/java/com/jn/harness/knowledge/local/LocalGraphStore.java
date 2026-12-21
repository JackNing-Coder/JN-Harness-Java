package com.jn.harness.knowledge.local;

import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.error.HarnessException;
import com.jn.harness.knowledge.model.Classification;
import com.jn.harness.knowledge.model.GraphEdge;
import com.jn.harness.knowledge.model.GraphNode;
import com.jn.harness.knowledge.model.GraphPath;
import com.jn.harness.knowledge.model.GraphPathQuery;
import com.jn.harness.knowledge.port.GraphStorePort;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/** 本地内存图：支持实体/关系幂等写入、按租户与密级限制的节点检索与关联路径查询。 */
public class LocalGraphStore implements GraphStorePort {

    private final Map<String, GraphNode> nodes = new ConcurrentHashMap<>();
    private final Map<String, GraphEdge> edges = new ConcurrentHashMap<>();

    @Override
    public void upsertNodes(List<GraphNode> batch) {
        if (batch == null || batch.isEmpty()) {
            return;
        }
        for (GraphNode node : batch) {
            if (node == null || node.id() == null || node.id().isBlank()) {
                throw new HarnessException(ErrorCode.VALIDATION_ERROR, "图谱节点缺少标识",
                        Map.<String, Object>of("field", "id"));
            }
            requireTenant(node.tenantId(), "图谱节点写入");
            nodes.put(node.id(), node);
        }
    }

    @Override
    public void upsertEdges(List<GraphEdge> batch) {
        if (batch == null || batch.isEmpty()) {
            return;
        }
        for (GraphEdge edge : batch) {
            if (edge == null || edge.id() == null || edge.id().isBlank()) {
                throw new HarnessException(ErrorCode.VALIDATION_ERROR, "图谱关系缺少标识",
                        Map.<String, Object>of("field", "id"));
            }
            requireTenant(edge.tenantId(), "图谱关系写入");
            edges.put(edge.id(), edge);
        }
    }

    @Override
    public boolean deleteByDocument(String tenantId, String documentId) {
        if (tenantId == null || tenantId.isBlank() || documentId == null || documentId.isBlank()) {
            return false;
        }
        boolean removed = false;
        Set<String> removedNodes = new HashSet<>();
        for (Map.Entry<String, GraphNode> entry : nodes.entrySet()) {
            GraphNode node = entry.getValue();
            if (tenantId.equals(node.tenantId()) && documentId.equals(node.documentId())) {
                if (nodes.remove(entry.getKey(), node)) {
                    removedNodes.add(node.id());
                    removed = true;
                }
            }
        }
        for (Map.Entry<String, GraphEdge> entry : edges.entrySet()) {
            GraphEdge edge = entry.getValue();
            if (!tenantId.equals(edge.tenantId())) {
                continue;
            }
            if (documentId.equals(edge.documentId()) || removedNodes.contains(edge.fromId())
                    || removedNodes.contains(edge.toId())) {
                if (edges.remove(entry.getKey(), edge)) {
                    removed = true;
                }
            }
        }
        return removed;
    }

    @Override
    public List<GraphNode> searchNodes(String tenantId, String keyword, String type,
                                       Classification maxClassification, int limit) {
        requireTenant(tenantId, "图谱节点检索");
        Classification max = maxClassification == null ? Classification.INTERNAL : maxClassification;
        String needle = keyword == null ? "" : keyword.trim().toLowerCase(Locale.ROOT);
        int effectiveLimit = limit <= 0 ? 10 : limit;
        List<GraphNode> result = new ArrayList<>();
        for (GraphNode node : nodes.values()) {
            if (!tenantId.equals(node.tenantId()) || !node.classification().visibleTo(max)) {
                continue;
            }
            if (type != null && !type.isBlank() && !type.equalsIgnoreCase(node.type())) {
                continue;
            }
            if (!needle.isEmpty()) {
                String name = node.name() == null ? "" : node.name().toLowerCase(Locale.ROOT);
                if (!name.contains(needle)) {
                    continue;
                }
            }
            result.add(node);
        }
        result.sort(Comparator.comparing((GraphNode n) -> n.type() == null ? "" : n.type())
                .thenComparing(n -> n.name() == null ? "" : n.name())
                .thenComparing(GraphNode::id));
        return result.size() > effectiveLimit ? List.copyOf(result.subList(0, effectiveLimit)) : List.copyOf(result);
    }

    @Override
    public List<GraphPath> findPaths(GraphPathQuery query) {
        if (query == null) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "图谱路径查询不能为空");
        }
        requireTenant(query.tenantId(), "图谱路径查询");
        if (isBlank(query.fromType()) && isBlank(query.fromName())) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "图谱路径查询缺少起始实体条件",
                    Map.<String, Object>of("field", "from"));
        }
        if (isBlank(query.toType()) && isBlank(query.toName())) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "图谱路径查询缺少目标实体条件",
                    Map.<String, Object>of("field", "to"));
        }
        Classification max = query.maxClassification();
        Map<String, GraphNode> visibleNodes = new LinkedHashMap<>();
        for (GraphNode node : nodes.values()) {
            if (query.tenantId().equals(node.tenantId()) && node.classification().visibleTo(max)) {
                visibleNodes.put(node.id(), node);
            }
        }
        Map<String, List<GraphEdge>> adjacency = new HashMap<>();
        for (GraphEdge edge : edges.values()) {
            if (!query.tenantId().equals(edge.tenantId()) || !edge.classification().visibleTo(max)) {
                continue;
            }
            if (!isBlank(query.relationType()) && !query.relationType().equalsIgnoreCase(edge.type())) {
                continue;
            }
            if (!visibleNodes.containsKey(edge.fromId()) || !visibleNodes.containsKey(edge.toId())) {
                continue;
            }
            adjacency.computeIfAbsent(edge.fromId(), key -> new ArrayList<>()).add(edge);
            adjacency.computeIfAbsent(edge.toId(), key -> new ArrayList<>()).add(edge);
        }
        List<GraphNode> starts = new ArrayList<>();
        List<GraphNode> targets = new ArrayList<>();
        for (GraphNode node : visibleNodes.values()) {
            if (matchesEndpoint(node, query.fromType(), query.fromName())) {
                starts.add(node);
            }
            if (matchesEndpoint(node, query.toType(), query.toName())) {
                targets.add(node);
            }
        }
        if (starts.isEmpty() || targets.isEmpty()) {
            return List.of();
        }
        starts.sort(Comparator.comparing(GraphNode::id));
        Set<String> targetIds = new LinkedHashSet<>();
        targets.forEach(node -> targetIds.add(node.id()));
        Map<String, GraphPath> found = new LinkedHashMap<>();
        for (GraphNode start : starts) {
            if (found.size() >= query.limit()) {
                break;
            }
            Set<String> visited = new LinkedHashSet<>();
            visited.add(start.id());
            List<GraphNode> pathNodes = new ArrayList<>();
            pathNodes.add(start);
            explore(start.id(), pathNodes, new ArrayList<>(), visited, query, adjacency, visibleNodes,
                    targetIds, found);
        }
        List<GraphPath> paths = new ArrayList<>(found.values());
        paths.sort(Comparator.comparingDouble(GraphPath::confidence).reversed()
                .thenComparingInt(path -> path.edges().size())
                .thenComparing(GraphPath::describe));
        return paths.size() > query.limit() ? List.copyOf(paths.subList(0, query.limit())) : List.copyOf(paths);
    }

    private void explore(String currentId, List<GraphNode> pathNodes, List<GraphEdge> pathEdges,
                         Set<String> visited, GraphPathQuery query,
                         Map<String, List<GraphEdge>> adjacency, Map<String, GraphNode> visibleNodes,
                         Set<String> targetIds, Map<String, GraphPath> found) {
        if (found.size() >= query.limit()) {
            return;
        }
        if (!pathEdges.isEmpty() && targetIds.contains(currentId)) {
            GraphPath path = new GraphPath(pathNodes, pathEdges, confidenceOf(pathEdges));
            found.putIfAbsent(signature(path), path);
            return;
        }
        if (pathEdges.size() >= query.maxDepth()) {
            return;
        }
        List<GraphEdge> candidates = adjacency.get(currentId);
        if (candidates == null) {
            return;
        }
        List<GraphEdge> ordered = new ArrayList<>(candidates);
        ordered.sort(Comparator.comparing(GraphEdge::id));
        for (GraphEdge edge : ordered) {
            String neighborId = edge.fromId().equals(currentId) ? edge.toId() : edge.fromId();
            if (visited.contains(neighborId)) {
                continue;
            }
            GraphNode neighbor = visibleNodes.get(neighborId);
            if (neighbor == null) {
                continue;
            }
            visited.add(neighborId);
            pathNodes.add(neighbor);
            pathEdges.add(edge);
            explore(neighborId, pathNodes, pathEdges, visited, query, adjacency, visibleNodes, targetIds, found);
            pathEdges.remove(pathEdges.size() - 1);
            pathNodes.remove(pathNodes.size() - 1);
            visited.remove(neighborId);
            if (found.size() >= query.limit()) {
                return;
            }
        }
    }

    private static boolean matchesEndpoint(GraphNode node, String type, String name) {
        if (!isBlank(type) && !type.equalsIgnoreCase(node.type())) {
            return false;
        }
        if (!isBlank(name)) {
            boolean nameMatch = node.name() != null && name.equalsIgnoreCase(node.name());
            boolean idMatch = name.equalsIgnoreCase(node.id());
            if (!nameMatch && !idMatch) {
                return false;
            }
        }
        return true;
    }

    private static double confidenceOf(List<GraphEdge> pathEdges) {
        double confidence = 1.0d;
        for (GraphEdge edge : pathEdges) {
            confidence *= edgeWeight(edge);
        }
        return Math.max(0d, Math.min(1.0d, confidence));
    }

    private static double edgeWeight(GraphEdge edge) {
        Object raw = edge.properties().get("weight");
        if (raw == null) {
            raw = edge.properties().get("confidence");
        }
        if (raw instanceof Number number) {
            double value = number.doubleValue();
            return value <= 0d ? 1.0d : Math.min(1.0d, value);
        }
        if (raw instanceof String text) {
            try {
                double value = Double.parseDouble(text.trim());
                return value <= 0d ? 1.0d : Math.min(1.0d, value);
            } catch (NumberFormatException ignored) {
                return 1.0d;
            }
        }
        return 1.0d;
    }

    private static String signature(GraphPath path) {
        StringBuilder sb = new StringBuilder();
        path.nodes().forEach(node -> sb.append(node.id()).append('>'));
        sb.append('|');
        path.edges().forEach(edge -> sb.append(edge.id()).append('>'));
        return sb.toString();
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    private static void requireTenant(String tenantId, String action) {
        if (tenantId == null || tenantId.isBlank()) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, action + "缺少租户标识",
                    Map.<String, Object>of("field", "tenantId"));
        }
    }
}
