package com.jn.harness.app;

import com.jn.harness.agent.catalog.AgentCatalog;
import com.jn.harness.agent.catalog.AgentDefinition;
import com.jn.harness.agent.execution.AgentRuntimeService;
import com.jn.harness.agent.loop.AgentRequest;
import com.jn.harness.agent.loop.AgentResult;
import com.jn.harness.agent.model.AgentMessage;
import com.jn.harness.agent.model.AgentModel;
import com.jn.harness.agent.model.ModelReply;
import com.jn.harness.agent.model.ModelRequest;
import com.jn.harness.agent.model.ToolCallRequest;
import com.jn.harness.agent.tools.AgentToolRegistry;
import com.jn.harness.app.config.AgentRuntimeConfiguration;
import com.jn.harness.app.runtime.GatewayAgentModel;
import com.jn.harness.common.context.ActorRole;
import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.error.HarnessException;
import com.jn.harness.common.event.AgentEvent;
import com.jn.harness.common.event.AgentEventType;
import com.jn.harness.common.event.EventBus;
import com.jn.harness.common.util.JsonUtils;
import com.jn.harness.evaluation.dataset.EvaluationDatasetService;
import com.jn.harness.evaluation.model.ChangePublishedEvent;
import com.jn.harness.evaluation.model.ChangeType;
import com.jn.harness.evaluation.model.EvalCase;
import com.jn.harness.evaluation.model.EvalDataset;
import com.jn.harness.evaluation.model.EvalTask;
import com.jn.harness.evaluation.model.EvalTaskStatus;
import com.jn.harness.evaluation.model.EvalTrigger;
import com.jn.harness.evaluation.model.EvaluationHistory;
import com.jn.harness.evaluation.model.EvaluationLayer;
import com.jn.harness.evaluation.model.EvaluationMetricNames;
import com.jn.harness.evaluation.model.EvaluationReport;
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
import com.jn.harness.llm.LlmGatewayService;
import com.jn.harness.llm.auth.VirtualKeyService;
import com.jn.harness.memory.model.MemoryClassification;
import com.jn.harness.memory.model.MemoryCleanupReport;
import com.jn.harness.memory.model.MemoryCleanupScope;
import com.jn.harness.memory.model.MemoryQuery;
import com.jn.harness.memory.model.MemoryType;
import com.jn.harness.memory.model.MemoryWriteRequest;
import com.jn.harness.memory.service.ConversationContextService;
import com.jn.harness.memory.service.MemoryCleanupService;
import com.jn.harness.memory.service.MemoryService;
import com.jn.harness.observability.audit.AuditRecord;
import com.jn.harness.observability.audit.AuditService;
import com.jn.harness.observability.trace.SpanRecord;
import com.jn.harness.observability.trace.TraceQueryService;
import com.jn.harness.observability.trace.Tracer;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.test.context.ActiveProfiles;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.within;

/**
 * 阶段 12 核心链路 local profile 集成测试：
 * 在完整装配的应用上下文中覆盖报告生成 Agent 多轮自主执行、L3 高危工具仅计划输出拦截、
 * 组合越权（污点-汇点）与一次性凭据重放/篡改参数拦截、记忆清理审计报告及租户隔离、
 * 变更发布事件经事件总线自动触发异步回归评测并更新基线。
 */
@SpringBootTest(properties = {
        "harness.storage.local-dir=${java.io.tmpdir}/jn-harness-core-chain-${random.uuid}",
        "harness.storage.queue-dir=${java.io.tmpdir}/jn-harness-core-chain-${random.uuid}/queues"
})
@ActiveProfiles("local")
class CoreChainIntegrationTest {

    private static final String L3_TOOL_ID = "core_l3_wipe_tool";
    private static final String SINK_TOOL_ID = "core_sink_write_tool";
    private static final String DEMO_TENANT = AgentRuntimeConfiguration.DEMO_TENANT;

    @Autowired
    private AgentRuntimeService runtimeService;

    @Autowired
    private AgentCatalog agentCatalog;

    @Autowired
    private DocumentIngestionPipeline ingestionPipeline;

    @Autowired
    private AgentToolRegistry agentToolRegistry;

    @Autowired
    private GovernanceFacade governanceFacade;

    @Autowired
    private ExecutionGateway executionGateway;

    @Autowired
    private TraceQueryService traceQueryService;

