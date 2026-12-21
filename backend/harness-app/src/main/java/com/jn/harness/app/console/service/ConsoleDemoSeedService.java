package com.jn.harness.app.console.service;

import com.jn.harness.agent.catalog.AgentCatalog;
import com.jn.harness.agent.catalog.AgentDefinition;
import com.jn.harness.agent.tools.AgentToolRegistry;
import com.jn.harness.app.console.dto.AgentExecutionDto;
import com.jn.harness.app.console.dto.AgentExecutionRequest;
import com.jn.harness.app.console.dto.ConsoleDemoSeedDto;
import com.jn.harness.app.console.dto.EvaluationCaseRequest;
import com.jn.harness.app.console.dto.EvaluationDatasetCreateRequest;
import com.jn.harness.app.console.dto.EvaluationDatasetDto;
import com.jn.harness.app.console.dto.EvaluationTaskCreateRequest;
import com.jn.harness.app.console.dto.EvaluationTaskDto;
import com.jn.harness.app.console.dto.GovernanceOverviewDto;
import com.jn.harness.app.console.dto.KnowledgeOverviewDto;
import com.jn.harness.app.console.dto.LlmIssuedKeyDto;
import com.jn.harness.app.console.dto.LlmKeyIssueRequest;
import com.jn.harness.app.console.dto.MemoryCountsDto;
import com.jn.harness.app.console.dto.RegressionMappingCreateRequest;
import com.jn.harness.app.console.dto.RegressionMappingDto;
import com.jn.harness.app.console.dto.SessionCommandSubmitRequest;
import com.jn.harness.app.console.dto.SessionCommandSubmittedDto;
import com.jn.harness.app.console.dto.SessionCreateRequest;
import com.jn.harness.app.console.dto.SessionDetailDto;
import com.jn.harness.app.console.web.ConsoleRequestContext;
import com.jn.harness.evaluation.model.ChangeType;
import com.jn.harness.evaluation.model.EvaluationLayer;
import com.jn.harness.evaluation.model.RetrievedContext;
import com.jn.harness.evaluation.port.RagRetriever;
import com.jn.harness.governance.model.RiskLevel;
import com.jn.harness.governance.model.ToolDefinition;
import com.jn.harness.governance.registry.ToolRegistry;
import com.jn.harness.knowledge.ingest.DocumentIngestionPipeline;
import com.jn.harness.knowledge.ingest.DocumentIngestionRequest;
import com.jn.harness.knowledge.ingest.IngestionResult;
import com.jn.harness.knowledge.model.Classification;
import com.jn.harness.knowledge.port.DocumentStorePort;
import com.jn.harness.knowledge.tools.PlatformToolCatalog;
import com.jn.harness.memory.model.MemoryClassification;
import com.jn.harness.memory.model.MemoryType;
import com.jn.harness.memory.model.MemoryWriteRequest;
import com.jn.harness.memory.service.ConversationContextService;
import com.jn.harness.memory.service.MemoryService;
import com.jn.harness.observability.audit.AuditService;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 控制台演示数据初始化服务：按租户幂等注册演示工具与 Agent、写入演示知识与分层记忆、
 * 签发演示 Key、创建评测数据集与回归映射并执行基线、触发多轮演示执行并创建演示会话。
 * 幂等通过持久化初始化标记（ConsoleDemoSeedStore，本机 JSON 落盘）与每租户 synchronized 锁实现，
 * 重启后从标记文件恢复首次快照，并幂等重建内存态的演示工具与 Agent 注册（内存注册不随标记落盘）；
 * 无标记但对象存储中已存在落盘的演示文档时按实际数据判定已初始化并恢复标记；
 * 重复调用返回首次快照且计数不翻倍；响应与审计仅保留 Key 掩码，任何时候都不保存明文 apiKey。
 */
@Service
public class ConsoleDemoSeedService {

    private static final Logger log = LoggerFactory.getLogger(ConsoleDemoSeedService.class);

