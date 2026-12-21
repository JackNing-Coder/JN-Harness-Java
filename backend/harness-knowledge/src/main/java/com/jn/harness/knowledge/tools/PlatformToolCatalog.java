package com.jn.harness.knowledge.tools;

import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.error.HarnessException;
import com.jn.harness.knowledge.model.Classification;
import com.jn.harness.knowledge.model.GraphEdge;
import com.jn.harness.knowledge.model.GraphNode;
import com.jn.harness.knowledge.model.GraphPath;
import com.jn.harness.knowledge.model.GraphPathQuery;
import com.jn.harness.knowledge.model.MetricQuery;
import com.jn.harness.knowledge.query.GraphQueryService;
import com.jn.harness.knowledge.query.MetricQueryService;
import com.jn.harness.knowledge.retrieval.EvidenceReference;
import com.jn.harness.knowledge.retrieval.KnowledgeRetrievalService;
import com.jn.harness.knowledge.retrieval.RetrievalRequest;
import com.jn.harness.knowledge.retrieval.RetrievalResult;

import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 平台工具目录：把证据检索、图谱查询、结论落库、报告生成与 JMeter 压测触发封装为统一平台工具，
 * 每个工具声明风险等级、参数模式、资源范围与九元护栏，供应用装配层注册到治理与 Agent 工具注册表。
 */
public class PlatformToolCatalog {

    public static final String TOOL_EVIDENCE_SEARCH = "evidence_search";
    public static final String TOOL_GRAPH_QUERY = "graph_query";
    public static final String TOOL_CONCLUSION_PERSIST = "conclusion_persist";
    public static final String TOOL_REPORT_GENERATE = "report_generate";
    public static final String TOOL_JMETER_STRESS_TRIGGER = "jmeter_stress_trigger";

    private final KnowledgeRetrievalService retrievalService;
    private final GraphQueryService graphQueryService;
    private final MetricQueryService metricQueryService;
    private final ConclusionService conclusionService;
    private final ReportGenerationService reportGenerationService;
    private final StressTestService stressTestService;
    private final Map<String, PlatformToolDefinition> definitions = new LinkedHashMap<>();

    public PlatformToolCatalog(KnowledgeRetrievalService retrievalService,
                               GraphQueryService graphQueryService,
                               MetricQueryService metricQueryService,
                               ConclusionService conclusionService,
                               ReportGenerationService reportGenerationService,
                               StressTestService stressTestService) {
        if (retrievalService == null || graphQueryService == null || metricQueryService == null
                || conclusionService == null || reportGenerationService == null || stressTestService == null) {
            throw new IllegalArgumentException("平台工具目录缺少依赖服务");
        }
        this.retrievalService = retrievalService;
        this.graphQueryService = graphQueryService;
        this.metricQueryService = metricQueryService;
        this.conclusionService = conclusionService;
        this.reportGenerationService = reportGenerationService;
        this.stressTestService = stressTestService;
        register(evidenceSearchDefinition());
        register(graphQueryDefinition());
        register(conclusionPersistDefinition());
        register(reportGenerateDefinition());
        register(jmeterStressTriggerDefinition());
    }

    public List<PlatformToolDefinition> definitions() {
        return List.copyOf(definitions.values());
    }

    public Optional<PlatformToolDefinition> find(String toolId) {
        if (toolId == null || toolId.isBlank()) {
            return Optional.empty();
        }
        return Optional.ofNullable(definitions.get(toolId.trim()));
    }