    @Autowired
    private AuditService auditService;

    @Autowired
    private MemoryService memoryService;

    @Autowired
    private MemoryCleanupService memoryCleanupService;

    @Autowired
    private ConversationContextService conversationContextService;

    @Autowired
    private EvaluationDatasetService evaluationDatasetService;

    @Autowired
    private RegressionTriggerService regressionTriggerService;

    @Autowired
    private EventBus eventBus;

    @Autowired
    private EvaluationTaskService evaluationTaskService;

    @Autowired
    private EvaluationTaskDispatcher dispatcher;

    @Autowired
    private EvaluationHistoryService historyService;

    @Test
    void reportAgentMultiRoundAutonomousExecutionProducesEventsTraceAndAudit() {
        String suffix = uniqueSuffix();
        String tenant = "core-chain-" + suffix;
        agentCatalog.enableForTenant(tenant, AgentCatalog.REPORT_GEN);
        ingestionPipeline.ingest(DocumentIngestionRequest.of(tenant, "report-2026q1.md",
                        "2026Q1 季度经营报告：本季度收入同比增长，成本环比下降，华东区回款风险需要重点关注。")
                .withDocumentId("core-report-doc-" + suffix)
                .withClassification(Classification.INTERNAL));

        String executionId = "exec-core-report-" + suffix;
        String traceId = "trace-core-report-" + suffix;
        AgentResult result = runtimeService.execute(AgentRequest.builder()
                .tenantId(tenant)
                .userId("u-core")
                .agentId(AgentCatalog.REPORT_GEN)
                .input("多轮自主执行：生成季度经营报告")
                .executionId(executionId)
                .traceId(traceId)
                .build());

        assertThat(result.succeeded()).isTrue();
        assertThat(result.iterations()).isEqualTo(3);
        assertThat(result.conclusion()).contains("季度经营报告").contains("已完成多轮自主执行");

        List<AgentEvent> toolCalls = eventsOf(result, AgentEventType.TOOL_CALL);
        assertThat(toolCalls).extracting(e -> String.valueOf(e.payload().get("toolId")))
                .containsExactly(PlatformToolCatalog.TOOL_EVIDENCE_SEARCH,
                        PlatformToolCatalog.TOOL_REPORT_GENERATE);

        AgentEvent evidenceResult = toolResult(result, PlatformToolCatalog.TOOL_EVIDENCE_SEARCH);
        assertThat(evidenceResult.payload().get("success")).isEqualTo(true);
        Map<String, Object> evidenceMetadata = metadata(evidenceResult);
        assertThat(evidenceMetadata).containsEntry("effect", "ALLOW")
                .containsEntry("riskLevel", "L0");
        assertThat(evidenceMetadata.get("credentialJti")).isNotNull();
        assertThat(evidenceMetadata.get("evidence")).isInstanceOf(List.class);
        assertThat((List<?>) evidenceMetadata.get("evidence")).isNotEmpty();

        List<AgentEvent> evidenceReferences = eventsOf(result, AgentEventType.EVIDENCE_REFERENCE);
        assertThat(evidenceReferences).isNotEmpty();
        assertThat(evidenceReferences).allMatch(e -> PlatformToolCatalog.TOOL_EVIDENCE_SEARCH
                .equals(e.payload().get("toolId")));

        AgentEvent reportResult = toolResult(result, PlatformToolCatalog.TOOL_REPORT_GENERATE);
        assertThat(reportResult.payload().get("success")).isEqualTo(true);
        Map<String, Object> reportMetadata = metadata(reportResult);
        assertThat(reportMetadata).containsEntry("effect", "ALLOW")
                .containsEntry("riskLevel", "L1");
        assertThat(reportMetadata.get("credentialJti")).isNotNull();
        Map<String, Object> reportPayload = JsonUtils.toMap(String.valueOf(reportResult.payload().get("content")));
        assertThat(String.valueOf(reportPayload.get("reportId"))).startsWith("report-");
        assertThat(String.valueOf(reportPayload.get("location")))
                .contains("harness-knowledge/" + tenant + "/reports/");
        assertThat(reportPayload.get("executionId")).isEqualTo(executionId);
        assertThat(reportPayload.get("title")).isEqualTo("2026Q1 季度经营报告");

        AgentEvent conclusionEvent = firstEvent(result, AgentEventType.CONCLUSION);
        assertThat(String.valueOf(conclusionEvent.payload().get("conclusion")))
                .contains("已完成多轮自主执行");

        TraceQueryService.TraceTree tree = traceQueryService.getTrace(traceId, tenant,
                ActorRole.TENANT_USER, "u-core");
        assertThat(tree.isComplete()).isTrue();
        assertThat(tree.spans()).extracting(SpanRecord::name)
                .contains(Tracer.SPAN_AGENT_EXECUTION, Tracer.SPAN_PLANNING, Tracer.SPAN_MODEL_REQUEST,
                        Tracer.SPAN_TOOL_DECISION, Tracer.SPAN_TOOL_CALL, Tracer.SPAN_EVIDENCE_RETRIEVAL,
                        Tracer.SPAN_CONCLUSION);
        assertThat(tree.spans()).allMatch(s -> traceId.equals(s.traceId()) && tenant.equals(s.tenantId()));

        List<AuditRecord> chain = auditService.queryByExecution(executionId, tenant,
                ActorRole.TENANT_USER, "u-core");
        assertThat(chain).extracting(AuditRecord::category)
                .contains(AuditService.CATEGORY_PLAN, AuditService.CATEGORY_EVIDENCE,
                        AuditService.CATEGORY_TOOL_DECISION, AuditService.CATEGORY_TOOL_RESULT,
                        AuditService.CATEGORY_CONCLUSION);
        assertThat(chain).allMatch(r -> tenant.equals(r.tenantId()) && traceId.equals(r.traceId())
                && executionId.equals(r.executionId()));
        assertThat(chain).filteredOn(r -> AuditService.CATEGORY_EVIDENCE.equals(r.category()))
                .allMatch(r -> !r.evidenceIds().isEmpty());
        assertThat(runtimeService.findExecution(tenant, executionId)).isPresent();
    }