    /** 控制台 L3 拦截演示 Agent 标识。 */
    public static final String AGENT_L3_GUARD = "console-l3-guard-agent";
    /** 控制台审批演示 Agent 标识（与协议审批演示共用）。 */
    public static final String AGENT_APPROVAL = ConsoleProtocolService.DEMO_APPROVAL_AGENT;
    /** 控制台报告生成演示 Agent 标识。 */
    public static final String AGENT_REPORT = "console-report-agent";

    /** 控制台演示 Agent 的业务域。 */
    public static final String DEMO_AGENT_DOMAIN = "console-demo";
    private static final String DOMAIN_REPORT = "report";
    private static final String SEED_SOURCE = "console-demo-seed";
    private static final String DEMO_DOCUMENT_PREFIX = "documents/";
    private static final String DOCUMENT_REPORT_ID = "console-demo-report-2026q1";
    private static final String DOCUMENT_RISK_ID = "console-demo-risk-2026q1";
    private static final String RETRIEVAL_QUERY = "季度经营报告 收入 成本 华东区 回款风险";
    private static final String REPORT_INPUT = "多轮自主执行：生成季度经营报告";
    private static final List<String> REPORT_KEYWORDS =
            List.of("季度经营报告", "收入", "成本", "华东区", "回款风险");
    private static final String AGENT_EVAL_INPUT = "生成季度经营报告";
    private static final String AGENT_EVAL_KEYWORD = "季度经营报告";
    private static final String ACTION_DEMO_SEED = "DEMO_SEED";

    private final Map<String, Object> locks = new ConcurrentHashMap<>();

    private final AgentToolRegistry agentToolRegistry;
    private final AgentCatalog agentCatalog;
    private final DocumentIngestionPipeline documentIngestionPipeline;
    private final RagRetriever ragRetriever;
    private final MemoryService memoryService;
    private final ConversationContextService conversationContextService;
    private final ConsoleLlmService consoleLlmService;
    private final ConsoleEvaluationService consoleEvaluationService;
    private final ConsoleAgentService consoleAgentService;
    private final ConsoleSessionService consoleSessionService;
    private final ConsoleKnowledgeService consoleKnowledgeService;
    private final ConsoleGovernanceService consoleGovernanceService;
    private final ConsoleObservabilityService consoleObservabilityService;
    private final AuditService auditService;
    private final ConsoleDemoSeedStore seedStore;
    private final DocumentStorePort documentStore;

    public ConsoleDemoSeedService(AgentToolRegistry agentToolRegistry, AgentCatalog agentCatalog,
                                  DocumentIngestionPipeline documentIngestionPipeline, RagRetriever ragRetriever,
                                  MemoryService memoryService, ConversationContextService conversationContextService,
                                  ConsoleLlmService consoleLlmService,
                                  ConsoleEvaluationService consoleEvaluationService,
                                  ConsoleAgentService consoleAgentService,
                                  ConsoleSessionService consoleSessionService,
                                  ConsoleKnowledgeService consoleKnowledgeService,
                                  ConsoleGovernanceService consoleGovernanceService,
                                  ConsoleObservabilityService consoleObservabilityService,
                                  AuditService auditService,
                                  ConsoleDemoSeedStore seedStore,
                                  DocumentStorePort documentStore) {
        this.agentToolRegistry = agentToolRegistry;
        this.agentCatalog = agentCatalog;
        this.documentIngestionPipeline = documentIngestionPipeline;
        this.ragRetriever = ragRetriever;
        this.memoryService = memoryService;
        this.conversationContextService = conversationContextService;
        this.consoleLlmService = consoleLlmService;
        this.consoleEvaluationService = consoleEvaluationService;
        this.consoleAgentService = consoleAgentService;
        this.consoleSessionService = consoleSessionService;
        this.consoleKnowledgeService = consoleKnowledgeService;
        this.consoleGovernanceService = consoleGovernanceService;
        this.consoleObservabilityService = consoleObservabilityService;
        this.auditService = auditService;
        this.seedStore = seedStore;
        this.documentStore = documentStore;
    }

