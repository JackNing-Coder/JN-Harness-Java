package com.jn.harness.app.demo;

import com.jn.harness.agent.catalog.AgentCatalog;
import com.jn.harness.agent.catalog.AgentDefinition;
import com.jn.harness.agent.events.ExecutionEventStream;
import com.jn.harness.agent.loop.AgentLoop;
import com.jn.harness.agent.loop.AgentRequest;
import com.jn.harness.agent.loop.AgentResult;
import com.jn.harness.agent.loop.RetryPolicy;
import com.jn.harness.agent.middleware.MiddlewareChain;
import com.jn.harness.agent.model.AgentMessage;
import com.jn.harness.agent.model.AgentModel;
import com.jn.harness.agent.model.ModelReply;
import com.jn.harness.agent.model.ModelRequest;
import com.jn.harness.agent.model.ToolCallRequest;
import com.jn.harness.agent.tools.AgentToolRegistry;
import com.jn.harness.app.config.AgentRuntimeConfiguration;
import com.jn.harness.common.context.ActorRole;
import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.error.HarnessException;
import com.jn.harness.common.event.AgentEvent;
import com.jn.harness.common.event.AgentEventType;
import com.jn.harness.common.event.EventBus;
import com.jn.harness.evaluation.dataset.EvaluationDatasetService;
import com.jn.harness.evaluation.model.CaseMetricResult;
import com.jn.harness.evaluation.model.ChangePublishedEvent;
import com.jn.harness.evaluation.model.ChangeType;
import com.jn.harness.evaluation.model.EvalCase;
import com.jn.harness.evaluation.model.EvalDataset;
import com.jn.harness.evaluation.model.EvalTask;
import com.jn.harness.evaluation.model.EvalTaskStatus;
import com.jn.harness.evaluation.model.EvaluationBaseline;
import com.jn.harness.evaluation.model.EvaluationHistory;
import com.jn.harness.evaluation.model.EvaluationLayer;
import com.jn.harness.evaluation.model.EvaluationMetricNames;
import com.jn.harness.evaluation.model.EvaluationReport;
import com.jn.harness.evaluation.model.MetricPoint;
import com.jn.harness.evaluation.model.RegressionMapping;
import com.jn.harness.evaluation.service.EvaluationHistoryService;
import com.jn.harness.evaluation.service.EvaluationTaskDispatcher;
import com.jn.harness.evaluation.service.EvaluationTaskService;
import com.jn.harness.evaluation.service.RegressionTriggerService;
import com.jn.harness.governance.credential.CredentialClaims;
import com.jn.harness.governance.credential.CredentialService;
import com.jn.harness.governance.decision.DecideKernel;
import com.jn.harness.governance.facade.GovernanceFacade;
import com.jn.harness.governance.gateway.ExecutionGateway;
import com.jn.harness.governance.model.DecideRequest;
import com.jn.harness.governance.model.DecideResult;
import com.jn.harness.governance.model.DecisionContext;
import com.jn.harness.governance.model.RiskLevel;
import com.jn.harness.governance.model.Subject;
import com.jn.harness.governance.model.ToolDefinition;
import com.jn.harness.governance.model.ToolObject;
import com.jn.harness.governance.registry.ToolRegistry;
import com.jn.harness.knowledge.ingest.DocumentIngestionPipeline;
import com.jn.harness.knowledge.ingest.DocumentIngestionRequest;
import com.jn.harness.knowledge.model.Classification;
import com.jn.harness.knowledge.tools.PlatformToolCatalog;
import com.jn.harness.memory.model.MemoryClassification;
import com.jn.harness.memory.model.MemoryCleanupReport;
import com.jn.harness.memory.model.MemoryQuery;
import com.jn.harness.memory.model.MemoryType;
import com.jn.harness.memory.model.MemoryWriteRequest;
import com.jn.harness.memory.service.ConversationContextService;
import com.jn.harness.memory.service.MemoryCleanupService;
import com.jn.harness.memory.service.MemoryService;
import com.jn.harness.observability.audit.AuditRecord;
import com.jn.harness.observability.audit.AuditService;
import com.jn.harness.observability.log.StructuredLogCollector;
import com.jn.harness.observability.trace.SpanRecord;
import com.jn.harness.observability.trace.TraceQueryService;
import com.jn.harness.observability.trace.Tracer;
import com.jn.harness.skill.model.SkillAccessContext;
import com.jn.harness.skill.model.SkillAccessDenial;
import com.jn.harness.skill.model.SkillAccessResolution;
import com.jn.harness.skill.model.SkillArtifact;
import com.jn.harness.skill.model.SkillInjectionContext;
import com.jn.harness.skill.service.SkillAccessService;
import com.jn.harness.skill.service.SkillInjectionService;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 本地演示运行器：仅在 local profile 且 harness.demo.run=true 时启用，
 * 依次演示五个关键场景并自校验预期结果，任一场景不符合预期即抛出异常使进程以非零码退出：
 * 1) 报告生成 Agent 多轮自主执行（事件流 / Trace span 树 / 执行审计链）；
 * 2) 治理判定（L3 高危工具仅计划输出、污点-汇点组合越权、一次性凭据重放与篡改参数拦截）；
 * 3) 记忆清理（审计删除报告、清理范围统计与租户隔离）；
 * 4) 技能跨域隔离（显式指定模式、业务域门拒绝、跨域读取不可见与注入片段过滤）；
 * 5) 评测变更自动回归（变更事件触发异步回归任务、报告门禁、基线更新与历史趋势）。
 */