    @Test
    void l3ToolIsPlanOnlyCropsFromModelToolsAndBlocksExecution() {
        String suffix = uniqueSuffix();
        String tenant = "core-chain-l3-" + suffix;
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

        assertThat(agentToolRegistry.isPlanOnly(L3_TOOL_ID)).isTrue();
        assertThat(agentToolRegistry.currentDefinition(L3_TOOL_ID)).isEmpty();
        assertThat(governanceFacade.registry().lookupPlanOnly(L3_TOOL_ID)).isPresent();
        assertThat(governanceFacade.registry().lookupExecutable(L3_TOOL_ID)).isEmpty();

        String l3AgentId = "core-l3-agent-" + suffix;
        agentCatalog.register(new AgentDefinition(l3AgentId, "核心链路 L3 测试 Agent", "验证 L3 高危工具拦截",
                "test", "report-gen", "你是核心链路 L3 拦截测试助手", Set.of("testing"), Set.of(L3_TOOL_ID),
                4, 4000, Duration.ofSeconds(10)));
        agentCatalog.enableForTenant(tenant, l3AgentId);

        String executionId = "exec-core-l3-" + suffix;
        String traceId = "trace-core-l3-" + suffix;
        AgentResult result = runtimeService.execute(AgentRequest.builder()
                .tenantId(tenant)
                .userId("u-l3")
                .agentId(l3AgentId)
                .input("L3高危工具拦截：销毁生产集群")
                .executionId(executionId)
                .traceId(traceId)
                .build());

        assertThat(result.succeeded()).isTrue();
        assertThat(result.conclusion()).contains("L3 高危工具拦截反馈");

        AgentEvent started = firstEvent(result, AgentEventType.EXECUTION_STARTED);
        assertThat(payloadList(started, "availableTools")).doesNotContain(L3_TOOL_ID);
        assertThat(eventsOf(result, AgentEventType.MODEL_REQUEST))
                .allSatisfy(e -> assertThat(payloadList(e, "tools")).doesNotContain(L3_TOOL_ID));

        List<AgentEvent> l3Calls = eventsOf(result, AgentEventType.TOOL_CALL).stream()
                .filter(e -> L3_TOOL_ID.equals(e.payload().get("toolId"))).toList();
        assertThat(l3Calls).hasSize(1);

        AgentEvent toolResult = toolResult(result, L3_TOOL_ID);
        assertThat(toolResult.payload().get("success")).isEqualTo(false);
        assertThat(toolResult.payload().get("errorCode")).isEqualTo(ErrorCode.TOOL_L3_FORBIDDEN.name());
        Map<String, Object> metadata = metadata(toolResult);
        assertThat(metadata.get("toolId")).isEqualTo(L3_TOOL_ID);
        assertThat(metadata.get("attempts")).isEqualTo(0);
        assertThat(metadata.get("retryable")).isEqualTo(false);
        assertThat(l3Invocations.get()).isZero();

        TraceQueryService.TraceTree tree = traceQueryService.getTrace(traceId, tenant,
                ActorRole.TENANT_USER, "u-l3");
        assertThat(tree.isComplete()).isTrue();
        List<SpanRecord> decisions = tree.spans().stream()
                .filter(s -> Tracer.SPAN_TOOL_DECISION.equals(s.name())).toList();
        assertThat(decisions).singleElement().satisfies(span -> {
            assertThat(span.isError()).isTrue();
            assertThat(span.attributes()).containsEntry("effect", "REJECT")
                    .containsEntry("errorCode", ErrorCode.TOOL_L3_FORBIDDEN.name())
                    .containsEntry("toolId", L3_TOOL_ID);
        });
    }

