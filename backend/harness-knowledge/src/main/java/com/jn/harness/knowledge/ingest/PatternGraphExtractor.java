package com.jn.harness.knowledge.ingest;

import com.jn.harness.knowledge.model.Classification;
import com.jn.harness.knowledge.model.GraphEdge;
import com.jn.harness.knowledge.model.GraphNode;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 轻量图谱抽取器：按行识别结构化关系表达，支持
 * “类型:名称 | 关系 | 类型:名称”与“类型:名称 --关系--> 类型:名称”两种写法，
 * 未标注类型时实体类型默认为 ENTITY；节点与边均携带来源文档与行号定位属性。
 */
public class PatternGraphExtractor implements GraphExtractor {

    private static final Pattern PIPE_PATTERN =
            Pattern.compile("^\\s*([^|]+?)\\s*\\|\\s*([^|]+?)\\s*\\|\\s*([^|]+?)\\s*$");
    private static final Pattern ARROW_PATTERN =
            Pattern.compile("^\\s*(.+?)\\s*--(.+?)-->\\s*(.+?)\\s*$");

    @Override
    public ExtractedGraph extract(String tenantId, String documentId, String content,
                                  Classification classification) {
        if (content == null || content.isBlank()) {
            return ExtractedGraph.empty();
        }
        Classification effectiveClassification = classification == null ? Classification.INTERNAL : classification;
        Map<String, GraphNode> nodes = new LinkedHashMap<>();
        Map<String, GraphEdge> edges = new LinkedHashMap<>();
        String[] lines = content.split("\\r?\\n");
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i];
            if (line == null || line.isBlank()) {
                continue;
            }
            Matcher matcher = PIPE_PATTERN.matcher(line);
            if (!matcher.matches()) {
                matcher = ARROW_PATTERN.matcher(line);
                if (!matcher.matches()) {
                    continue;
                }
            }
            String leftRaw = matcher.group(1).trim();
            String relation = matcher.group(2).trim();
            String rightRaw = matcher.group(3).trim();
            if (leftRaw.isEmpty() || relation.isEmpty() || rightRaw.isEmpty()) {
                continue;
            }
            String locator = "line:" + (i + 1);
            GraphNode from = endpoint(tenantId, documentId, leftRaw, effectiveClassification, locator);
            GraphNode to = endpoint(tenantId, documentId, rightRaw, effectiveClassification, locator);
            nodes.putIfAbsent(from.id(), from);
            nodes.putIfAbsent(to.id(), to);
            GraphEdge edge = GraphEdge.of(tenantId, documentId, from, relation, to, effectiveClassification,
                    Map.of("source", documentId, "locator", locator));
            edges.putIfAbsent(edge.id(), edge);
        }
        return new ExtractedGraph(new ArrayList<>(nodes.values()), new ArrayList<>(edges.values()));
    }

    private static GraphNode endpoint(String tenantId, String documentId, String raw,
                                      Classification classification, String locator) {
        String type = "ENTITY";
        String name = raw;
        int idx = raw.indexOf(':');
        int cnIdx = raw.indexOf('：');
        if (idx < 0 || (cnIdx >= 0 && cnIdx < idx)) {
            idx = cnIdx;
        }
        if (idx > 0 && idx < raw.length() - 1) {
            String candidateType = raw.substring(0, idx).trim();
            String candidateName = raw.substring(idx + 1).trim();
            if (!candidateType.isEmpty() && !candidateName.isEmpty()) {
                type = candidateType;
                name = candidateName;
            }
        }
        return GraphNode.of(tenantId, documentId, type, name, classification,
                Map.of("source", documentId, "locator", locator));
    }
}