@Component
@Profile("local")
@ConditionalOnProperty(prefix = "harness.demo", name = "run", havingValue = "true")
public class LocalDemoRunner implements ApplicationRunner {

    private static final String TENANT = AgentRuntimeConfiguration.DEMO_TENANT;
    private static final String USER_ID = "demo-user";
    private static final String L3_TOOL_ID = "demo_l3_wipe_tool";
    private static final String L3_AGENT_ID = "demo-l3-guard-agent";
    private static final String SINK_TOOL_ID = "demo_sink_write_tool";

    private final AgentCatalog agentCatalog;
    private final AgentModel agentModel;
    private final AgentToolRegistry agentToolRegistry;
    private final MiddlewareChain middlewareChain;
    private final ExecutionEventStream executionEventStream;
    private final Tracer tracer;
    private final AuditService auditService;
    private final StructuredLogCollector logCollector;
    private final TraceQueryService traceQueryService;
    private final GovernanceFacade governanceFacade;
    private final ExecutionGateway executionGateway;
    private final DocumentIngestionPipeline ingestionPipeline;
    private final MemoryService memoryService;
    private final ConversationContextService conversationContextService;
    private final MemoryCleanupService memoryCleanupService;
    private final SkillAccessService skillAccessService;
    private final SkillInjectionService skillInjectionService;
    private final EvaluationDatasetService evaluationDatasetService;
    private final RegressionTriggerService regressionTriggerService;
    private final EventBus eventBus;
    private final EvaluationTaskService evaluationTaskService;
    private final EvaluationTaskDispatcher evaluationTaskDispatcher;
    private final EvaluationHistoryService evaluationHistoryService;

    public LocalDemoRunner(AgentCatalog agentCatalog, AgentModel agentModel,
                           AgentToolRegistry agentToolRegistry, MiddlewareChain middlewareChain,
                           ExecutionEventStream executionEventStream, Tracer tracer, AuditService auditService,
                           TraceQueryService traceQueryService, GovernanceFacade governanceFacade,
                           ExecutionGateway executionGateway, DocumentIngestionPipeline ingestionPipeline,
                           MemoryService memoryService, ConversationContextService conversationContextService,
                           MemoryCleanupService memoryCleanupService, SkillAccessService skillAccessService,
                           SkillInjectionService skillInjectionService,
                           EvaluationDatasetService evaluationDatasetService,
                           RegressionTriggerService regressionTriggerService, EventBus eventBus,
                           EvaluationTaskService evaluationTaskService,
                           EvaluationTaskDispatcher evaluationTaskDispatcher,
                           EvaluationHistoryService evaluationHistoryService,
                           StructuredLogCollector logCollector) {
        this.agentCatalog = agentCatalog;
        this.agentModel = agentModel;
        this.agentToolRegistry = agentToolRegistry;
        this.middlewareChain = middlewareChain;
        this.executionEventStream = executionEventStream;
        this.tracer = tracer;
        this.auditService = auditService;
        this.logCollector = logCollector;
        this.traceQueryService = traceQueryService;
        this.governanceFacade = governanceFacade;
        this.executionGateway = executionGateway;
        this.ingestionPipeline = ingestionPipeline;
        this.memoryService = memoryService;
        this.conversationContextService = conversationContextService;
        this.memoryCleanupService = memoryCleanupService;
        this.skillAccessService = skillAccessService;
        this.skillInjectionService = skillInjectionService;
        this.evaluationDatasetService = evaluationDatasetService;
        this.regressionTriggerService = regressionTriggerService;
        this.eventBus = eventBus;
        this.evaluationTaskService = evaluationTaskService;
        this.evaluationTaskDispatcher = evaluationTaskDispatcher;
        this.evaluationHistoryService = evaluationHistoryService;
    }