    @Test
    void taintSinkEscalationAndCredentialReplayAreBlocked() {
        String suffix = uniqueSuffix();
        String tenant = "core-chain-gov-" + suffix;
        AtomicInteger sinkInvocations = new AtomicInteger();
        agentToolRegistry.register(new ToolDefinition(
                        SINK_TOOL_ID, "敏感信息写入工具", "验证组合越权与凭据重放",
                        Map.of("type", "object"),
                        RiskLevel.L1,
                        ToolRegistry.requiredGuardrails("write", "reversible", "tenant", "INTERNAL", false),
                        "tenant", true),
                (arguments, context) -> {
                    sinkInvocations.incrementAndGet();
                    return Map.of("written", true);
                });

        Subject subject = new Subject("u-core", AgentCatalog.REPORT_GEN, tenant, ActorRole.TENANT_USER,
                "chain-core-" + suffix, 0, Set.of("*"), Set.of("*"), 1000L);
        Map<String, Object> params = Map.of("keyword", "normal");

        // 1. 污点数据流向敏感汇点：命中第 7 环组合越权拦截，不签发凭据且不执行下游
        String taintedTraceId = "trace-core-taint-" + suffix;
        String taintedExecutionId = "exec-core-taint-" + suffix;
        DecideRequest taintedRequest = new DecideRequest(subject, ToolObject.of(SINK_TOOL_ID, params),
                DecisionContext.standard().withTainted(true), taintedTraceId, taintedExecutionId);
        DecideResult tainted = governanceFacade.enforce(taintedRequest);
        assertThat(tainted.denied()).isTrue();
        assertThat(tainted.errorCode()).isEqualTo(ErrorCode.FORBIDDEN);
        assertThat(tainted.hitRing()).isEqualTo(DecideKernel.RING_7_TAINT_SINK);
        assertThat(tainted.hitRuleId()).isEqualTo("taint-sink");
        assertThat(tainted.denyRuleId()).isEqualTo("taint-sink");
        assertThat(tainted.reason()).contains("组合越权");
        assertThat(tainted.credential()).isNull();
        assertThat(tainted.ringTrace()).containsExactly(
                DecideKernel.RING_1_BLACKLIST, DecideKernel.RING_2_REGISTRATION,
                DecideKernel.RING_3_ROLE_RISK, DecideKernel.RING_4_TENANT,
                DecideKernel.RING_5_PARAMS, DecideKernel.RING_6_QUOTA,
                DecideKernel.RING_7_TAINT_SINK);

        assertThatThrownBy(() -> executionGateway.execute(taintedRequest))
                .isInstanceOf(HarnessException.class)
                .satisfies(ex -> {
                    HarnessException err = (HarnessException) ex;
                    assertThat(err.errorCode()).isEqualTo(ErrorCode.FORBIDDEN);
                    assertThat(err.details())
                            .containsEntry("toolId", SINK_TOOL_ID)
                            .containsEntry("hitRing", DecideKernel.RING_7_TAINT_SINK)
                            .containsEntry("hitRuleId", "taint-sink");
                });
        assertThat(sinkInvocations.get()).isZero();

        List<AuditRecord> taintedAudits = auditService.queryByExecution(taintedExecutionId, tenant,
                ActorRole.TENANT_USER, "u-core");
        assertThat(taintedAudits).filteredOn(r -> AuditService.CATEGORY_TOOL_DECISION.equals(r.category()))
                .singleElement().satisfies(record -> {
                    assertThat(record.summary()).contains("工具治理判定[DENY]");
                    assertThat(record.detail()).containsEntry("effect", "DENY")
                            .containsEntry("toolId", SINK_TOOL_ID)
                            .containsEntry("hitRing", DecideKernel.RING_7_TAINT_SINK);
                });

        // 2. 一次性凭据：正常核销成功，重复核销被重放拦截
        String allowTraceId = "trace-core-allow-" + suffix;
        String allowExecutionId = "exec-core-allow-" + suffix;
        DecideRequest allowRequest = new DecideRequest(subject, ToolObject.of(SINK_TOOL_ID, params),
                DecisionContext.standard(), allowTraceId, allowExecutionId);
        DecideResult allow1 = governanceFacade.enforce(allowRequest);
        assertThat(allow1.allowed()).isTrue();
        assertThat(allow1.credential()).isNotNull();
        String token1 = allow1.credential().token();
        assertThat(token1).startsWith(CredentialService.PREFIX);

        CredentialClaims claims = governanceFacade.credentials().consume(token1,
                CredentialService.audience(subject), SINK_TOOL_ID, allowTraceId, params);
        assertThat(claims.jti()).isEqualTo(allow1.credential().jti());
        assertThat(claims.tenantId()).isEqualTo(tenant);
        assertThat(claims.userId()).isEqualTo("u-core");
        assertThat(claims.agentId()).isEqualTo(AgentCatalog.REPORT_GEN);
        assertThat(claims.toolId()).isEqualTo(SINK_TOOL_ID);
        assertThat(claims.executionId()).isEqualTo(allowExecutionId);
        assertThat(claims.expiresAt()).isAfter(claims.issuedAt());

        assertThatThrownBy(() -> governanceFacade.credentials().consume(token1,
                CredentialService.audience(subject), SINK_TOOL_ID, allowTraceId, params))
                .isInstanceOf(HarnessException.class)
                .satisfies(ex -> {
                    HarnessException err = (HarnessException) ex;
                    assertThat(err.errorCode()).isEqualTo(ErrorCode.CREDENTIAL_REPLAYED);
                    assertThat(err.getMessage()).contains("禁止重放");
                });

        // 3. 篡改参数重放：参数摘要不匹配被拦截且不消耗 jti，原参数仍可正常核销
        DecideResult allow2 = governanceFacade.enforce(allowRequest);
        String token2 = allow2.credential().token();
        assertThat(token2).isNotEqualTo(token1);
        assertThatThrownBy(() -> governanceFacade.credentials().consume(token2,
                CredentialService.audience(subject), SINK_TOOL_ID, allowTraceId,
                Map.of("keyword", "tampered")))
                .isInstanceOf(HarnessException.class)
                .satisfies(ex -> {
                    HarnessException err = (HarnessException) ex;
                    assertThat(err.errorCode()).isEqualTo(ErrorCode.CREDENTIAL_MISMATCH);
                    assertThat(err.getMessage()).contains("篡改参数重放");
                });
        assertThat(governanceFacade.credentials().consume(token2, CredentialService.audience(subject),
                SINK_TOOL_ID, allowTraceId, params).jti()).isEqualTo(allow2.credential().jti());
    }