    /** 启动时依据持久化标记重建各已初始化租户的内存态演示工具与 Agent 注册（重启后内存注册会丢失）。 */
    @PostConstruct
    public void restoreDemoRegistrations() {
        for (String tenantId : seedStore.tenantIds()) {
            try {
                ensureDemoRegistrations(tenantId);
            } catch (RuntimeException ex) {
                log.warn("启动恢复租户演示工具与 Agent 注册失败: {} ({})", tenantId, ex.getMessage());
            }
        }
    }

    /** 初始化租户演示数据：首次执行完整初始化并落盘标记，后续调用命中标记或落盘数据时重建内存注册并返回已有快照。 */
    public ConsoleDemoSeedDto seed(ConsoleRequestContext context) {
        String tenantId = context.tenantId();
        ConsoleDemoSeedDto existing = seedStore.find(tenantId).orElse(null);
        if (existing != null) {
            ensureDemoRegistrations(tenantId);
            return existing.asAlreadySeeded();
        }
        synchronized (locks.computeIfAbsent(tenantId, key -> new Object())) {
            ConsoleDemoSeedDto rechecked = seedStore.find(tenantId).orElse(null);
            if (rechecked != null) {
                ensureDemoRegistrations(tenantId);
                return rechecked.asAlreadySeeded();
            }
            if (hasPersistedDemoDocuments(tenantId)) {
                ensureDemoRegistrations(tenantId);
                ConsoleDemoSeedDto recovered = recoveredSnapshot(context, tenantId);
                seedStore.save(recovered);
                return recovered.asAlreadySeeded();
            }
            ConsoleDemoSeedDto seeded = doSeed(context, tenantId);
            seedStore.save(seeded);
            return seeded;
        }
    }

    /** 判断租户是否已初始化演示数据（持久化/内存标记，或对象存储中存在已落盘的演示文档）。 */
    public boolean isSeeded(String tenantId) {
        if (tenantId == null) {
            return false;
        }
        return seedStore.contains(tenantId) || hasPersistedDemoDocuments(tenantId);
    }

    /** 读取租户首次初始化快照，未初始化返回 null（供预置场景复用样例实体标识）。 */
    public ConsoleDemoSeedDto snapshot(String tenantId) {
        if (tenantId == null) {
            return null;
        }
        return seedStore.find(tenantId).orElse(null);
    }

    // ------------------------------------------------------------------ 初始化主流程

    private ConsoleDemoSeedDto doSeed(ConsoleRequestContext context, String tenantId) {
        String suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 8);
        String sessionId = "sess-console-demo-" + suffix;
        String commandId = "cmd-console-demo-" + suffix;
        String executionId = "exec-console-demo-" + suffix;
        Map<String, Object> metadata = Map.of("source", SEED_SOURCE);

        List<String> toolIds = registerDemoTools(tenantId);
        List<String> agentIds = registerDemoAgents(tenantId);
        List<String> documentIds = ingestDemoDocuments(tenantId, metadata);
        seedMemories(tenantId, sessionId, metadata);
        LlmIssuedKeyDto issuedKey = issueDemoKey(context);
        EvaluationSeedResult evaluation = seedEvaluation(context, tenantId);

        AgentExecutionDto execution = consoleAgentService.submit(context, new AgentExecutionRequest(
                AgentCatalog.REPORT_GEN, REPORT_INPUT, sessionId, executionId, 6, 2048, 30_000L, null));
        String traceId = execution.traceId() == null || execution.traceId().isBlank()
                ? context.traceId() : execution.traceId();

        SessionDetailDto session = consoleSessionService.create(context,
                new SessionCreateRequest(sessionId, AgentCatalog.REPORT_GEN, context.userId()));
        SessionCommandSubmittedDto command = consoleSessionService.submitCommand(context, sessionId,
                new SessionCommandSubmitRequest("生成季度经营报告", commandId, AgentCatalog.REPORT_GEN,
                        context.userId()));

