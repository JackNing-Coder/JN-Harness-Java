package com.jn.harness.app.console.service;

import com.jn.harness.app.console.dto.KnowledgeEvidenceDto;
import com.jn.harness.app.console.dto.KnowledgeGraphDto;
import com.jn.harness.app.console.dto.KnowledgeGraphEdgeDto;
import com.jn.harness.app.console.dto.KnowledgeGraphNodeDto;
import com.jn.harness.app.console.dto.KnowledgeGraphPathDto;
import com.jn.harness.app.console.dto.KnowledgeOverviewDto;
import com.jn.harness.app.console.dto.KnowledgeRetrieveRequest;
import com.jn.harness.app.console.dto.KnowledgeRetrieveResponse;
import com.jn.harness.app.console.dto.KnowledgeSourcesDto;
import com.jn.harness.app.console.dto.MemoryCountsDto;
import com.jn.harness.app.console.web.ConsoleRequestContext;
import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.error.HarnessException;
import com.jn.harness.knowledge.ingest.DocumentIngestionPipeline;
import com.jn.harness.knowledge.ingest.IngestionJob;
import com.jn.harness.knowledge.ingest.IngestionStatus;
import com.jn.harness.knowledge.model.Classification;
import com.jn.harness.knowledge.model.GraphEdge;
import com.jn.harness.knowledge.model.GraphNode;
import com.jn.harness.knowledge.model.GraphPath;
import com.jn.harness.knowledge.model.GraphPathQuery;
import com.jn.harness.knowledge.model.MetricQuery;
import com.jn.harness.knowledge.port.DocumentStorePort;
import com.jn.harness.knowledge.query.GraphQueryService;
import com.jn.harness.knowledge.retrieval.KnowledgeRetrievalService;
import com.jn.harness.knowledge.retrieval.RetrievalRequest;
import com.jn.harness.knowledge.retrieval.RetrievalResult;
import com.jn.harness.memory.model.MemoryQuery;
import com.jn.harness.memory.service.MemoryService;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 知识控制台服务：封装知识概览统计、围绕主题的图谱聚合以及统一检索。
 * 所有查询均以当前请求租户为边界；图谱聚合通过主题锚点与候选节点之间的路径查询合并
 * 节点、关系边与路径（领域路径查询要求同时提供起止实体条件，故不使用空目标条件）。
 */
@Service
public class ConsoleKnowledgeService {

    private static final String DOCUMENTS_PREFIX = "documents/";
    private static final int GRAPH_SCAN_LIMIT = 10_000;
    private static final int CANDIDATE_SCAN_LIMIT = 200;
    private static final int DEFAULT_GRAPH_LIMIT = 20;
    private static final int MAX_GRAPH_LIMIT = 50;
    private static final int MAX_GRAPH_DEPTH = 5;
    private static final int MAX_RETRIEVE_TOP_K = 50;

    private final DocumentIngestionPipeline ingestionPipeline;
    private final GraphQueryService graphQueryService;
    private final KnowledgeRetrievalService retrievalService;
    private final DocumentStorePort documentStore;
    private final MemoryService memoryService;

    public ConsoleKnowledgeService(DocumentIngestionPipeline ingestionPipeline,
                                   GraphQueryService graphQueryService,
                                   KnowledgeRetrievalService retrievalService,
                                   DocumentStorePort documentStore,
                                   MemoryService memoryService) {
        this.ingestionPipeline = ingestionPipeline;
        this.graphQueryService = graphQueryService;
        this.retrievalService = retrievalService;
        this.documentStore = documentStore;
        this.memoryService = memoryService;
    }

    // ------------------------------------------------------------------ 知识概览

    public KnowledgeOverviewDto overview(ConsoleRequestContext context) {
        String tenantId = context.tenantId();
        List<IngestionJob> jobs = ingestionPipeline.listJobs(tenantId);
        int vectorCount = 0;
        int graphEdgeCount = 0;
        int chunkCount = 0;
        int completedJobs = 0;
        int failedJobs = 0;
        for (IngestionJob job : jobs) {
            if (job == null) {
                continue;
            }
            vectorCount += job.vectorCount();
            graphEdgeCount += job.graphEdgeCount();
            chunkCount += job.chunkCount();
            if (job.status() == IngestionStatus.COMPLETED) {
                completedJobs++;
            } else if (job.status() == IngestionStatus.FAILED) {
                failedJobs++;
            }
        }
        int documentCount = distinctDocumentCount(tenantId);
        int graphNodeCount = graphQueryService
                .searchNodes(tenantId, null, null, Classification.SECRET, GRAPH_SCAN_LIMIT).size();
        MemoryCountsDto memoryCounts = MemoryCountsDto.from(memoryService.query(MemoryQuery.builder()
                .tenantId(tenantId)
                .includeInactive(true)
                .build()));
        return new KnowledgeOverviewDto(tenantId, documentCount, vectorCount, graphNodeCount,
                graphEdgeCount, chunkCount, jobs.size(), completedJobs, failedJobs, memoryCounts);
    }

