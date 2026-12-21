package com.jn.harness.agent;

import com.jn.harness.agent.catalog.AgentCatalog;
import com.jn.harness.agent.catalog.AgentDefinition;
import com.jn.harness.agent.events.ExecutionEventStream;
import com.jn.harness.agent.loop.AgentLoop;
import com.jn.harness.agent.loop.AgentRequest;
import com.jn.harness.agent.loop.AgentResult;
import com.jn.harness.agent.loop.AgentStatus;
import com.jn.harness.agent.loop.RetryPolicy;
import com.jn.harness.agent.middleware.MiddlewareChain;
import com.jn.harness.agent.middleware.ToolApprovalDecision;
import com.jn.harness.agent.middleware.ToolApprovalInterceptor;
import com.jn.harness.agent.middleware.ToolGovernanceMiddleware;
import com.jn.harness.agent.model.AgentModel;
import com.jn.harness.agent.model.ModelReply;
import com.jn.harness.agent.model.ToolCallRequest;
import com.jn.harness.agent.tools.AgentToolRegistry;
import com.jn.harness.common.context.ActorRole;
import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.error.HarnessException;
import com.jn.harness.governance.facade.GovernanceFacade;
import com.jn.harness.governance.gateway.ExecutionGateway;
import com.jn.harness.governance.model.RiskLevel;
import com.jn.harness.governance.model.ToolDefinition;
import com.jn.harness.governance.registry.ToolRegistry;
import com.jn.harness.infra.local.LocalAtomicStore;
import com.jn.harness.observability.audit.AuditRecord;
import com.jn.harness.observability.audit.AuditService;
import com.jn.harness.observability.metrics.MetricsService;
import com.jn.harness.observability.metrics.MetricsSnapshot;
import com.jn.harness.observability.trace.SpanRecord;
import com.jn.harness.observability.trace.SpanStore;
import com.jn.harness.observability.trace.TraceQueryService;
import com.jn.harness.observability.trace.Tracer;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 阶段 11（11.1 / 11.2）测试：Agent 完整执行链路的 span 树、审计链路与指标采集。 */
class AgentObservabilityTest {

    private static final String TENANT = "t-1";
    private static final String AGENT = "obs-agent";

    private static ToolDefinition toolDef(String id, RiskLevel risk, String required) {
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");
        if (required != null) {
            schema.put("required", List.of(required));
        }
        String sideEffect = risk == RiskLevel.L0 ? "read" : "write";
        return new ToolDefinition(id, id, "观测测试工具 " + id, schema, risk,
                ToolRegistry.requiredGuardrails(sideEffect, "reversible", "single", "internal", false),
                "tenant", true);
    }

    private static AgentDefinition definition() {
        return new AgentDefinition(AGENT, "观测测试 Agent", "观测测试专用 Agent", "test", "test-model",
                "你是测试助手", Set.of("test-domain"), Set.of("*"), 4, 4000, Duration.ofSeconds(5));
    }