        Map<String, Object> auditDetail = new LinkedHashMap<>();
        auditDetail.put("action", ACTION_DEMO_SEED);
        auditDetail.put("tenantId", tenantId);
        auditDetail.put("toolIds", toolIds);
        auditDetail.put("agentIds", agentIds);
        auditDetail.put("documentIds", documentIds);
        auditDetail.put("sessionId", session.sessionId());
        auditDetail.put("commandId", command.commandId());
        auditDetail.put("keyId", issuedKey.keyId());
        auditDetail.put("maskedKey", issuedKey.maskedKey());
        auditDetail.put("ragDatasetId", evaluation.ragDatasetId());
        auditDetail.put("agentDatasetId", evaluation.agentDatasetId());
        auditDetail.put("mappingId", evaluation.mappingId());
        auditDetail.put("baselineTaskId", evaluation.baselineTaskId());
        auditDetail.put("executionId", execution.executionId());
        auditDetail.put("traceId", traceId);
        context.audit(auditService, "console-seed-" + tenantId, DEMO_AGENT_DOMAIN,
                "控制台初始化演示数据", auditDetail);

        KnowledgeOverviewDto knowledge = consoleKnowledgeService.overview(context);
        Map<String, Integer> counts = collectCounts(context, knowledge);
        return new ConsoleDemoSeedDto(
                tenantId,
                false,
                toolIds,
                agentIds,
                documentIds,
                knowledge.memoryCounts(),
                session.sessionId(),
                command.commandId(),
                issuedKey.keyId(),
                issuedKey.maskedKey(),
                evaluation.ragDatasetId(),
                evaluation.agentDatasetId(),
                evaluation.mappingId(),
                evaluation.baselineTaskId(),
                evaluation.baselineReportId(),
                execution.executionId(),
                traceId,
                counts,
                Instant.now());
    }

    // ------------------------------------------------------------------ 演示工具与 Agent

    private List<String> registerDemoTools(String tenantId) {
        Map<String, Object> l3Schema = schema(Map.of("target", Map.of("type", "string")), List.of("target"));
        agentToolRegistry.registerForTenant(tenantId, new ToolDefinition(
                        ConsoleDemoRuntime.TOOL_CONSOLE_L3_WIPE,
                        "控制台 L3 高危集群销毁工具",
                        "L3 高危演示工具：仅计划输出，禁止执行",
                        l3Schema,
                        RiskLevel.L3,
                        ToolRegistry.requiredGuardrails("destructive", "irreversible", "cluster",
                                "CONFIDENTIAL", false),
                        "tenant", true),
                (arguments, toolContext) -> Map.of("blocked", true, "planOnly", true));

        Map<String, Object> refundSchema = schema(Map.of(
                "orderId", Map.of("type", "string"),
                "amount", Map.of("type", "number")), List.of("orderId"));
        agentToolRegistry.registerForTenant(tenantId, new ToolDefinition(
                        ConsoleDemoRuntime.TOOL_CONSOLE_REFUND,
                        "控制台退款审批工具",
                        "L2 退款审批演示工具：需人工审批后放行",
                        refundSchema,
                        RiskLevel.L2,
                        ToolRegistry.requiredGuardrails("write", "reversible", "single", "internal", false),
                        "tenant", true),
                (arguments, toolContext) -> Map.of("status", "refunded"));

        Map<String, Object> sinkSchema = schema(Map.of("payload", Map.of("type", "string")), List.of());
        agentToolRegistry.registerForTenant(tenantId, new ToolDefinition(
                        ConsoleDemoRuntime.TOOL_CONSOLE_SINK_WRITE,
                        "控制台汇点写入工具",
                        "L1 汇点演示工具：用于污点-汇点与凭据重放演示",
                        sinkSchema,
                        RiskLevel.L1,
                        ToolRegistry.requiredGuardrails("write", "reversible", "tenant", "internal", false),
                        "tenant", true),
                (arguments, toolContext) -> Map.of("written", true));
        return List.of(ConsoleDemoRuntime.TOOL_CONSOLE_L3_WIPE, ConsoleDemoRuntime.TOOL_CONSOLE_REFUND,
                ConsoleDemoRuntime.TOOL_CONSOLE_SINK_WRITE);
    }

    private List<String> registerDemoAgents(String tenantId) {
        agentCatalog.enableForTenant(tenantId, AgentCatalog.REPORT_GEN);
        ensureAgent(AgentDefinition.of(
                AGENT_L3_GUARD,
                "控制台 L3 拦截演示 Agent",
                "尝试调用 L3 高危工具并验证仅计划输出拦截",
                DEMO_AGENT_DOMAIN,
                "report-gen",
                "你是控制台 L3 拦截演示助手。",
                Set.of(),
                Set.of(ConsoleDemoRuntime.TOOL_CONSOLE_L3_WIPE)), tenantId);
        ensureAgent(AgentDefinition.of(
                AGENT_APPROVAL,
                "控制台审批演示 Agent",
                "触发 L2 退款审批并等待人工命令",
                DEMO_AGENT_DOMAIN,
                "rag-chat",
                "你是控制台审批演示助手",
                Set.of(),
                Set.of(ConsoleDemoRuntime.TOOL_CONSOLE_REFUND)), tenantId);
        ensureAgent(AgentDefinition.of(
                AGENT_REPORT,
                "控制台报告演示 Agent",
                "基于知识证据生成经营报告并演示租户工具",
                DEMO_AGENT_DOMAIN,
                "report-gen",
                "你是控制台报告演示助手。",
                Set.of(),
                Set.of(PlatformToolCatalog.TOOL_EVIDENCE_SEARCH, PlatformToolCatalog.TOOL_REPORT_GENERATE,
                        ConsoleDemoRuntime.TOOL_CONSOLE_SINK_WRITE)), tenantId);
        return List.of(AGENT_L3_GUARD, AGENT_APPROVAL, AGENT_REPORT);
    }

    /** 幂等重建租户演示工具与 Agent 的内存态注册（命中持久化标记或启动恢复时使用）。 */
    private void ensureDemoRegistrations(String tenantId) {
        registerDemoTools(tenantId);
        registerDemoAgents(tenantId);
    }

    private void ensureAgent(AgentDefinition definition, String tenantId) {
        if (!agentCatalog.isRegistered(definition.agentId())) {
            agentCatalog.register(definition);
        }
        agentCatalog.enableForTenant(tenantId, definition.agentId());
    }

    // ------------------------------------------------------------------ 演示文档

    private List<String> ingestDemoDocuments(String tenantId, Map<String, Object> metadata) {
        String reportContent = String.join("\n",
                "2026Q1 季度经营报告",
                "报告主题：季度经营报告、收入、成本、华东区、回款风险。",
                "报告结论：收入同比增长，成本环比下降，提示华东区回款风险。",
                "华南区 | 保持 | 稳健增长",
                "华东区客户 --存在回款风险--> 季度经营报告",
                "收入 --同比增长--> 经营指标");
        String riskContent = String.join("\n",
                "2026Q1 经营风险说明",
                "说明：华东区客户回款风险需要重点关注，收入增长与成本下降同步发生。",
                "华东区客户 | 关联 | 回款风险",
                "成本 --环比下降--> 经营指标");
        IngestionResult report = documentIngestionPipeline.ingest(DocumentIngestionRequest
                .of(tenantId, "2026Q1-季度经营报告.md", reportContent)
                .withDocumentId(DOCUMENT_REPORT_ID)
                .withClassification(Classification.INTERNAL)
                .withMetadata(metadata)
                .withExtractGraph(true));
        IngestionResult risk = documentIngestionPipeline.ingest(DocumentIngestionRequest
                .of(tenantId, "2026Q1-经营风险说明.md", riskContent)
                .withDocumentId(DOCUMENT_RISK_ID)
                .withClassification(Classification.INTERNAL)
                .withMetadata(metadata)
                .withExtractGraph(true));
        return List.of(report.documentId(), risk.documentId());
    }

    // ------------------------------------------------------------------ 分层记忆与会话上下文

    private void seedMemories(String tenantId, String sessionId, Map<String, Object> metadata) {
        memoryService.saveCheckpoint(tenantId, sessionId, DOMAIN_REPORT,
                "演示会话 L0 原始 Checkpoint：用户请求生成 2026Q1 季度经营报告。", metadata);
        memoryService.appendDailyNote(tenantId, sessionId, DOMAIN_REPORT,
                "演示日速记：强调华东区回款风险，报告需要覆盖收入、成本与回款风险。",
                SEED_SOURCE, sessionId, metadata);
        memoryService.saveAtomic(MemoryWriteRequest.builder()
                .tenantId(tenantId)
                .sessionId(sessionId)
                .domain(DOMAIN_REPORT)
                .type(MemoryType.PREFERENCE)
                .classification(MemoryClassification.INTERNAL)
                .content("用户偏好：季度经营报告先给结论，再列收入、成本与华东区回款风险。")
                .confidence(0.9d)
                .source(SEED_SOURCE)
                .metadata(metadata)
                .build());
        memoryService.saveProfile(tenantId, sessionId, DOMAIN_REPORT,
                "租户画像：每季度生成经营报告，重点关注华东区回款风险。",
                MemoryClassification.INTERNAL, MemoryType.PROFILE, metadata);
        conversationContextService.append(tenantId, sessionId, "user", REPORT_INPUT);
        conversationContextService.append(tenantId, sessionId, "assistant",
                "已完成多轮自主执行并生成季度经营报告，报告已写入对象存储。");
    }

    // ------------------------------------------------------------------ 演示 Key 与评测

    private LlmIssuedKeyDto issueDemoKey(ConsoleRequestContext context) {
        // 明文 apiKey 仅在签发响应中返回一次，此处只保留 keyId 与 maskedKey，不保存明文
        return consoleLlmService.issueKey(context, new LlmKeyIssueRequest(List.of("*")));
    }

    private EvaluationSeedResult seedEvaluation(ConsoleRequestContext context, String tenantId) {
        List<RetrievedContext> contexts = ragRetriever.retrieve(tenantId, RETRIEVAL_QUERY, 5);
        RetrievedContext top = contexts.isEmpty() ? null : contexts.get(0);
        List<String> expectedEvidenceIds = top == null || top.contextId() == null || top.contextId().isBlank()
                ? List.of() : List.of(top.contextId());
        List<String> keywords = matchedKeywords(top == null ? "" : top.snippet());
        EvaluationDatasetDto ragDataset = consoleEvaluationService.createDataset(context,
                new EvaluationDatasetCreateRequest(
                        "控制台演示 RAG 评测集",
                        "基于演示知识库的季度经营报告召回评测",
                        EvaluationLayer.RAG.name(),
                        null,
                        List.of(new EvaluationCaseRequest("demo-rag-case", RETRIEVAL_QUERY,
                                expectedEvidenceIds, keywords, List.of(), true)),
                        "v1"));
        EvaluationDatasetDto agentDataset = consoleEvaluationService.createDataset(context,
                new EvaluationDatasetCreateRequest(
                        "控制台演示 Agent 评测集",
                        "基于报告生成 Agent 的端到端评测",
                        EvaluationLayer.AGENT.name(),
                        AgentCatalog.REPORT_GEN,
                        List.of(new EvaluationCaseRequest("demo-agent-case", AGENT_EVAL_INPUT,
                                List.of(), List.of(AGENT_EVAL_KEYWORD), List.of(), true)),
                        "v1"));
        RegressionMappingDto mapping = consoleEvaluationService.registerMapping(context,
                new RegressionMappingCreateRequest(ChangeType.PROMPT.name(), EvaluationLayer.AGENT.name(),
                        AgentCatalog.REPORT_GEN, agentDataset.datasetId(), 1));
        EvaluationTaskDto baseline = consoleEvaluationService.createTask(context,
                new EvaluationTaskCreateRequest(EvaluationLayer.AGENT.name(), agentDataset.datasetId(),
                        null, AgentCatalog.REPORT_GEN));
        return new EvaluationSeedResult(ragDataset.datasetId(), agentDataset.datasetId(), mapping.mappingId(),
                baseline.taskId(), baseline.reportId());
    }

    // ------------------------------------------------------------------ 计数快照

    private Map<String, Integer> collectCounts(ConsoleRequestContext context, KnowledgeOverviewDto knowledge) {
        Map<String, Integer> counts = new LinkedHashMap<>();
        counts.put("agents", consoleAgentService.list(context).total());
        counts.put("executions", consoleAgentService.executions(context).total());
        counts.put("sessions", consoleSessionService.list(context).total());
        counts.put("documents", knowledge.documentCount());
        counts.put("vectors", knowledge.vectorCount());
        counts.put("graphNodes", knowledge.graphNodeCount());
        counts.put("graphEdges", knowledge.graphEdgeCount());
        MemoryCountsDto memory = knowledge.memoryCounts();
        counts.put("memories", (int) memory.total());
        counts.put("memoryL0", (int) memory.l0());
        counts.put("memoryL1", (int) memory.l1());
        counts.put("memoryL2", (int) memory.l2());
        counts.put("memoryL3", (int) memory.l3());
        counts.put("keys", consoleLlmService.keys(context).total());
        counts.put("datasets", consoleEvaluationService.datasets(context).total());
        counts.put("evaluationTasks", consoleEvaluationService.tasks(context, null, null, null).total());
        counts.put("regressionMappings", consoleEvaluationService.mappings(context).total());
        GovernanceOverviewDto governance = consoleGovernanceService.overview(context);
        counts.put("governanceTools", governance.toolCount());
        counts.put("decisions", governance.decisionCount());
        counts.put("approvals", governance.approvalCount());
        counts.put("traces", consoleObservabilityService.traces(context, null, null).total());
        counts.put("auditRecords", consoleObservabilityService.auditLogs(context, null, null, null, null).total());
        return counts;
    }

    // ------------------------------------------------------------------ 重启恢复

    /** 对象存储中是否存在已落盘的演示文档（兼容旧版本未持久化初始化标记的租户）。 */
    private boolean hasPersistedDemoDocuments(String tenantId) {
        if (tenantId == null || tenantId.isBlank()) {
            return false;
        }
        try {
            return !documentStore.list(tenantId, DEMO_DOCUMENT_PREFIX + DOCUMENT_REPORT_ID + "/").isEmpty()
                    || !documentStore.list(tenantId, DEMO_DOCUMENT_PREFIX + DOCUMENT_RISK_ID + "/").isEmpty();
        } catch (RuntimeException ex) {
            return false;
        }
    }

    /** 依据当前实际数据重建初始化快照（无标记但已落盘演示数据时使用，不重复写入数据）。 */
    private ConsoleDemoSeedDto recoveredSnapshot(ConsoleRequestContext context, String tenantId) {
        KnowledgeOverviewDto knowledge = consoleKnowledgeService.overview(context);
        Map<String, Integer> counts = collectCounts(context, knowledge);
        return new ConsoleDemoSeedDto(
                tenantId,
                false,
                List.of(ConsoleDemoRuntime.TOOL_CONSOLE_L3_WIPE, ConsoleDemoRuntime.TOOL_CONSOLE_REFUND,
                        ConsoleDemoRuntime.TOOL_CONSOLE_SINK_WRITE),
                List.of(AGENT_L3_GUARD, AGENT_APPROVAL, AGENT_REPORT),
                List.of(DOCUMENT_REPORT_ID, DOCUMENT_RISK_ID),
                knowledge.memoryCounts(),
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                counts,
                Instant.now());
    }

    // ------------------------------------------------------------------ 内部辅助

    private static Map<String, Object> schema(Map<String, Object> properties, List<String> required) {
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");
        schema.put("properties", properties);
        if (required != null && !required.isEmpty()) {
            schema.put("required", required);
        }
        return schema;
    }

    private static List<String> matchedKeywords(String text) {
        List<String> matched = new ArrayList<>();
        if (text != null && !text.isBlank()) {
            for (String candidate : REPORT_KEYWORDS) {
                if (text.contains(candidate)) {
                    matched.add(candidate);
                }
            }
        }
        if (matched.isEmpty()) {
            matched.add(REPORT_KEYWORDS.get(0));
        }
        return matched;
    }

    private record EvaluationSeedResult(
            String ragDatasetId,
            String agentDatasetId,
            String mappingId,
            String baselineTaskId,
            String baselineReportId) {
    }
}