    @Test
    void memoryCleanupEmitsAuditReportAndIsolatesTenants() {
        String suffix = uniqueSuffix();
        String tenantA = "core-mem-" + suffix;
        String tenantB = "core-mem-control-" + suffix;
        String sessionA = "sess-core-" + suffix;
        String sessionB = "sess-core-control-" + suffix;
        String operator = "auditor-core";

        memoryService.saveAtomic(MemoryWriteRequest.builder()
                .tenantId(tenantA).domain("sales").type(MemoryType.PREFERENCE)
                .classification(MemoryClassification.INTERNAL)
                .content("核心链路记忆 " + suffix).confidence(0.9d).source("core_chain_test").build());
        memoryService.saveAtomic(MemoryWriteRequest.builder()
                .tenantId(tenantB).domain("sales").type(MemoryType.PREFERENCE)
                .classification(MemoryClassification.INTERNAL)
                .content("对照租户记忆 " + suffix).confidence(0.9d).source("core_chain_test").build());
        conversationContextService.append(tenantA, sessionA, "user", "核心链路对话消息");
        conversationContextService.append(tenantB, sessionB, "user", "对照租户对话消息");

        MemoryCleanupReport report = memoryCleanupService.cleanupTenant(tenantA, operator);
        assertThat(report.reportId()).startsWith("cleanup-");
        assertThat(report.scope()).isEqualTo(MemoryCleanupScope.TENANT);
        assertThat(report.tenantId()).isEqualTo(tenantA);
        assertThat(report.sessionId()).isNull();
        assertThat(report.operator()).isEqualTo(operator);
        assertThat(report.l2Count()).isEqualTo(1L);
        assertThat(report.cacheCount()).isEqualTo(1L);
        assertThat(report.memoryCount()).isEqualTo(1L);
        assertThat(report.totalCount()).isEqualTo(2L);
        assertThat(report.status()).isEqualTo(MemoryCleanupReport.STATUS_COMPLETED);
        assertThat(report.auditRecordId()).isNotBlank();
        assertThat(report.completedAt()).isAfterOrEqualTo(report.startedAt());

        AuditRecord cleanupAudit = auditService.findByCategory(MemoryCleanupService.AUDIT_CATEGORY_MEMORY_CLEANUP)
                .stream().filter(r -> report.auditRecordId().equals(r.id())).findFirst().orElseThrow();
        assertThat(cleanupAudit.tenantId()).isEqualTo(tenantA);
        assertThat(cleanupAudit.userId()).isEqualTo(operator);
        assertThat(cleanupAudit.summary()).contains("记忆清理完成")
                .contains("范围=TENANT")
                .contains("发起人=" + operator)
                .contains("状态=" + MemoryCleanupReport.STATUS_COMPLETED);
        assertThat(cleanupAudit.detail())
                .containsEntry("reportId", report.reportId())
                .containsEntry("scope", "TENANT")
                .containsEntry("tenantId", tenantA)
                .containsEntry("operator", operator)
                .containsEntry("status", MemoryCleanupReport.STATUS_COMPLETED)
                .containsEntry("startedAt", report.startedAt().toString())
                .containsEntry("completedAt", report.completedAt().toString());
        assertThat(String.valueOf(cleanupAudit.detail().get("l2Count"))).isEqualTo("1");
        assertThat(String.valueOf(cleanupAudit.detail().get("cacheCount"))).isEqualTo("1");
        assertThat(String.valueOf(cleanupAudit.detail().get("totalCount"))).isEqualTo("2");

        assertThat(memoryService.query(MemoryQuery.builder().tenantId(tenantA).includeInactive(true).build()))
                .isEmpty();
        assertThat(conversationContextService.load(tenantA, sessionA).recentMessages()).isEmpty();

        // 对照租户的记忆与会话上下文不受影响
        assertThat(memoryService.query(MemoryQuery.builder().tenantId(tenantB).includeInactive(true).build()))
                .isNotEmpty();
        assertThat(conversationContextService.load(tenantB, sessionB).recentMessages()).isNotEmpty();
    }