    @Test
    void recordsFullSpanTreeAuditChainAndMetricsForAgentExecution() {
        SpanStore spanStore = new SpanStore();
        Tracer tracer = new Tracer(spanStore);
        AuditService audit = new AuditService();
        MetricsService metrics = new MetricsService();
        GovernanceFacade facade = GovernanceFacade.createDefault(new LocalAtomicStore());
        ExecutionGateway gateway = new ExecutionGateway(facade, audit, metrics, tracer);
        AgentToolRegistry tools = new AgentToolRegistry(facade, gateway);
        tools.register(toolDef("evidence_search", RiskLevel.L0, "query"), (args, ctx) -> {
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("answer", "按制度执行");
            result.put("evidence", List.of(Map.of("id", "doc-1", "title", "制度文档")));
            return result;
        });
        ExecutionEventStream events = new ExecutionEventStream();
        AgentCatalog catalog = new AgentCatalog();
        catalog.register(definition());
        catalog.enableForTenant(TENANT, AGENT);

        AgentModel model = request -> {
            boolean hasToolMessage = request.messages().stream()
                    .anyMatch(message -> "tool".equals(message.role()));
            if (!hasToolMessage) {
                return ModelReply.toolCalls("检索证据",
                        List.of(ToolCallRequest.of("evidence_search", Map.of("query", "refresh"))), 12, 8);
            }
            return ModelReply.text("结论：按证据执行", 9, 5);
        };
        ToolGovernanceMiddleware middleware = new ToolGovernanceMiddleware(tools, RetryPolicy.noRetry(), null, tracer);
        AgentLoop loop = new AgentLoop(catalog, model, tools, new MiddlewareChain().add(middleware), events,
                RetryPolicy.noRetry(), tracer, audit);

        AgentResult result = loop.execute(AgentRequest.builder()
                .tenantId(TENANT).userId("u-1").agentId(AGENT)
                .executionId("exec-obs-1").traceId("trace-obs-1").input("如何处理退款").build());

        assertThat(result.status()).isEqualTo(AgentStatus.COMPLETED);
        assertThat(result.conclusion()).isEqualTo("结论：按证据执行");

        List<SpanRecord> spans = spanStore.findByTrace("trace-obs-1");
        assertThat(spans).extracting(SpanRecord::name).contains(
                Tracer.SPAN_AGENT_EXECUTION, Tracer.SPAN_PLANNING, Tracer.SPAN_MODEL_REQUEST,
                Tracer.SPAN_TOOL_DECISION, Tracer.SPAN_TOOL_CALL, Tracer.SPAN_EVIDENCE_RETRIEVAL,
                Tracer.SPAN_CONCLUSION);
        assertThat(spans.stream().filter(s -> s.name().equals(Tracer.SPAN_PLANNING)).count()).isEqualTo(2);
        assertThat(spans.stream().filter(s -> s.name().equals(Tracer.SPAN_MODEL_REQUEST)).count()).isEqualTo(2);
        assertThat(spans.stream().filter(s -> s.name().equals(Tracer.SPAN_TOOL_DECISION)).count()).isEqualTo(1);
        assertThat(spans.stream().filter(s -> s.name().equals(Tracer.SPAN_TOOL_CALL)).count()).isEqualTo(1);
        assertThat(spans.stream().filter(s -> s.name().equals(Tracer.SPAN_EVIDENCE_RETRIEVAL)).count()).isEqualTo(1);
        assertThat(spans.stream().filter(s -> s.name().equals(Tracer.SPAN_CONCLUSION)).count()).isEqualTo(1);

        SpanRecord root = spans.stream().filter(s -> s.name().equals(Tracer.SPAN_AGENT_EXECUTION))
                .findFirst().orElseThrow();
        assertThat(root.parentSpanId()).isNull();
        assertThat(root.traceId()).isEqualTo("trace-obs-1");
        assertThat(root.executionId()).isEqualTo("exec-obs-1");
        assertThat(root.tenantId()).isEqualTo(TENANT);
        assertThat(root.agentId()).isEqualTo(AGENT);
        assertThat(root.status()).isEqualTo("OK");
        assertThat(spans).allSatisfy(span -> {
            assertThat(span.traceId()).isEqualTo("trace-obs-1");
            assertThat(span.tenantId()).isEqualTo(TENANT);
            assertThat(span.executionId()).isEqualTo("exec-obs-1");
            assertThat(span.agentId()).isEqualTo(AGENT);
        });
        assertThat(spans).filteredOn(s -> !s.name().equals(Tracer.SPAN_AGENT_EXECUTION))
                .allSatisfy(span -> assertThat(span.parentSpanId()).isEqualTo(root.spanId()));
        SpanRecord toolCall = spans.stream().filter(s -> s.name().equals(Tracer.SPAN_TOOL_CALL))
                .findFirst().orElseThrow();
        assertThat(toolCall.attributes()).containsEntry("toolId", "evidence_search")
                .containsEntry("success", true);
        SpanRecord decision = spans.stream().filter(s -> s.name().equals(Tracer.SPAN_TOOL_DECISION))
                .findFirst().orElseThrow();
        assertThat(decision.attributes()).containsEntry("toolId", "evidence_search")
                .containsEntry("effect", "ALLOW");
        SpanRecord evidenceSpan = spans.stream().filter(s -> s.name().equals(Tracer.SPAN_EVIDENCE_RETRIEVAL))
                .findFirst().orElseThrow();
        assertThat(evidenceSpan.attributes()).containsEntry("evidenceCount", 1)
                .containsEntry("toolId", "evidence_search");

        TraceQueryService queryService = new TraceQueryService(spanStore, audit);
        TraceQueryService.TraceTree tree = queryService.getTrace("trace-obs-1", TENANT, ActorRole.TENANT_USER, "u-1");
        assertThat(tree.isComplete()).isTrue();
        assertThat(tree.rootSpanId()).isEqualTo(root.spanId());
        assertThat(tree.spans()).hasSameSizeAs(spans);

        List<AuditRecord> records = audit.queryByExecution("exec-obs-1", TENANT, ActorRole.TENANT_USER, "u-1");
        assertThat(records).allSatisfy(record -> {
            assertThat(record.id()).isNotBlank();
            assertThat(record.executionId()).isEqualTo("exec-obs-1");
            assertThat(record.tenantId()).isEqualTo(TENANT);
            assertThat(record.userId()).isEqualTo("u-1");
            assertThat(record.agentId()).isEqualTo(AGENT);
            assertThat(record.traceId()).isEqualTo("trace-obs-1");
            assertThat(record.timestamp()).isNotNull();
        });
        assertThat(records.stream().filter(r -> AuditService.CATEGORY_PLAN.equals(r.category())).count())
                .isEqualTo(2);
        AuditRecord evidenceAudit = records.stream()
                .filter(r -> AuditService.CATEGORY_EVIDENCE.equals(r.category())).findFirst().orElseThrow();
        assertThat(evidenceAudit.evidenceIds()).containsExactly("doc-1");
        assertThat(evidenceAudit.summary()).contains("evidence_search");
        AuditRecord conclusionAudit = records.stream()
                .filter(r -> AuditService.CATEGORY_CONCLUSION.equals(r.category())).findFirst().orElseThrow();
        assertThat(conclusionAudit.conclusion()).isEqualTo("结论：按证据执行");
        assertThat(conclusionAudit.detail()).containsEntry("status", "COMPLETED");
        assertThat(records.stream().map(AuditRecord::category))
                .contains(AuditService.CATEGORY_TOOL_DECISION, AuditService.CATEGORY_TOOL_RESULT);

        assertThatThrownBy(() -> audit.queryByExecution("exec-obs-1", "t-other", ActorRole.TENANT_USER, "u-x"))
                .isInstanceOf(HarnessException.class)
                .extracting(ex -> ((HarnessException) ex).errorCode())
                .isEqualTo(ErrorCode.FORBIDDEN);

        metrics.recordModelCall(TENANT, AGENT, "test-model", 120, 12, 8, false, false, false);
        MetricsSnapshot snapshot = metrics.aggregate(TENANT, null, null);
        assertThat(snapshot.modelCalls()).isEqualTo(1);
        assertThat(snapshot.totalTokens()).isEqualTo(20);
        assertThat(snapshot.toolDecisions()).isEqualTo(1);
        assertThat(snapshot.toolRejections()).isZero();
        assertThat(snapshot.byAgent()).containsKey(AGENT);
        assertThat(snapshot.byAgent().get(AGENT).calls()).isEqualTo(1);
        assertThat(snapshot.byAgent().get(AGENT).tokens()).isEqualTo(20);
        assertThat(snapshot.byModel()).containsKey("test-model");
        assertThat(snapshot.byModel().get("test-model").calls()).isEqualTo(1);
    }