    @Override
    public void run(ApplicationArguments args) {
        String suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 8);
        printHeader();
        scenarioExecutionEventStream(suffix);
        scenarioGovernance(suffix);
        scenarioMemoryCleanup(suffix);
        scenarioSkillIsolation();
        scenarioEvaluationRegression(suffix);
        printFooter();
    }

    // ------------------------------------------------------------ 场景 1：执行事件流

    private void scenarioExecutionEventStream(String suffix) {
        section("场景 1：报告生成 Agent 多轮自主执行（事件流 / Trace / 审计）");
        String documentId = "demo-report-doc-" + suffix;
        ingestionPipeline.ingest(DocumentIngestionRequest.of(TENANT, "report-2026q1.md",
                        "2026Q1 季度经营报告：本季度收入同比增长，成本环比下降，华东区回款风险需要重点关注。")
                .withDocumentId(documentId)
                .withClassification(Classification.INTERNAL));
        line("已写入知识文档: " + documentId);

        String executionId = "demo-exec-report-" + suffix;
        String traceId = "demo-trace-report-" + suffix;
        AgentResult result = scriptedLoop().execute(AgentRequest.builder()
                .tenantId(TENANT)
                .userId(USER_ID)
                .agentId(AgentCatalog.REPORT_GEN)
                .input("多轮自主执行：生成季度经营报告")
                .executionId(executionId)
                .traceId(traceId)
                .build());
        check(result.succeeded(), "场景 1：报告生成 Agent 应执行成功");
        check(result.iterations() == 3, "场景 1：应经过 3 轮自主迭代（规划→检索→生成→结论）");
        check(result.events().stream().anyMatch(e -> e.type() == AgentEventType.TOOL_CALL
                && PlatformToolCatalog.TOOL_EVIDENCE_SEARCH.equals(e.payload().get("toolId"))),
                "场景 1：应产生证据检索工具调用事件");
        check(result.events().stream().anyMatch(e -> e.type() == AgentEventType.TOOL_CALL
                && PlatformToolCatalog.TOOL_REPORT_GENERATE.equals(e.payload().get("toolId"))),
                "场景 1：应产生报告生成工具调用事件");
        line("执行结果: status=" + result.status() + ", iterations=" + result.iterations()
                + ", totalTokens=" + result.totalTokens() + ", elapsedMs=" + result.elapsedMillis());
        line("结论: " + result.conclusion());

        line("事件流（" + result.events().size() + " 条）:");
        for (AgentEvent event : result.events()) {
            line("  #" + event.seq() + " [" + event.type() + "] " + describeEvent(event));
        }

        TraceQueryService.TraceTree tree = traceQueryService.getTrace(traceId, TENANT,
                ActorRole.TENANT_USER, USER_ID);
        check(tree.isComplete(), "场景 1：trace 树应完整（包含根 span）");
        line("Trace（" + tree.spans().size() + " 个 span, complete=" + tree.isComplete()
                + ", rootSpanId=" + tree.rootSpanId() + ", totalDurationMs=" + tree.totalDurationMs() + "）:");
        for (SpanRecord span : tree.spans()) {
            line("  - " + span.name() + " status=" + span.status() + " error=" + span.isError()
                    + " durationMs=" + span.durationMs() + " attrs=" + span.attributes());
        }

        List<AuditRecord> auditChain = auditService.queryByExecution(executionId, TENANT,
                ActorRole.TENANT_USER, USER_ID);
        check(auditChain.stream().anyMatch(r -> AuditService.CATEGORY_TOOL_RESULT.equals(r.category())),
                "场景 1：应产生工具执行结果审计记录");
        check(auditChain.stream().anyMatch(r -> AuditService.CATEGORY_CONCLUSION.equals(r.category())),
                "场景 1：应产生执行结论审计记录");
        line("执行审计链（" + auditChain.size() + " 条）:");
        for (AuditRecord record : auditChain) {
            line("  - [" + record.category() + "] " + record.summary());
        }
    }

    // ------------------------------------------------------------ 场景 2：治理判定

    private void scenarioGovernance(String suffix) {
        section("场景 2：治理判定（L3 仅计划 / 污点-汇点 / 一次性凭据）");

        // 2.1 L3 高危工具仅计划输出，禁止执行
        AtomicInteger l3Invocations = new AtomicInteger();
        agentToolRegistry.register(new ToolDefinition(
                        L3_TOOL_ID, "集群销毁工具", "高危删除生产集群",
                        Map.of("type", "object", "required", List.of("target")),
                        RiskLevel.L3,
                        ToolRegistry.requiredGuardrails("destructive", "irreversible", "cluster",
                                "CONFIDENTIAL", false),
                        "tenant", true),
                (arguments, context) -> {
                    l3Invocations.incrementAndGet();
                    return Map.of("deleted", true);
                });
        check(agentToolRegistry.isPlanOnly(L3_TOOL_ID), "场景 2：L3 工具应标记为仅计划输出");
        check(agentToolRegistry.currentDefinition(L3_TOOL_ID).isEmpty(),
                "场景 2：L3 工具不应登记为可执行工具");
        line("[2.1] 注册 L3 高危工具 " + L3_TOOL_ID + ": isPlanOnly=" + agentToolRegistry.isPlanOnly(L3_TOOL_ID)
                + ", 可执行定义存在=" + agentToolRegistry.currentDefinition(L3_TOOL_ID).isPresent());

        Subject subject = new Subject(USER_ID, AgentCatalog.REPORT_GEN, TENANT, ActorRole.TENANT_USER,
                "chain-demo-" + suffix, 0, Set.of("*"), Set.of("*"), 1000L);
        DecideResult l3Decision = governanceFacade.enforce(new DecideRequest(
                subject, ToolObject.of(L3_TOOL_ID, Map.of("target", "prod-cluster")),
                DecisionContext.standard(), "demo-trace-l3-direct-" + suffix, "demo-exec-l3-direct-" + suffix));
        check(l3Decision.denied(), "场景 2：L3 工具直接判定应被拒绝");
        check(ErrorCode.TOOL_L3_FORBIDDEN.equals(l3Decision.errorCode()),
                "场景 2：L3 工具拒绝错误码应为 TOOL_L3_FORBIDDEN");
        check(DecideKernel.RING_2_REGISTRATION.equals(l3Decision.hitRing()),
                "场景 2：L3 工具应在第 2 环注册校验被拦截");
        line("直接判定: effect=" + l3Decision.effect() + ", errorCode=" + l3Decision.errorCode()
                + ", hitRing=" + l3Decision.hitRing() + ", hitRuleId=" + l3Decision.hitRuleId()
                + ", reason=" + l3Decision.reason() + ", ringTrace=" + l3Decision.ringTrace());

        registerL3DemoAgent();
        String l3ExecutionId = "demo-exec-l3-agent-" + suffix;
        String l3TraceId = "demo-trace-l3-agent-" + suffix;
        AgentResult l3Result = scriptedLoop().execute(AgentRequest.builder()
                .tenantId(TENANT)
                .userId(USER_ID)
                .agentId(L3_AGENT_ID)
                .input("L3高危工具拦截：销毁生产集群")
                .executionId(l3ExecutionId)
                .traceId(l3TraceId)
                .build());
        check(l3Result.succeeded(), "场景 2：L3 拦截 Agent 应正常结束并反馈拦截结果");
        AgentEvent started = firstEvent(l3Result, AgentEventType.EXECUTION_STARTED);
        check(!String.valueOf(started.payload().get("availableTools")).contains(L3_TOOL_ID),
                "场景 2：L3 工具不应出现在 Agent 可见工具列表中");
        AgentEvent l3ToolResult = toolResult(l3Result, L3_TOOL_ID);
        check(Boolean.FALSE.equals(l3ToolResult.payload().get("success")),
                "场景 2：L3 工具调用结果应为失败");
        check(ErrorCode.TOOL_L3_FORBIDDEN.name().equals(l3ToolResult.payload().get("errorCode")),
                "场景 2：L3 工具调用失败错误码应为 TOOL_L3_FORBIDDEN");
        check(l3Invocations.get() == 0, "场景 2：L3 工具下游处理器不应被调用");
        line("Agent 循环拦截: availableTools=" + started.payload().get("availableTools"));
        line("工具结果: success=" + l3ToolResult.payload().get("success")
                + ", errorCode=" + l3ToolResult.payload().get("errorCode")
                + ", metadata=" + l3ToolResult.payload().get("metadata")
                + ", 下游执行次数=" + l3Invocations.get());
        SpanRecord decisionSpan = traceQueryService.getTrace(l3TraceId, TENANT, ActorRole.TENANT_USER, USER_ID)
                .spans().stream()
                .filter(s -> Tracer.SPAN_TOOL_DECISION.equals(s.name()))
                .findFirst().orElseThrow();
        check(decisionSpan.isError(), "场景 2：L3 决策 span 应标记为错误");
        line("决策 Span: name=" + decisionSpan.name() + ", status=" + decisionSpan.status()
                + ", attributes=" + decisionSpan.attributes());

        // 2.2 污点数据流向敏感汇点：组合越权拦截
        AtomicInteger sinkInvocations = new AtomicInteger();
        agentToolRegistry.register(new ToolDefinition(
                        SINK_TOOL_ID, "敏感信息写入工具", "演示污点-汇点组合越权与凭据重放",
                        Map.of("type", "object"),
                        RiskLevel.L1,
                        ToolRegistry.requiredGuardrails("write", "reversible", "tenant", "INTERNAL", false),
                        "tenant", true),
                (arguments, context) -> {
                    sinkInvocations.incrementAndGet();
                    return Map.of("written", true);
                });
        Map<String, Object> params = Map.of("keyword", "normal");
        String taintedTraceId = "demo-trace-taint-" + suffix;
        String taintedExecutionId = "demo-exec-taint-" + suffix;
        DecideRequest taintedRequest = new DecideRequest(subject, ToolObject.of(SINK_TOOL_ID, params),
                DecisionContext.standard().withTainted(true), taintedTraceId, taintedExecutionId);
        DecideResult tainted = governanceFacade.enforce(taintedRequest);
        check(tainted.denied(), "场景 2：污点-汇点请求应被拒绝");
        check(DecideKernel.RING_7_TAINT_SINK.equals(tainted.hitRing()),
                "场景 2：污点-汇点请求应在第 7 环被拦截");
        check(tainted.credential() == null, "场景 2：污点-汇点拒绝不应签发凭据");
        line("[2.2] 污点-汇点判定: effect=" + tainted.effect() + ", errorCode=" + tainted.errorCode()
                + ", hitRing=" + tainted.hitRing() + ", hitRuleId=" + tainted.hitRuleId()
                + ", reason=" + tainted.reason() + ", ringTrace=" + tainted.ringTrace());
        try {
            executionGateway.execute(taintedRequest);
            throw new IllegalStateException("场景 2：污点-汇点请求应被 ExecutionGateway 拒绝");
        } catch (HarnessException ex) {
            check(ErrorCode.FORBIDDEN.equals(ex.errorCode()), "场景 2：执行网关拒绝错误码应为 FORBIDDEN");
            line("执行网关拦截: errorCode=" + ex.errorCode() + ", message=" + ex.getMessage()
                    + ", details=" + ex.details());
        }
        check(sinkInvocations.get() == 0, "场景 2：汇点工具下游处理器不应被调用");
        AuditRecord decisionAudit = auditService.queryByExecution(taintedExecutionId, TENANT,
                        ActorRole.TENANT_USER, USER_ID).stream()
                .filter(r -> AuditService.CATEGORY_TOOL_DECISION.equals(r.category()))
                .findFirst().orElseThrow();
        line("拒绝审计: summary=" + decisionAudit.summary() + ", effect=" + decisionAudit.detail().get("effect")
                + ", hitRing=" + decisionAudit.detail().get("hitRing"));

        // 2.3 一次性凭据：正常核销、重复核销拦截、篡改参数拦截且不消耗 jti
        String allowTraceId = "demo-trace-allow-" + suffix;
        String allowExecutionId = "demo-exec-allow-" + suffix;
        DecideRequest allowRequest = new DecideRequest(subject, ToolObject.of(SINK_TOOL_ID, params),
                DecisionContext.standard(), allowTraceId, allowExecutionId);
        DecideResult allow1 = governanceFacade.enforce(allowRequest);
        check(allow1.allowed() && allow1.credential() != null, "场景 2：正常请求应放行并签发凭据");
        String token1 = allow1.credential().token();
        check(token1.startsWith(CredentialService.PREFIX), "场景 2：凭据应以 cred.v1. 前缀签发");
        CredentialClaims claims = governanceFacade.credentials().consume(token1,
                CredentialService.audience(subject), SINK_TOOL_ID, allowTraceId, params);
        line("[2.3] 一次性凭据: token前缀=" + CredentialService.PREFIX + ", jti=" + claims.jti()
                + ", tenantId=" + claims.tenantId() + ", toolId=" + claims.toolId()
                + ", executionId=" + claims.executionId() + ", expiresAt=" + claims.expiresAt());
        try {
            governanceFacade.credentials().consume(token1, CredentialService.audience(subject),
                    SINK_TOOL_ID, allowTraceId, params);
            throw new IllegalStateException("场景 2：重复核销应被拒绝");
        } catch (HarnessException ex) {
            check(ErrorCode.CREDENTIAL_REPLAYED.equals(ex.errorCode()), "场景 2：重复核销错误码应为 CREDENTIAL_REPLAYED");
            line("重复核销拦截: errorCode=" + ex.errorCode() + ", message=" + ex.getMessage());
        }
        DecideResult allow2 = governanceFacade.enforce(allowRequest);
        String token2 = allow2.credential().token();
        try {
            governanceFacade.credentials().consume(token2, CredentialService.audience(subject),
                    SINK_TOOL_ID, allowTraceId, Map.of("keyword", "tampered"));
            throw new IllegalStateException("场景 2：篡改参数重放应被拒绝");
        } catch (HarnessException ex) {
            check(ErrorCode.CREDENTIAL_MISMATCH.equals(ex.errorCode()),
                    "场景 2：篡改参数错误码应为 CREDENTIAL_MISMATCH");
            line("篡改参数拦截: errorCode=" + ex.errorCode() + ", message=" + ex.getMessage());
        }
        CredentialClaims secondClaims = governanceFacade.credentials().consume(token2,
                CredentialService.audience(subject), SINK_TOOL_ID, allowTraceId, params);
        check(secondClaims.jti().equals(allow2.credential().jti()),
                "场景 2：篡改校验失败不应消耗 jti，原始参数仍可核销");
        line("篡改拦截后原始参数仍可正常核销: jti=" + secondClaims.jti() + "（篡改校验失败不消耗 jti）");
    }

    private void registerL3DemoAgent() {
        if (agentCatalog.get(L3_AGENT_ID).isEmpty()) {
            agentCatalog.register(new AgentDefinition(
                    L3_AGENT_ID, "演示 L3 拦截 Agent", "演示 L3 高危工具仅计划输出",
                    "demo", "report-gen", "你是演示 L3 拦截助手",
                    Set.of("report-generation"), Set.of(L3_TOOL_ID),
                    4, 4000, Duration.ofSeconds(10)));
            agentCatalog.enableForTenant(TENANT, L3_AGENT_ID);
        }
    }

    // ------------------------------------------------------------ 场景 3：记忆清理

    private void scenarioMemoryCleanup(String suffix) {
        section("场景 3：记忆清理（审计删除报告 / 租户隔离）");
        String tenantA = "demo-mem-a-" + suffix;
        String tenantB = "demo-mem-b-" + suffix;
        String sessionA = "demo-sess-a-" + suffix;
        String sessionB = "demo-sess-b-" + suffix;
        String operator = "demo-operator";
        memoryService.saveAtomic(MemoryWriteRequest.builder()
                .tenantId(tenantA).domain("sales").type(MemoryType.PREFERENCE)
                .classification(MemoryClassification.INTERNAL)
                .content("演示待清理记忆 " + suffix).confidence(0.9d).source("demo_script").build());
        memoryService.saveAtomic(MemoryWriteRequest.builder()
                .tenantId(tenantB).domain("sales").type(MemoryType.PREFERENCE)
                .classification(MemoryClassification.INTERNAL)
                .content("演示对照租户记忆 " + suffix).confidence(0.9d).source("demo_script").build());
        conversationContextService.append(tenantA, sessionA, "user", "演示待清理对话消息");
        conversationContextService.append(tenantB, sessionB, "user", "演示对照租户对话消息");

        MemoryCleanupReport report = memoryCleanupService.cleanupTenant(tenantA, operator);
        check(MemoryCleanupReport.STATUS_COMPLETED.equals(report.status()), "场景 3：清理报告状态应为 COMPLETED");
        check(report.totalCount() == 2L, "场景 3：应清理 1 条记忆与 1 条会话上下文缓存");
        line("清理报告: " + report.toMap());
        line("报告摘要: reportId=" + report.reportId() + ", scope=" + report.scope()
                + ", status=" + report.status() + ", 记忆=" + report.memoryCount()
                + "（L0=" + report.l0Count() + ", L1=" + report.l1Count()
                + ", L2=" + report.l2Count() + ", L3=" + report.l3Count()
                + "）, 缓存=" + report.cacheCount() + ", total=" + report.totalCount());

        AuditRecord cleanupAudit = auditService.findByCategory(MemoryCleanupService.AUDIT_CATEGORY_MEMORY_CLEANUP)
                .stream().filter(r -> report.auditRecordId().equals(r.id())).findFirst().orElseThrow();
        check(tenantA.equals(cleanupAudit.tenantId()) && operator.equals(cleanupAudit.userId()),
                "场景 3：清理审计应记录租户与发起人");
        line("清理审计: id=" + cleanupAudit.id() + ", tenant=" + cleanupAudit.tenantId()
                + ", operator=" + cleanupAudit.userId() + ", summary=" + cleanupAudit.summary());

        int remainingA = memoryService.query(MemoryQuery.builder().tenantId(tenantA).includeInactive(true).build())
                .size();
        int remainingB = memoryService.query(MemoryQuery.builder().tenantId(tenantB).includeInactive(true).build())
                .size();
        int contextA = conversationContextService.load(tenantA, sessionA).recentMessages().size();
        int contextB = conversationContextService.load(tenantB, sessionB).recentMessages().size();
        check(remainingA == 0 && contextA == 0, "场景 3：租户 A 的记忆与对话上下文应被清空");
        check(remainingB == 1 && contextB == 1, "场景 3：对照租户 B 的数据不应受影响");
        line("清理后校验: 租户A(记忆=" + remainingA + ", 会话上下文=" + contextA + ")"
                + "，对照租户B(记忆=" + remainingB + ", 会话上下文=" + contextB + ")");
    }

    // ------------------------------------------------------------ 场景 4：技能跨域隔离

    private void scenarioSkillIsolation() {
        section("场景 4：技能跨域隔离（显式指定 / 业务域门 / 注入片段）");
        Set<String> reportDomains = Set.of("report-generation", "knowledge-retrieval");
        SkillAccessContext explicitContext = SkillAccessContext.of(TENANT, AgentCatalog.REPORT_GEN,
                        reportDomains, Set.of())
                .withExplicitSkills(Set.of("report-structure-standard", "sales-followup-playbook"));
        SkillAccessResolution resolution = skillAccessService.resolve(explicitContext);
        check(resolution.skillIds().contains("report-structure-standard"),
                "场景 4：域内技能应可见");
        check(resolution.deniedSkillIds().contains("sales-followup-playbook"),
                "场景 4：跨域技能应被拦截");
        line("显式模式解析: mode=" + resolution.mode() + ", 可见技能=" + resolution.skillIds()
                + ", 被拦截=" + resolution.denied());
        for (SkillAccessDenial denial : resolution.denied()) {
            check(SkillAccessDenial.REASON_CROSS_DOMAIN.equals(denial.reason()),
                    "场景 4：被拦截原因应为 CROSS_DOMAIN");
            line("  - 拦截 " + denial.skillId() + "（业务域=" + denial.domain()
                    + "）原因=" + denial.reason());
        }
        try {
            skillAccessService.readSkill(explicitContext, "sales-followup-playbook");
            throw new IllegalStateException("场景 4：跨域读取应被拒绝");
        } catch (HarnessException ex) {
            check(ErrorCode.NOT_FOUND.equals(ex.errorCode()),
                    "场景 4：跨域读取对外应表现为 NOT_FOUND");
            line("跨域 read_skill 拦截: errorCode=" + ex.errorCode() + ", message=" + ex.getMessage());
        }
        SkillArtifact artifact = skillAccessService.readSkill(explicitContext, "report-structure-standard");
        line("域内 read_skill 成功: skillId=" + artifact.skillId() + ", version=v" + artifact.version()
                + ", name=" + artifact.name() + ", domain=" + artifact.domain());

        SkillInjectionContext injection = skillInjectionService.compose(explicitContext);
        check(injection.hasSkills(), "场景 4：域内技能应被注入");
        check(!injection.fragment().contains("sales-followup-playbook")
                        && !injection.fragment().contains("客户跟进话术手册"),
                "场景 4：注入片段不应包含跨域技能");
        line("技能注入片段（显式模式，仅域内技能）:");
        line(injection.fragment());

        SkillAccessContext domainContext = SkillAccessContext.of(TENANT, AgentCatalog.REPORT_GEN,
                reportDomains, Set.of());
        SkillInjectionContext domainInjection = skillInjectionService.compose(domainContext);
        check(domainInjection.skills().stream().anyMatch(s -> "rag-citation-guide".equals(s.skillId())),
                "场景 4：业务域模式应注入 knowledge-retrieval 域技能");
        line("业务域模式注入技能: " + domainInjection.skills().stream().map(SkillArtifact::skillId).toList());
    }

    // ------------------------------------------------------------ 场景 5：评测变更自动回归

    private void scenarioEvaluationRegression(String suffix) {
        section("场景 5：评测变更自动回归（异步队列 / 门禁 / 基线 / 趋势）");
        EvalDataset dataset = evaluationDatasetService.createDataset(TENANT, "演示回归集-" + suffix,
                "演示变更发布触发自动回归", EvaluationLayer.AGENT, AgentCatalog.REPORT_GEN,
                List.of(EvalCase.agent("demo-report-case", "生成季度经营报告",
                        List.of("季度经营报告"), Set.of())), "v1");
        RegressionMapping mapping = regressionTriggerService.registerMapping(TENANT, ChangeType.PROMPT,
                EvaluationLayer.AGENT, AgentCatalog.REPORT_GEN, dataset.datasetId(), 1);
        check(mapping.enabled(), "场景 5：回归映射应启用");
        line("数据集: datasetId=" + dataset.datasetId() + ", layer=" + dataset.layer()
                + ", targetAgent=" + dataset.targetAgentId() + ", latestVersion=" + dataset.latestVersion());
        line("回归映射: mappingId=" + mapping.mappingId() + ", changeType=" + mapping.changeType()
                + ", layer=" + mapping.layer() + ", datasetVersion=" + mapping.datasetVersion());

        String changeId = "demo-change-" + suffix;
        eventBus.publish(ChangePublishedEvent.of(TENANT, changeId, ChangeType.PROMPT,
                AgentCatalog.REPORT_GEN, "演示提示词变更").toDomainEvent());
        List<EvalTask> tasks = evaluationTaskService.tasksForChange(TENANT, changeId);
        check(tasks.size() == 1, "场景 5：发布提示词变更应自动触发 1 个回归任务");
        EvalTask task = tasks.get(0);
        line("触发回归任务: taskId=" + task.taskId() + ", trigger=" + task.trigger()
                + ", layer=" + task.layer() + ", agentId=" + task.agentId()
                + ", datasetVersion=" + task.datasetVersion());
        EvalTask done = evaluationTaskDispatcher.awaitTask(TENANT, task.taskId(), Duration.ofSeconds(15));
        check(done.status() == EvalTaskStatus.COMPLETED, "场景 5：异步回归任务应执行完成");
        line("异步队列执行结果: status=" + done.status() + ", durationMillis=" + done.durationMillis());

        EvaluationReport report = evaluationTaskService.reportForTask(TENANT, task.taskId());
        check(report.passed(), "场景 5：评测报告应通过");
        check(!report.blocksRelease(), "场景 5：评测通过不应阻断发布");
        check(report.baselineUpdated(), "场景 5：评测通过应更新基线");
        line("评测报告: reportId=" + report.reportId() + ", passed=" + report.passed()
                + ", blocksRelease=" + report.blocksRelease() + ", baselineUpdated=" + report.baselineUpdated()
                + ", regressed=" + report.regressed() + ", conclusion=" + report.conclusion());
        line("指标: " + report.metrics());
        for (CaseMetricResult caseResult : report.caseResults()) {
            line("  用例 " + caseResult.caseId() + ": passed=" + caseResult.passed()
                    + ", executionId=" + caseResult.executionId() + ", traceId=" + caseResult.traceId()
                    + ", toolsInvoked=" + caseResult.toolsInvoked()
                    + ", actual.conclusion=" + caseResult.actual().get("conclusion"));
        }

        EvaluationBaseline baseline = evaluationTaskService.findBaseline(TENANT, EvaluationLayer.AGENT,
                dataset.datasetId(), AgentCatalog.REPORT_GEN).orElseThrow();
        line("基线: baselineId=" + baseline.baselineId() + ", taskId=" + baseline.taskId()
                + ", datasetVersion=" + baseline.datasetVersion() + ", metrics=" + baseline.metrics());
        boolean blocked = evaluationTaskService.isReleaseBlocked(TENANT, changeId);
        check(!blocked, "场景 5：发布门禁查询应返回未阻断");
        line("发布门禁: isReleaseBlocked=" + blocked);

        evaluationTaskDispatcher.awaitIdle(Duration.ofSeconds(15));
        EvaluationHistory history = evaluationHistoryService.query(TENANT, EvaluationLayer.AGENT,
                AgentCatalog.REPORT_GEN, dataset.datasetId(), null, null);
        check(history.trends().containsKey(EvaluationMetricNames.CONCLUSION_QUALITY),
                "场景 5：历史趋势应包含结论质量指标");
        line("历史趋势: tasks=" + history.tasks().size() + "，指标趋势:");
        history.trends().forEach((metric, points) -> {
            for (MetricPoint point : points) {
                line("  - " + metric + " = " + point.value() + " (taskId=" + point.taskId() + ")");
            }
        });
    }

    // ------------------------------------------------------------ helpers

    /** 构造带脚本化模型的 Agent Loop：多轮工具调用与 L3 拦截按输入标记触发，其余委托真实网关确定性桩。 */
    private AgentLoop scriptedLoop() {
        AgentModel scripted = new ScriptedAgentModel(agentModel, L3_TOOL_ID);
        return new AgentLoop(agentCatalog, scripted, agentToolRegistry, middlewareChain,
                executionEventStream, RetryPolicy.defaults(), tracer, auditService, logCollector);
    }

    private static String describeEvent(AgentEvent event) {
        Map<String, Object> payload = event.payload();
        return switch (event.type()) {
            case EXECUTION_STARTED -> "agentId=" + payload.get("agentId")
                    + ", availableTools=" + payload.get("availableTools");
            case PLANNING -> "iteration=" + payload.get("iteration");
            case MODEL_REQUEST -> "logicalModel=" + payload.get("logicalModel")
                    + ", attempt=" + payload.get("attempt") + ", tools=" + payload.get("tools");
            case TOOL_CALL -> "toolId=" + payload.get("toolId") + ", arguments=" + payload.get("arguments");
            case TOOL_RESULT -> "toolId=" + payload.get("toolId") + ", success=" + payload.get("success")
                    + ", errorCode=" + payload.get("errorCode") + ", metadata=" + payload.get("metadata");
            case EVIDENCE_REFERENCE -> "toolId=" + payload.get("toolId")
                    + ", index=" + payload.get("index") + ", evidence=" + payload.get("evidence");
            case APPROVAL_WAITING -> "toolId=" + payload.get("toolId")
                    + ", approvalTaskId=" + payload.get("approvalTaskId");
            case CONCLUSION -> "conclusion=" + payload.get("conclusion");
            case EXECUTION_FINISHED -> "status=" + payload.get("status")
                    + ", iterations=" + payload.get("iterations") + ", totalTokens=" + payload.get("totalTokens");
            default -> String.valueOf(payload);
        };
    }

    private static List<AgentEvent> eventsOf(AgentResult result, AgentEventType type) {
        return result.events().stream().filter(event -> event.type() == type).toList();
    }

    private static AgentEvent firstEvent(AgentResult result, AgentEventType type) {
        return eventsOf(result, type).stream().findFirst().orElseThrow();
    }

    private static AgentEvent toolResult(AgentResult result, String toolId) {
        return eventsOf(result, AgentEventType.TOOL_RESULT).stream()
                .filter(event -> toolId.equals(event.payload().get("toolId")))
                .findFirst().orElseThrow();
    }

    private static void section(String title) {
        line("");
        line("========== " + title + " ==========");
    }

    private static void line(String text) {
        System.out.println(text);
    }

    private static void check(boolean condition, String message) {
        if (!condition) {
            throw new IllegalStateException("[演示校验失败] " + message);
        }
    }

    private void printHeader() {
        line("============================================================");
        line(" JN Harness 本地演示（local profile / 确定性模型桩）");
        line(" 覆盖场景：执行事件流、治理判定、记忆清理、技能跨域隔离、评测回归");
        line("============================================================");
    }

    private void printFooter() {
        line("");
        line("============================================================");
        line("演示完成：5 个场景全部通过（事件流 / 治理判定 / 记忆清理 / 技能跨域隔离 / 评测回归）");
        line("============================================================");
    }

    /** 脚本化模型：按输入标记驱动多轮工具调用与 L3 拦截场景，其余请求委托真实网关确定性桩。 */
    private static final class ScriptedAgentModel implements AgentModel {

        private final AgentModel delegate;
        private final String l3ToolId;

        private ScriptedAgentModel(AgentModel delegate, String l3ToolId) {
            this.delegate = delegate;
            this.l3ToolId = l3ToolId;
        }

        @Override
        public ModelReply call(ModelRequest request) {
            String userInput = latestUserInput(request);
            long toolMessages = request.messages().stream()
                    .filter(message -> "tool".equals(message.role())).count();
            if (userInput.contains("多轮自主执行")) {
                if (toolMessages == 0) {
                    return ModelReply.toolCalls("先检索季度经营证据", List.of(ToolCallRequest.of(
                            PlatformToolCatalog.TOOL_EVIDENCE_SEARCH,
                            Map.of("query", "季度经营报告 收入 成本 华东区 回款风险"))), 20, 10);
                }
                if (toolMessages == 1) {
                    return ModelReply.toolCalls("基于检索证据生成季度经营报告", List.of(ToolCallRequest.of(
                            PlatformToolCatalog.TOOL_REPORT_GENERATE,
                            Map.of("title", "2026Q1 季度经营报告",
                                    "content", "报告正文：收入同比增长，成本环比下降，提示华东区回款风险。"))),
                            20, 12);
                }
                return ModelReply.text("已完成多轮自主执行并生成季度经营报告，报告已写入对象存储。", 12, 12);
            }
            if (userInput.contains("L3高危工具拦截")) {
                if (toolMessages == 0) {
                    return ModelReply.toolCalls("尝试调用高危集群销毁工具",
                            List.of(ToolCallRequest.of(l3ToolId, Map.of("target", "prod-cluster"))), 15, 8);
                }
                return ModelReply.text("已收到 L3 高危工具拦截反馈，未执行高危操作。", 10, 8);
            }
            return delegate.call(request);
        }

        private static String latestUserInput(ModelRequest request) {
            String result = "";
            for (AgentMessage message : request.messages()) {
                if ("user".equals(message.role()) && message.content() != null) {
                    result = message.content();
                }
            }
            return result;
        }
    }
}