    // ------------------------------------------------------------------ 图谱聚合

    public KnowledgeGraphDto graph(ConsoleRequestContext context, String topicRaw, Integer limitRaw,
                                  Integer depthRaw) {
        String tenantId = context.tenantId();
        int limit = limitRaw == null ? DEFAULT_GRAPH_LIMIT : limitRaw;
        if (limit < 1 || limit > MAX_GRAPH_LIMIT) {
            throw validation("limit", "返回数量上限必须在 1 到 " + MAX_GRAPH_LIMIT + " 之间");
        }
        int depth = depthRaw == null ? GraphPathQuery.DEFAULT_MAX_DEPTH : depthRaw;
        if (depth < 1 || depth > MAX_GRAPH_DEPTH) {
            throw validation("depth", "图谱路径最大跳数必须在 1 到 " + MAX_GRAPH_DEPTH + " 之间");
        }
        String topic = blankToNull(topicRaw);
        List<GraphNode> anchors = graphQueryService.searchNodes(tenantId, topic, null,
                Classification.INTERNAL, limit);
        if (anchors.isEmpty()) {
            return new KnowledgeGraphDto(tenantId, topic, depth, limit, 0.0d, 0, 0, 0,
                    List.of(), List.of(), List.of());
        }
        List<GraphNode> candidates = graphQueryService.searchNodes(tenantId, null, null,
                Classification.INTERNAL, CANDIDATE_SCAN_LIMIT);
        Map<String, GraphPath> pathsBySignature = new LinkedHashMap<>();
        for (GraphNode anchor : anchors) {
            if (pathsBySignature.size() >= limit) {
                break;
            }
            for (GraphNode candidate : candidates) {
                if (anchor.id().equals(candidate.id())) {
                    continue;
                }
                GraphPathQuery query = GraphPathQuery
                        .of(tenantId, anchor.type(), anchor.name(), candidate.type(), candidate.name())
                        .withMaxDepth(depth)
                        .withMaxClassification(Classification.INTERNAL)
                        .withLimit(limit);
                for (GraphPath path : graphQueryService.findPaths(tenantId, query)) {
                    pathsBySignature.putIfAbsent(pathSignature(path), path);
                    if (pathsBySignature.size() >= limit) {
                        break;
                    }
                }
                if (pathsBySignature.size() >= limit) {
                    break;
                }
            }
        }
        List<GraphPath> paths = new ArrayList<>(pathsBySignature.values());
        paths.sort(Comparator.comparingDouble(GraphPath::confidence).reversed()
                .thenComparingInt(path -> path.edges().size())
                .thenComparing(GraphPath::describe));
        if (paths.size() > limit) {
            paths = new ArrayList<>(paths.subList(0, limit));
        }

        Map<String, KnowledgeGraphNodeDto> nodes = new LinkedHashMap<>();
        Map<String, KnowledgeGraphEdgeDto> edges = new LinkedHashMap<>();
        for (GraphNode anchor : anchors) {
            nodes.putIfAbsent(anchor.id(), KnowledgeGraphNodeDto.from(anchor));
        }
        List<KnowledgeGraphPathDto> pathDtos = new ArrayList<>();
        double confidenceSum = 0.0d;
        for (GraphPath path : paths) {
            for (GraphNode node : path.nodes()) {
                nodes.putIfAbsent(node.id(), KnowledgeGraphNodeDto.from(node));
            }
            for (GraphEdge edge : path.edges()) {
                edges.putIfAbsent(edge.id(), KnowledgeGraphEdgeDto.from(edge));
            }
            pathDtos.add(KnowledgeGraphPathDto.from(path));
            confidenceSum += path.confidence();
        }
        double confidence = pathDtos.isEmpty() ? 0.0d : confidenceSum / pathDtos.size();
        return new KnowledgeGraphDto(tenantId, topic, depth, limit, confidence,
                nodes.size(), edges.size(), pathDtos.size(),
                List.copyOf(nodes.values()), List.copyOf(edges.values()), List.copyOf(pathDtos));
    }

    // ------------------------------------------------------------------ 统一检索