    @Test
    void recordsApprovalConfirmSpanWhenApprovalInterceptorConfirmsTool() {
        SpanStore spanStore = new SpanStore();
        Tracer tracer = new Tracer(spanStore);
        AuditService audit = new AuditService();
        GovernanceFacade facade = GovernanceFacade.createDefault(new LocalAtomicStore());
        ExecutionGateway gateway = new ExecutionGateway(facade, audit, null, tracer);
        AgentToolRegistry tools = new AgentToolRegistry(facade, gateway);
        tools.register(toolDef("refund_order", RiskLevel.L2, "orderId"), (args, ctx) -> "退款成功:" + args.get("orderId"));
        ExecutionEventStream events = new ExecutionEventStream();
        AgentCatalog catalog = new AgentCatalog();
        catalog.register(definition());
        catalog.enableForTenant(TENANT, AGENT);

        AgentModel model = request -> {
            boolean hasToolMessage = request.messages().stream()
                    .anyMatch(message -> "tool".equals(message.role()));
            if (!hasToolMessage) {
                return ModelReply.toolCalls("发起退款",
                        List.of(ToolCallRequest.of("refund_order", Map.of("orderId", "O-1"))), 10, 5);
            }
            return ModelReply.text("退款已完成", 5, 3);
        };
        ToolApprovalInterceptor interceptor = request -> {
            facade.approvals().approve(request.approvalTaskId(), "approver-1");
            return ToolApprovalDecision.approved("approver-1");
        };
        ToolGovernanceMiddleware middleware = new ToolGovernanceMiddleware(tools, RetryPolicy.noRetry(),
                interceptor, tracer);
        AgentLoop loop = new AgentLoop(catalog, model, tools, new MiddlewareChain().add(middleware), events,
                RetryPolicy.noRetry(), tracer, audit);

        AgentResult result = loop.execute(AgentRequest.builder()
                .tenantId(TENANT).userId("u-admin").agentId(AGENT).role(ActorRole.TENANT_ADMIN)
                .executionId("exec-approval-1").traceId("trace-approval-1").input("退款").build());

        assertThat(result.status()).isEqualTo(AgentStatus.COMPLETED);
        List<SpanRecord> spans = spanStore.findByTrace("trace-approval-1");
        SpanRecord approvalSpan = spans.stream()
                .filter(s -> s.name().equals(Tracer.SPAN_APPROVAL_CONFIRM)).findFirst().orElseThrow();
        assertThat(approvalSpan.parentSpanId()).isNotNull();
        assertThat(approvalSpan.attributes()).containsEntry("toolId", "refund_order")
                .containsEntry("decision", "APPROVED")
                .containsEntry("approver", "approver-1");

        List<AuditRecord> records = audit.queryByExecution("exec-approval-1", TENANT, ActorRole.TENANT_ADMIN, "u-admin");
        AuditRecord approvalAudit = records.stream()
                .filter(r -> AuditService.CATEGORY_APPROVAL.equals(r.category())).findFirst().orElseThrow();
        assertThat(approvalAudit.approver()).isEqualTo("approver-1");
        assertThat(approvalAudit.approvalDecision()).isEqualTo("APPROVED");
        assertThat(records.stream().filter(r -> AuditService.CATEGORY_TOOL_RESULT.equals(r.category())).count())
                .isEqualTo(1);
    }
}