    @Test
    void changePublishedEventTriggersAsyncAgentRegressionAndUpdatesBaseline() {
        String suffix = uniqueSuffix();
        String tenant = DEMO_TENANT;
        EvalDataset dataset = evaluationDatasetService.createDataset(tenant, "核心链路回归集-" + suffix, "",
                EvaluationLayer.AGENT, AgentCatalog.REPORT_GEN, List.of(
                        EvalCase.agent("core-report-case", "生成季度经营报告",
                                List.of("确定性模型桩"), Set.of())), "v1");
        RegressionMapping mapping = regressionTriggerService.registerMapping(tenant, ChangeType.PROMPT,
                EvaluationLayer.AGENT, AgentCatalog.REPORT_GEN, dataset.datasetId(), 1);
        assertThat(mapping.enabled()).isTrue();

        String changeId = "chg-core-report-" + suffix;
        eventBus.publish(ChangePublishedEvent.of(tenant, changeId, ChangeType.PROMPT,
                AgentCatalog.REPORT_GEN, "核心链路提示词变更").toDomainEvent());

        List<EvalTask> tasks = evaluationTaskService.tasksForChange(tenant, changeId);
        assertThat(tasks).hasSize(1);
        EvalTask task = tasks.get(0);
        assertThat(task.layer()).isEqualTo(EvaluationLayer.AGENT);
        assertThat(task.agentId()).isEqualTo(AgentCatalog.REPORT_GEN);
        assertThat(task.trigger()).isEqualTo(EvalTrigger.CHANGE_REGRESSION);
        assertThat(task.datasetId()).isEqualTo(dataset.datasetId());
        assertThat(task.datasetVersion()).isEqualTo(1);

        EvalTask done = dispatcher.awaitTask(tenant, task.taskId(), Duration.ofSeconds(15));
        assertThat(done.status()).isEqualTo(EvalTaskStatus.COMPLETED);

        EvaluationReport report = evaluationTaskService.reportForTask(tenant, task.taskId());
        assertThat(report.changeId()).isEqualTo(changeId);
        assertThat(report.passed()).isTrue();
        assertThat(report.blocksRelease()).isFalse();
        assertThat(report.baselineUpdated()).isTrue();
        assertThat(report.regressed()).isFalse();
        assertThat(report.metrics().get(EvaluationMetricNames.AGENT_TASK_COMPLETION_RATE))
                .isCloseTo(1.0d, within(1e-9));
        assertThat(report.metrics().get(EvaluationMetricNames.TOOL_CALL_ACCURACY)).isCloseTo(1.0d, within(1e-9));
        assertThat(report.metrics().get(EvaluationMetricNames.CONCLUSION_QUALITY)).isCloseTo(1.0d, within(1e-9));
        assertThat(report.metrics().get(EvaluationMetricNames.CASE_PASS_RATE)).isCloseTo(1.0d, within(1e-9));
        assertThat(report.caseResults()).hasSize(1);
        assertThat(String.valueOf(report.caseResults().get(0).actual().get("conclusion")))
                .contains("确定性模型桩");
        assertThat(report.caseResults().get(0).executionId())
                .isEqualTo("eval-" + task.taskId() + "-core-report-case");

        assertThat(evaluationTaskService.findBaseline(tenant, EvaluationLayer.AGENT,
                dataset.datasetId(), AgentCatalog.REPORT_GEN)).isPresent();
        assertThat(evaluationTaskService.isReleaseBlocked(tenant, changeId)).isFalse();
        dispatcher.awaitIdle(Duration.ofSeconds(15));

        EvaluationHistory history = historyService.query(tenant, EvaluationLayer.AGENT,
                AgentCatalog.REPORT_GEN, dataset.datasetId(), null, null);
        assertThat(history.tasks()).extracting(EvalTask::taskId).contains(task.taskId());
        assertThat(history.trends().get(EvaluationMetricNames.CONCLUSION_QUALITY)).isNotEmpty();
        assertThat(history.trends().get(EvaluationMetricNames.CONCLUSION_QUALITY).get(0).value())
                .isCloseTo(1.0d, within(1e-9));
    }