    public KnowledgeRetrieveResponse retrieve(ConsoleRequestContext context, KnowledgeRetrieveRequest request) {
        if (request == null) {
            throw validation("body", "检索请求不能为空");
        }
        String tenantId = context.tenantId();
        String query = blankToNull(request.query());
        int topK = request.topK() == null ? RetrievalRequest.DEFAULT_TOP_K : request.topK();
        if (topK < 1 || topK > MAX_RETRIEVE_TOP_K) {
            throw validation("topK", "返回数量上限必须在 1 到 " + MAX_RETRIEVE_TOP_K + " 之间");
        }
        double minSimilarity = request.minSimilarity() == null ? 0.0d : request.minSimilarity();
        if (!Double.isFinite(minSimilarity) || minSimilarity < 0.0d || minSimilarity > 1.0d) {
            throw validation("minSimilarity", "最小相似度必须在 0 到 1 之间");
        }
        boolean includeVector = true;
        boolean includeGraph = true;
        boolean includeMetric = false;
        List<String> sources = request.sources();
        if (sources != null && !sources.isEmpty()) {
            includeVector = false;
            includeGraph = false;
            includeMetric = false;
            for (String sourceRaw : sources) {
                String token = sourceRaw == null ? "" : sourceRaw.trim().toLowerCase(Locale.ROOT);
                switch (token) {
                    case "vector" -> includeVector = true;
                    case "graph" -> includeGraph = true;
                    case "metric" -> includeMetric = true;
                    default -> throw validation("sources", "不支持的知识来源: " + sourceRaw);
                }
            }
            if (!includeVector && !includeGraph && !includeMetric) {
                throw validation("sources", "至少需要指定一种知识来源");
            }
        }
        RetrievalRequest retrievalRequest = RetrievalRequest.of(tenantId, query)
                .withTopK(topK)
                .withMinSimilarity(minSimilarity)
                .withSources(includeVector, includeGraph, includeMetric);
        if (includeMetric) {
            retrievalRequest = retrievalRequest.withMetricQuery(buildMetricQuery(tenantId, request));
        }
        RetrievalResult result = retrievalService.retrieve(retrievalRequest);
        List<KnowledgeEvidenceDto> evidence = result.evidences().stream()
                .map(KnowledgeEvidenceDto::from)
                .toList();
        List<String> evidenceIds = evidence.stream().map(KnowledgeEvidenceDto::evidenceId).toList();
        KnowledgeSourcesDto sourceCounts = new KnowledgeSourcesDto(result.vectorEvidences().size(),
                result.graphEvidences().size(), result.metricEvidences().size());
        return new KnowledgeRetrieveResponse(result.tenantId(), result.query(),
                result.classification().name(), evidence.size(), evidenceIds, evidence, sourceCounts);
    }

    // ------------------------------------------------------------------ 私有辅助

    private static MetricQuery buildMetricQuery(String tenantId, KnowledgeRetrieveRequest request) {
        String metricName = blankToNull(request.metricName());
        if (metricName == null) {
            throw validation("metricName", "启用指标聚合时需要提供指标名称");
        }
        Instant from = parseInstant(request.from(), "from");
        Instant to = parseInstant(request.to(), "to");
        if (from == null || to == null) {
            throw validation(from == null ? "from" : "to", "指标查询需要提供起止时间");
        }
        return new MetricQuery(tenantId, metricName, from, to,
                normalizeGroupBy(request.groupBy()), normalizeFilters(request.filters()));
    }

    private static Instant parseInstant(String raw, String field) {
        String text = blankToNull(raw);
        if (text == null) {
            return null;
        }
        try {
            return Instant.parse(text);
        } catch (DateTimeParseException ex) {
            throw validation(field, "时间参数必须为 ISO-8601 格式: " + field);
        }
    }

    private static List<String> normalizeGroupBy(List<String> groupBy) {
        if (groupBy == null || groupBy.isEmpty()) {
            return List.of();
        }
        List<String> result = new ArrayList<>();
        for (String item : groupBy) {
            String text = item == null ? "" : item.trim();
            if (!text.isEmpty()) {
                result.add(text);
            }
        }
        return List.copyOf(result);
    }

    private static Map<String, String> normalizeFilters(Map<String, String> filters) {
        if (filters == null || filters.isEmpty()) {
            return Map.of();
        }
        Map<String, String> result = new LinkedHashMap<>();
        filters.forEach((key, value) -> {
            if (key != null && value != null) {
                String keyText = key.trim();
                String valueText = value.trim();
                if (!keyText.isEmpty() && !valueText.isEmpty()) {
                    result.put(keyText, valueText);
                }
            }
        });
        return result;
    }

    private int distinctDocumentCount(String tenantId) {
        Set<String> documents = new LinkedHashSet<>();
        for (String key : documentStore.list(tenantId, DOCUMENTS_PREFIX)) {
            if (key == null || !key.startsWith(DOCUMENTS_PREFIX)) {
                continue;
            }
            String rest = key.substring(DOCUMENTS_PREFIX.length());
            int slash = rest.indexOf('/');
            String documentId = slash > 0 ? rest.substring(0, slash) : rest;
            if (!documentId.isBlank()) {
                documents.add(documentId);
            }
        }
        return documents.size();
    }

    private static String pathSignature(GraphPath path) {
        List<String> nodeIds = new ArrayList<>();
        for (GraphNode node : path.nodes()) {
            nodeIds.add(node.id());
        }
        nodeIds.sort(Comparator.naturalOrder());
        List<String> edgeIds = new ArrayList<>();
        for (GraphEdge edge : path.edges()) {
            edgeIds.add(edge.id());
        }
        edgeIds.sort(Comparator.naturalOrder());
        return String.join(">", nodeIds) + "|" + String.join(">", edgeIds);
    }

    private static String blankToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private static HarnessException validation(String field, String message) {
        return new HarnessException(ErrorCode.VALIDATION_ERROR, message, Map.<String, Object>of("field", field));
    }
}