    /** 执行平台工具：未注册工具返回 TOOL_NOT_REGISTERED，参数与业务校验错误统一抛出结构化异常。 */
    public Object execute(String toolId, Map<String, Object> arguments, PlatformToolCall call) {
        if (toolId == null || toolId.isBlank()) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "平台工具标识不能为空",
                    Map.<String, Object>of("field", "toolId"));
        }
        if (call == null) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "平台工具调用缺少调用上下文",
                    Map.<String, Object>of("field", "call"));
        }
        PlatformToolDefinition definition = definitions.get(toolId.trim());
        if (definition == null) {
            throw new HarnessException(ErrorCode.TOOL_NOT_REGISTERED, "平台工具未注册: " + toolId,
                    Map.<String, Object>of("toolId", toolId));
        }
        Map<String, Object> safeArgs = arguments == null ? Map.of() : arguments;
        return definition.handler().execute(safeArgs, call);
    }

    public ConclusionService conclusionService() {
        return conclusionService;
    }

    public ReportGenerationService reportGenerationService() {
        return reportGenerationService;
    }

    public StressTestService stressTestService() {
        return stressTestService;
    }

    private void register(PlatformToolDefinition definition) {
        definitions.put(definition.toolId(), definition);
    }

    // ------------------------------------------------------------------ 工具定义

    private PlatformToolDefinition evidenceSearchDefinition() {
        Map<String, Object> properties = properties(
                "query", prop("string", "检索查询文本"),
                "classification", prop("string", "请求方密级上限：PUBLIC、INTERNAL、CONFIDENTIAL 或 SECRET，默认 INTERNAL"),
                "topK", prop("integer", "各来源召回条数上限，取值 1 到 20，默认 5"),
                "minSimilarity", prop("number", "向量召回最小相似度阈值，默认 0"),
                "includeVector", prop("boolean", "是否包含向量语义召回，默认 true"),
                "includeGraph", prop("boolean", "是否包含图谱检索，默认 true"),
                "includeMetric", prop("boolean", "是否包含指标聚合，指定 metricName 时自动开启"),
                "fromType", prop("string", "图谱路径起点实体类型"),
                "fromName", prop("string", "图谱路径起点实体名称"),
                "toType", prop("string", "图谱路径终点实体类型"),
                "toName", prop("string", "图谱路径终点实体名称"),
                "relationType", prop("string", "图谱路径关系类型过滤"),
                "maxDepth", prop("integer", "图谱路径最大跳数，取值 1 到 5，默认 3"),
                "metricName", prop("string", "指标名称，指定后启用指标聚合"),
                "from", prop("string", "指标查询起始时间，ISO-8601 格式（含）"),
                "to", prop("string", "指标查询结束时间，ISO-8601 格式（不含）"),
                "groupBy", arrayOf("string", "指标分组维度列表"),
                "filters", prop("object", "指标维度过滤条件键值表"));
        return new PlatformToolDefinition(
                TOOL_EVIDENCE_SEARCH,
                "证据检索",
                "统一检索知识向量、图谱与指标证据，返回带来源、片段、定位与可追溯元数据的证据引用列表",
                schema(properties, List.of("query")),
                PlatformRiskLevel.L0,
                "tenant",
                guardrails("none", "read_only", "tenant", "internal", "false", "auto", "full", "true", "false"),
                this::handleEvidenceSearch);
    }

    private PlatformToolDefinition graphQueryDefinition() {
        Map<String, Object> properties = properties(
                "keyword", prop("string", "节点关键字；未提供完整路径起止条件时按关键字检索实体节点"),
                "fromType", prop("string", "路径起点实体类型"),
                "fromName", prop("string", "路径起点实体名称"),
                "toType", prop("string", "路径终点实体类型"),
                "toName", prop("string", "路径终点实体名称"),
                "relationType", prop("string", "关系类型过滤"),
                "entityType", prop("string", "节点实体类型过滤"),
                "classification", prop("string", "密级上限，默认 INTERNAL"),
                "maxDepth", prop("integer", "路径最大跳数，取值 1 到 5，默认 3"),
                "topK", prop("integer", "返回数量上限，取值 1 到 50，默认 10"));
        return new PlatformToolDefinition(
                TOOL_GRAPH_QUERY,
                "图谱查询",
                "按起止实体与关系类型检索图谱关联路径，或按关键字检索图谱实体节点及其业务属性",
                schema(properties, List.of()),
                PlatformRiskLevel.L0,
                "tenant",
                guardrails("none", "read_only", "tenant", "internal", "false", "auto", "full", "true", "false"),
                this::handleGraphQuery);
    }

    private PlatformToolDefinition conclusionPersistDefinition() {
        Map<String, Object> properties = properties(
                "executionId", prop("string", "关联执行标识；未提供时取调用上下文中的执行标识"),
                "content", prop("string", "结论正文内容"),
                "evidenceIds", arrayOf("string", "结论引用的证据标识列表，至少一项"),
                "approvalStatus", prop("string", "审核状态，默认 PENDING_REVIEW"),
                "agentId", prop("string", "关联 Agent 标识；未提供时取调用上下文中的 Agent 标识"));
        return new PlatformToolDefinition(
                TOOL_CONCLUSION_PERSIST,
                "结论落库",
                "将 Agent 结论持久化并绑定执行标识、租户、Agent、证据标识列表与审核状态，支持按执行标识追溯证据",
                schema(properties, List.of("content", "evidenceIds")),
                PlatformRiskLevel.L1,
                "tenant",
                guardrails("write", "reversible", "tenant", "internal", "false", "auto", "full", "false", "false"),
                this::handleConclusionPersist);
    }

    private PlatformToolDefinition reportGenerateDefinition() {
        Map<String, Object> properties = properties(
                "title", prop("string", "报告标题"),
                "content", prop("string", "报告正文内容，支持 Markdown 文本"),
                "format", prop("string", "报告格式：markdown 或 json，默认 markdown"),
                "executionId", prop("string", "关联执行标识；未提供时取调用上下文中的执行标识"),
                "evidenceIds", arrayOf("string", "报告引用的证据标识列表"));
        return new PlatformToolDefinition(
                TOOL_REPORT_GENERATE,
                "报告生成",
                "将结论与证据渲染为 Markdown 或 JSON 报告写入对象存储，返回报告标识与可访问文件位置",
                schema(properties, List.of("title", "content")),
                PlatformRiskLevel.L1,
                "tenant",
                guardrails("write", "reversible", "tenant", "internal", "false", "auto", "full", "false", "false"),
                this::handleReportGenerate);
    }

    private PlatformToolDefinition jmeterStressTriggerDefinition() {
        Map<String, Object> properties = properties(
                "target", prop("string", "压测目标地址或服务标识"),
                "threads", prop("integer", "并发线程数，取值 1 到 500，默认 10"),
                "durationSeconds", prop("integer", "压测持续时长（秒），取值 1 到 3600，默认 60"),
                "rampUpSeconds", prop("integer", "加压爬坡时长（秒），取值 0 到 600，默认 5"),
                "executionId", prop("string", "关联执行标识；未提供时取调用上下文中的执行标识"));
        return new PlatformToolDefinition(
                TOOL_JMETER_STRESS_TRIGGER,
                "JMeter 压测触发",
                "提交 JMeter 压测任务并返回任务标识与状态，高风险操作需经人工审批后执行",
                schema(properties, List.of("target")),
                PlatformRiskLevel.L2,
                "tenant",
                guardrails("external_call", "hard_to_reverse", "tenant", "internal", "false", "required",
                        "full", "false", "true"),
                this::handleStressTrigger);
    }

    // ------------------------------------------------------------------ 工具处理实现

    private Object handleEvidenceSearch(Map<String, Object> args, PlatformToolCall call) {
        String tenantId = call.tenantId();
        String query = stringArg(args, "query");
        if (query == null) {
            throw validation("query", "证据检索缺少查询文本");
        }
        Classification classification = Classification.parse(args.get("classification"), Classification.INTERNAL);
        int topK = intArg(args, "topK", 5);
        if (topK < 1 || topK > 20) {
            throw validation("topK", "检索条数上限必须在 1 到 20 之间");
        }
        double minSimilarity = doubleArg(args, "minSimilarity", 0.0d);

        String fromType = stringArg(args, "fromType");
        String fromName = stringArg(args, "fromName");
        String toType = stringArg(args, "toType");
        String toName = stringArg(args, "toName");
        boolean hasFrom = fromType != null || fromName != null;
        boolean hasTo = toType != null || toName != null;
        if (hasFrom != hasTo) {
            throw validation(hasFrom ? "toName" : "fromName", "图谱路径查询需要同时提供起点与终点条件");
        }
        int maxDepth = intArg(args, "maxDepth", GraphPathQuery.DEFAULT_MAX_DEPTH);
        if (maxDepth < 1 || maxDepth > 5) {
            throw validation("maxDepth", "图谱路径最大跳数必须在 1 到 5 之间");
        }
        GraphPathQuery graphQuery = null;
        if (hasFrom) {
            graphQuery = GraphPathQuery.of(tenantId, fromType, fromName, toType, toName)
                    .withRelationType(stringArg(args, "relationType"))
                    .withMaxDepth(maxDepth)
                    .withMaxClassification(classification)
                    .withLimit(topK);
        }

        boolean includeVector = boolArg(args, "includeVector", true);
        boolean includeGraph = boolArg(args, "includeGraph", true);
        String metricName = stringArg(args, "metricName");
        Boolean includeMetricArg = optionalBoolArg(args, "includeMetric");
        boolean includeMetric = includeMetricArg != null ? includeMetricArg : metricName != null;
        MetricQuery metricQuery = null;
        if (metricName != null && includeMetric) {
            Instant from = instantArg(args, "from", "from");
            Instant to = instantArg(args, "to", "to");
            if (from == null || to == null) {
                throw validation(from == null ? "from" : "to", "指标查询需要提供起止时间");
            }
            metricQuery = new MetricQuery(tenantId, metricName, from, to,
                    stringListArg(args, "groupBy"), stringMapArg(args, "filters"));
        } else if (includeMetric) {
            throw validation("metricName", "启用指标聚合时需要提供指标名称");
        }

        RetrievalRequest request = RetrievalRequest.of(tenantId, query)
                .withClassification(classification)
                .withTopK(topK)
                .withMinSimilarity(minSimilarity)
                .withSources(includeVector, includeGraph, includeMetric);
        if (graphQuery != null && includeGraph) {
            request = request.withGraphQuery(graphQuery);
        }
        if (metricQuery != null && includeMetric) {
            request = request.withMetricQuery(metricQuery);
        }

        RetrievalResult result = retrievalService.retrieve(request);
        List<Map<String, Object>> evidenceList = new ArrayList<>();
        List<String> evidenceIds = new ArrayList<>();
        for (EvidenceReference evidence : result.evidences()) {
            evidenceList.add(evidenceMap(evidence));
            evidenceIds.add(evidence.evidenceId());
        }
        Map<String, Object> sources = new LinkedHashMap<>();
        sources.put("vector", result.vectorEvidences().size());
        sources.put("graph", result.graphEvidences().size());
        sources.put("metric", result.metricEvidences().size());

        Map<String, Object> response = new LinkedHashMap<>();
        response.put("tenantId", result.tenantId());
        response.put("query", result.query());
        response.put("classification", result.classification().name());
        response.put("evidence", List.copyOf(evidenceList));
        response.put("evidenceIds", List.copyOf(evidenceIds));
        response.put("count", evidenceList.size());
        response.put("sources", Collections.unmodifiableMap(sources));
        return Collections.unmodifiableMap(response);
    }

    private Object handleGraphQuery(Map<String, Object> args, PlatformToolCall call) {
        String tenantId = call.tenantId();
        Classification classification = Classification.parse(args.get("classification"), Classification.INTERNAL);
        int topK = intArg(args, "topK", 10);
        if (topK < 1 || topK > 50) {
            throw validation("topK", "返回数量上限必须在 1 到 50 之间");
        }
        int maxDepth = intArg(args, "maxDepth", GraphPathQuery.DEFAULT_MAX_DEPTH);
        if (maxDepth < 1 || maxDepth > 5) {
            throw validation("maxDepth", "路径最大跳数必须在 1 到 5 之间");
        }
        String keyword = stringArg(args, "keyword");
        String fromType = stringArg(args, "fromType");
        String fromName = stringArg(args, "fromName");
        String toType = stringArg(args, "toType");
        String toName = stringArg(args, "toName");
        boolean hasFrom = fromType != null || fromName != null;
        boolean hasTo = toType != null || toName != null;
        if (hasFrom && hasTo) {
            GraphPathQuery query = new GraphPathQuery(tenantId, fromType, fromName, toType, toName,
                    stringArg(args, "relationType"), maxDepth, classification, topK);
            List<GraphPath> paths = graphQueryService.findPaths(tenantId, query);
            List<Map<String, Object>> pathMaps = new ArrayList<>();
            for (GraphPath path : paths) {
                pathMaps.add(graphPathMap(path));
            }
            Map<String, Object> response = new LinkedHashMap<>();
            response.put("tenantId", tenantId);
            response.put("mode", "path");
            response.put("classification", classification.name());
            response.put("paths", List.copyOf(pathMaps));
            response.put("count", pathMaps.size());
            return Collections.unmodifiableMap(response);
        }
        if (hasFrom != hasTo) {
            throw validation(hasFrom ? "toName" : "fromName", "图谱路径查询需要同时提供起点与终点条件");
        }
        if (keyword == null) {
            throw validation("keyword", "图谱查询需要提供路径起止条件或节点关键字");
        }
        List<GraphNode> nodes = graphQueryService.searchNodes(tenantId, keyword,
                stringArg(args, "entityType"), classification, topK);
        List<Map<String, Object>> nodeMaps = new ArrayList<>();
        for (GraphNode node : nodes) {
            nodeMaps.add(graphNodeMap(node));
        }
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("tenantId", tenantId);
        response.put("mode", "node");
        response.put("classification", classification.name());
        response.put("keyword", keyword);
        response.put("nodes", List.copyOf(nodeMaps));
        response.put("count", nodeMaps.size());
        return Collections.unmodifiableMap(response);
    }

    private Object handleConclusionPersist(Map<String, Object> args, PlatformToolCall call) {
        String executionId = firstNonBlank(stringArg(args, "executionId"), call.executionId());
        if (executionId == null) {
            throw validation("executionId", "结论落库缺少执行标识");
        }
        String agentId = firstNonBlank(stringArg(args, "agentId"), call.agentId());
        if (agentId == null) {
            throw validation("agentId", "结论落库缺少 Agent 标识");
        }
        String content = stringArg(args, "content");
        if (content == null) {
            throw validation("content", "结论落库缺少结论内容");
        }
        List<String> evidenceIds = stringListArg(args, "evidenceIds");
        if (evidenceIds.isEmpty()) {
            throw validation("evidenceIds", "结论落库缺少证据标识列表");
        }
        ConclusionRecord record = conclusionService.persist(call.tenantId(), executionId, agentId, content,
                evidenceIds, stringArg(args, "approvalStatus"), call.traceId());
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("conclusionId", record.conclusionId());
        response.put("executionId", record.executionId());
        response.put("tenantId", record.tenantId());
        response.put("agentId", record.agentId());
        response.put("content", record.content());
        response.put("evidenceIds", record.evidenceIds());
        response.put("approvalStatus", record.approvalStatus());
        putIfNotNull(response, "traceId", record.traceId());
        response.put("createdAt", record.createdAt());
        return Collections.unmodifiableMap(response);
    }

    private Object handleReportGenerate(Map<String, Object> args, PlatformToolCall call) {
        String title = stringArg(args, "title");
        if (title == null) {
            throw validation("title", "报告生成缺少标题");
        }
        String content = stringArg(args, "content");
        if (content == null) {
            throw validation("content", "报告生成缺少报告内容");
        }
        String executionId = firstNonBlank(stringArg(args, "executionId"), call.executionId());
        ReportArtifact artifact = reportGenerationService.generate(call.tenantId(), title, content,
                stringArg(args, "format"), executionId, stringListArg(args, "evidenceIds"));
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("reportId", artifact.reportId());
        response.put("title", artifact.title());
        response.put("tenantId", artifact.tenantId());
        response.put("objectKey", artifact.objectKey());
        response.put("location", artifact.location());
        response.put("contentType", artifact.contentType());
        response.put("sizeBytes", artifact.sizeBytes());
        putIfNotNull(response, "executionId", artifact.executionId());
        response.put("createdAt", artifact.createdAt());
        return Collections.unmodifiableMap(response);
    }

    private Object handleStressTrigger(Map<String, Object> args, PlatformToolCall call) {
        String target = stringArg(args, "target");
        if (target == null) {
            throw validation("target", "压测触发缺少目标地址");
        }
        int threads = intArg(args, "threads", 10);
        if (threads < 1 || threads > 500) {
            throw validation("threads", "并发线程数必须在 1 到 500 之间");
        }
        int durationSeconds = intArg(args, "durationSeconds", 60);
        if (durationSeconds < 1 || durationSeconds > 3600) {
            throw validation("durationSeconds", "压测时长必须在 1 到 3600 秒之间");
        }
        int rampUpSeconds = intArg(args, "rampUpSeconds", 5);
        if (rampUpSeconds < 0 || rampUpSeconds > 600) {
            throw validation("rampUpSeconds", "加压时长必须在 0 到 600 秒之间");
        }
        String executionId = firstNonBlank(stringArg(args, "executionId"), call.executionId());
        StressTestJob job = stressTestService.trigger(call.tenantId(), target, threads, durationSeconds,
                rampUpSeconds, executionId, call.agentId(), call.traceId());
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("jobId", job.jobId());
        response.put("status", job.status());
        response.put("tenantId", job.tenantId());
        response.put("target", job.target());
        response.put("threads", job.threads());
        response.put("durationSeconds", job.durationSeconds());
        response.put("rampUpSeconds", job.rampUpSeconds());
        putIfNotNull(response, "executionId", job.executionId());
        putIfNotNull(response, "agentId", job.agentId());
        response.put("createdAt", job.createdAt());
        return Collections.unmodifiableMap(response);
    }

    // ------------------------------------------------------------------ 结构映射辅助

    private static Map<String, Object> evidenceMap(EvidenceReference evidence) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("evidenceId", evidence.evidenceId());
        map.put("type", evidence.type());
        putIfNotNull(map, "source", evidence.source());
        putIfNotNull(map, "snippet", evidence.snippet());
        putIfNotNull(map, "locator", evidence.locator());
        putIfNotNull(map, "similarity", evidence.similarity());
        putIfNotNull(map, "confidence", evidence.confidence());
        map.put("metadata", evidence.metadata());
        return Collections.unmodifiableMap(map);
    }

    private static Map<String, Object> graphPathMap(GraphPath path) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("summary", path.describe());
        map.put("confidence", path.confidence());
        map.put("nodes", path.nodes().stream().map(PlatformToolCatalog::graphNodeMap).toList());
        map.put("edges", path.edges().stream().map(PlatformToolCatalog::graphEdgeMap).toList());
        return Collections.unmodifiableMap(map);
    }

    private static Map<String, Object> graphNodeMap(GraphNode node) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("id", node.id());
        putIfNotNull(map, "tenantId", node.tenantId());
        putIfNotNull(map, "documentId", node.documentId());
        map.put("type", node.type());
        map.put("name", node.name());
        map.put("classification", node.classification().name());
        map.put("properties", node.properties());
        return Collections.unmodifiableMap(map);
    }

    private static Map<String, Object> graphEdgeMap(GraphEdge edge) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("id", edge.id());
        putIfNotNull(map, "documentId", edge.documentId());
        map.put("type", edge.type());
        map.put("fromId", edge.fromId());
        map.put("toId", edge.toId());
        map.put("classification", edge.classification().name());
        map.put("properties", edge.properties());
        return Collections.unmodifiableMap(map);
    }

    // ------------------------------------------------------------------ 参数模式与护栏辅助

    private static Map<String, Object> schema(Map<String, Object> properties, List<String> required) {
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");
        schema.put("properties", properties);
        schema.put("required", List.copyOf(required));
        return Collections.unmodifiableMap(schema);
    }

    private static Map<String, Object> properties(Object... pairs) {
        Map<String, Object> props = new LinkedHashMap<>();
        for (int i = 0; i + 1 < pairs.length; i += 2) {
            props.put((String) pairs[i], pairs[i + 1]);
        }
        return Collections.unmodifiableMap(props);
    }

    private static Map<String, Object> prop(String type, String description) {
        Map<String, Object> prop = new LinkedHashMap<>();
        prop.put("type", type);
        prop.put("description", description);
        return Collections.unmodifiableMap(prop);
    }

    private static Map<String, Object> arrayOf(String itemType, String description) {
        Map<String, Object> prop = new LinkedHashMap<>();
        prop.put("type", "array");
        prop.put("description", description);
        Map<String, Object> items = new LinkedHashMap<>();
        items.put("type", itemType);
        prop.put("items", Collections.unmodifiableMap(items));
        return Collections.unmodifiableMap(prop);
    }

    private static Map<String, String> guardrails(String sideEffect, String reversibility, String blastRadius,
                                                  String dataClass, String requiresTicket, String approvalMode,
                                                  String auditLevel, String idempotent, String networkAccess) {
        Map<String, String> map = new LinkedHashMap<>();
        map.put("side_effect", sideEffect);
        map.put("reversibility", reversibility);
        map.put("blast_radius", blastRadius);
        map.put("data_class", dataClass);
        map.put("requires_ticket", requiresTicket);
        map.put("approval_mode", approvalMode);
        map.put("audit_level", auditLevel);
        map.put("idempotent", idempotent);
        map.put("network_access", networkAccess);
        return Collections.unmodifiableMap(map);
    }

    // ------------------------------------------------------------------ 参数解析辅助

    private static String stringArg(Map<String, Object> args, String key) {
        Object value = args.get(key);
        if (value == null) {
            return null;
        }
        String text = String.valueOf(value).trim();
        return text.isEmpty() ? null : text;
    }

    private static String firstNonBlank(String first, String second) {
        if (first != null && !first.isBlank()) {
            return first;
        }
        if (second != null && !second.isBlank()) {
            return second.trim();
        }
        return null;
    }

    private static int intArg(Map<String, Object> args, String key, int defaultValue) {
        Object value = args.get(key);
        if (value == null) {
            return defaultValue;
        }
        if (value instanceof Number number) {
            return number.intValue();
        }
        String text = String.valueOf(value).trim();
        if (text.isEmpty()) {
            return defaultValue;
        }
        try {
            return Integer.parseInt(text);
        } catch (NumberFormatException ex) {
            throw validation(key, "参数必须为整数: " + key);
        }
    }

    private static double doubleArg(Map<String, Object> args, String key, double defaultValue) {
        Object value = args.get(key);
        if (value == null) {
            return defaultValue;
        }
        if (value instanceof Number number) {
            return number.doubleValue();
        }
        String text = String.valueOf(value).trim();
        if (text.isEmpty()) {
            return defaultValue;
        }
        try {
            return Double.parseDouble(text);
        } catch (NumberFormatException ex) {
            throw validation(key, "参数必须为数值: " + key);
        }
    }

    private static boolean boolArg(Map<String, Object> args, String key, boolean defaultValue) {
        Boolean value = optionalBoolArg(args, key);
        return value == null ? defaultValue : value;
    }

    private static Boolean optionalBoolArg(Map<String, Object> args, String key) {
        Object value = args.get(key);
        if (value == null) {
            return null;
        }
        if (value instanceof Boolean booleanValue) {
            return booleanValue;
        }
        String text = String.valueOf(value).trim();
        if (text.isEmpty()) {
            return null;
        }
        if ("true".equalsIgnoreCase(text)) {
            return Boolean.TRUE;
        }
        if ("false".equalsIgnoreCase(text)) {
            return Boolean.FALSE;
        }
        throw validation(key, "参数必须为布尔值: " + key);
    }

    private static List<String> stringListArg(Map<String, Object> args, String key) {
        Object value = args.get(key);
        if (value == null) {
            return List.of();
        }
        List<String> result = new ArrayList<>();
        if (value instanceof Iterable<?> iterable) {
            for (Object item : iterable) {
                if (item != null) {
                    String text = String.valueOf(item).trim();
                    if (!text.isEmpty()) {
                        result.add(text);
                    }
                }
            }
            return List.copyOf(result);
        }
        String text = String.valueOf(value).trim();
        if (text.isEmpty()) {
            return List.of();
        }
        if (text.contains(",")) {
            for (String part : text.split(",")) {
                String trimmed = part.trim();
                if (!trimmed.isEmpty()) {
                    result.add(trimmed);
                }
            }
            return List.copyOf(result);
        }
        return List.of(text);
    }

    private static Map<String, String> stringMapArg(Map<String, Object> args, String key) {
        Object value = args.get(key);
        if (!(value instanceof Map<?, ?> map)) {
            return Map.of();
        }
        Map<String, String> result = new LinkedHashMap<>();
        map.forEach((entryKey, entryValue) -> {
            if (entryKey != null && entryValue != null) {
                String keyText = String.valueOf(entryKey).trim();
                String valueText = String.valueOf(entryValue).trim();
                if (!keyText.isEmpty() && !valueText.isEmpty()) {
                    result.put(keyText, valueText);
                }
            }
        });
        return Collections.unmodifiableMap(result);
    }

    private static Instant instantArg(Map<String, Object> args, String key, String field) {
        Object value = args.get(key);
        if (value == null) {
            return null;
        }
        if (value instanceof Instant instant) {
            return instant;
        }
        if (value instanceof Number number) {
            return Instant.ofEpochMilli(number.longValue());
        }
        String text = String.valueOf(value).trim();
        if (text.isEmpty()) {
            return null;
        }
        try {
            return Instant.parse(text);
        } catch (DateTimeParseException ex) {
            throw validation(field, "时间参数必须为 ISO-8601 格式: " + key);
        }
    }

    private static void putIfNotNull(Map<String, Object> map, String key, Object value) {
        if (value != null) {
            map.put(key, value);
        }
    }

    private static HarnessException validation(String field, String message) {
        return new HarnessException(ErrorCode.VALIDATION_ERROR, message, Map.<String, Object>of("field", field));
    }
}