    // ------------------------------------------------------------------ helpers

    @TestConfiguration(proxyBeanMethods = false)
    static class ScriptedModelTestConfiguration {

        @Bean
        @Primary
        AgentModel scriptedAgentModel(LlmGatewayService llmGatewayService, VirtualKeyService virtualKeyService) {
            return new ScriptedAgentModel(new GatewayAgentModel(llmGatewayService, virtualKeyService));
        }
    }

    /** 脚本化模型：按输入标记驱动多轮工具调用与 L3 拦截场景，其余请求委托真实网关确定性桩。 */
    static final class ScriptedAgentModel implements AgentModel {

        private final AgentModel delegate;

        ScriptedAgentModel(AgentModel delegate) {
            this.delegate = delegate;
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
                            List.of(ToolCallRequest.of(L3_TOOL_ID, Map.of("target", "prod-cluster"))), 15, 8);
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

    @SuppressWarnings("unchecked")
    private static Map<String, Object> metadata(AgentEvent event) {
        Object value = event.payload().get("metadata");
        return value instanceof Map<?, ?> map ? (Map<String, Object>) map : Map.of();
    }

    @SuppressWarnings("unchecked")
    private static List<Object> payloadList(AgentEvent event, String key) {
        Object value = event.payload().get(key);
        return value instanceof List<?> list ? (List<Object>) list : List.of();
    }

    private static String uniqueSuffix() {
        return UUID.randomUUID().toString().replace("-", "").substring(0, 8);
    }
}
