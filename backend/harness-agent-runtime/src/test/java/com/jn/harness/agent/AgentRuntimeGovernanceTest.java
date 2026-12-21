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
import com.jn.harness.agent.middleware.ToolGovernanceMiddleware;
import com.jn.harness.agent.model.AgentModel;
import com.jn.harness.agent.model.ModelReply;
import com.jn.harness.agent.model.ModelRequest;
import com.jn.harness.agent.model.ToolCallRequest;
import com.jn.harness.agent.model.ToolDescriptor;
import com.jn.harness.agent.tools.AgentToolRegistry;
import com.jn.harness.common.context.ActorRole;
import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.error.HarnessException;
import com.jn.harness.common.event.AgentEvent;
import com.jn.harness.common.event.AgentEventType;
import com.jn.harness.governance.facade.GovernanceFacade;
import com.jn.harness.governance.gateway.DownstreamContext;
import com.jn.harness.governance.gateway.ExecutionGateway;
import com.jn.harness.governance.model.RiskLevel;
import com.jn.harness.governance.model.ToolDefinition;
import com.jn.harness.governance.registry.ToolRegistry;
import com.jn.harness.infra.local.LocalAtomicStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 阶段 4（4.3–4.5）测试：可插拔工具注册与治理接入、模型与工具有限重试、
 * 垂直 Agent 配置化与租户隔离。
 */
class AgentRuntimeGovernanceTest {

    private static final String TENANT = "t-1";
    private static final String TEST_AGENT = "test-agent";

    private GovernanceFacade facade;
    private ExecutionGateway gateway;
    private AgentToolRegistry tools;
    private ExecutionEventStream events;
    private AgentCatalog catalog;

    @BeforeEach
    void setUp() {
        facade = GovernanceFacade.createDefault(new LocalAtomicStore());
        gateway = new ExecutionGateway(facade);
        tools = new AgentToolRegistry(facade, gateway);
        events = new ExecutionEventStream();
        catalog = new AgentCatalog();
        catalog.register(new AgentDefinition(TEST_AGENT, "测试 Agent", "治理测试专用 Agent", "test", "test-model",
                "你是测试助手", Set.of("test-domain"), Set.of("*"), 4, 4000, Duration.ofSeconds(5)));
        catalog.enableForTenant(TENANT, TEST_AGENT);
    }

    // ---------- 4.3 可插拔 Tool Registry 与治理接入 ----------

    @Test
    void newlyRegisteredToolIsVisibleAndInvokedThroughGovernanceGateway() {
        AtomicInteger handlerCalls = new AtomicInteger();
        AtomicReference<DownstreamContext> downstream = new AtomicReference<>();
        tools.register(toolDef("late_tool", RiskLevel.L1, "payload"), (args, ctx) -> {
            handlerCalls.incrementAndGet();
            downstream.set(ctx);
            return Map.of("received", args.get("payload"));
        });

        AtomicInteger modelCalls = new AtomicInteger();
        AtomicReference<ModelRequest> secondRequest = new AtomicReference<>();
        AgentModel model = req -> {
            if (modelCalls.incrementAndGet() == 1) {
                ToolDescriptor descriptor = req.tools().stream()
                        .filter(t -> t.toolId().equals("late_tool"))
                        .findFirst().orElseThrow();
                assertEquals(RiskLevel.L1, descriptor.riskLevel());
                assertEquals(List.of("payload"), descriptor.inputSchema().get("required"));
                return ModelReply.toolCalls("调用动态注册工具",
                        List.of(ToolCallRequest.of("late_tool", Map.of("payload", "hello"))), 1, 1);
            }
            secondRequest.set(req);
            return ModelReply.text("已完成", 1, 1);
        };

        AgentResult result = loop(model, RetryPolicy.fixed(3, 0)).execute(request());

        assertEquals(AgentStatus.COMPLETED, result.status());
        assertEquals(1, handlerCalls.get());
        assertNotNull(downstream.get());
        assertEquals("u-1", downstream.get().userId());
        assertEquals(TEST_AGENT, downstream.get().agentId());
        assertEquals(TENANT, downstream.get().tenantId());
        assertTrue(lastMessageContent(secondRequest.get()).contains("received"));

        AgentEvent toolResult = firstEvent(result, AgentEventType.TOOL_RESULT);
        assertEquals(true, toolResult.payload().get("success"));
        Map<String, Object> metadata = metadata(toolResult);
        assertEquals("ALLOW", metadata.get("effect"));
        assertEquals("L1", metadata.get("riskLevel"));
        assertNotNull(metadata.get("credentialJti"));
    }

    @Test
    void unknownToolFailureIsFedBackToModelAsStructuredObservation() {
        AtomicReference<ModelRequest> secondRequest = new AtomicReference<>();

        AgentResult result = loop(toolThenConclude("ghost_tool", Map.of(), secondRequest),
                RetryPolicy.fixed(3, 0)).execute(request());

        assertEquals(AgentStatus.COMPLETED, result.status());
        AgentEvent toolResult = firstEvent(result, AgentEventType.TOOL_RESULT);
        assertEquals(false, toolResult.payload().get("success"));
        assertEquals("TOOL_NOT_REGISTERED", toolResult.payload().get("errorCode"));
        assertTrue(lastMessageContent(secondRequest.get()).startsWith("[ghost_tool] ERROR[TOOL_NOT_REGISTERED]"));
        assertTrue(result.trace().stream()
                .anyMatch(s -> s.phase().equals("TOOL_RESULT") && !s.success()));
    }

    @Test
    void disabledToolIsHiddenAndExecutionRejectedAsToolDisabled() {
        AtomicInteger handlerCalls = new AtomicInteger();
        tools.register(toolDef("write_report", RiskLevel.L1, "content"), (args, ctx) -> {
            handlerCalls.incrementAndGet();
            return "written";
        });
        assertTrue(tools.disable("write_report"));

        AtomicInteger modelCalls = new AtomicInteger();
        Set<String> seenTools = ConcurrentHashMap.newKeySet();
        AtomicReference<ModelRequest> secondRequest = new AtomicReference<>();
        AgentModel model = req -> {
            if (modelCalls.incrementAndGet() == 1) {
                req.tools().forEach(t -> seenTools.add(t.toolId()));
                return ModelReply.toolCalls("尝试调用停用工具",
                        List.of(ToolCallRequest.of("write_report", Map.of("content", "x"))), 1, 1);
            }
            secondRequest.set(req);
            return ModelReply.text("已获知工具停用", 1, 1);
        };

        AgentResult result = loop(model, RetryPolicy.fixed(3, 0)).execute(request());

        assertEquals(AgentStatus.COMPLETED, result.status());
        assertFalse(seenTools.contains("write_report"));
        assertEquals(0, handlerCalls.get());
        AgentEvent toolResult = firstEvent(result, AgentEventType.TOOL_RESULT);
        assertEquals(false, toolResult.payload().get("success"));
        assertEquals("TOOL_DISABLED", toolResult.payload().get("errorCode"));
        assertTrue(lastMessageContent(secondRequest.get()).contains("ERROR[TOOL_DISABLED]"));
    }

    @Test
    void l3HighRiskToolIsPlanOnlyAndForbiddenInLoop() {
        AtomicInteger handlerCalls = new AtomicInteger();
        tools.register(toolDef("wipe_cluster", RiskLevel.L3), (args, ctx) -> {
            handlerCalls.incrementAndGet();
            return "should-not-run";
        });
        assertTrue(tools.isPlanOnly("wipe_cluster"));

        AtomicReference<ModelRequest> secondRequest = new AtomicReference<>();
        AgentResult result = loop(toolThenConclude("wipe_cluster", Map.of(), secondRequest),
                RetryPolicy.fixed(3, 0)).execute(request());

        assertEquals(AgentStatus.COMPLETED, result.status());
        assertEquals(0, handlerCalls.get());
        AgentEvent toolResult = firstEvent(result, AgentEventType.TOOL_RESULT);
        assertEquals(false, toolResult.payload().get("success"));
        assertEquals("TOOL_L3_FORBIDDEN", toolResult.payload().get("errorCode"));
        assertTrue(lastMessageContent(secondRequest.get()).contains("ERROR[TOOL_L3_FORBIDDEN]"));
        Object availableTools = firstEvent(result, AgentEventType.EXECUTION_STARTED)
                .payload().get("availableTools");
        assertTrue(availableTools instanceof List<?>);
        assertFalse(((List<?>) availableTools).contains("wipe_cluster"));
        assertTrue(facade.planOnlyTools().stream().anyMatch(t -> t.toolId().equals("wipe_cluster")));
    }

    @Test
    void l2ToolRejectedForTenantUserAndRequiresApprovalForTenantAdmin() {
        AtomicInteger handlerCalls = new AtomicInteger();
        tools.register(toolDef("refund_order", RiskLevel.L2, "orderId"), (args, ctx) -> {
            handlerCalls.incrementAndGet();
            return "refunded";
        });

        // 租户普通用户：L2 命中拒绝规则，拒绝优先
        AtomicReference<ModelRequest> userSecond = new AtomicReference<>();
        AgentResult userResult = loop(toolThenConclude("refund_order", Map.of("orderId", "O-1"), userSecond),
                RetryPolicy.fixed(3, 0)).execute(request());
        assertEquals(AgentStatus.COMPLETED, userResult.status());
        assertEquals(0, handlerCalls.get());
        AgentEvent userToolResult = firstEvent(userResult, AgentEventType.TOOL_RESULT);
        assertEquals(false, userToolResult.payload().get("success"));
        assertEquals("FORBIDDEN", userToolResult.payload().get("errorCode"));
        Map<String, Object> userMeta = metadata(userToolResult);
        assertEquals("3:role-risk", userMeta.get("hitRing"));
        assertEquals("deny-user-l2", userMeta.get("hitRuleId"));
        assertEquals("deny-user-l2", userMeta.get("denyRuleId"));
        assertEquals(false, userMeta.get("retryable"));
        assertTrue(lastMessageContent(userSecond.get()).contains("ERROR[FORBIDDEN]"));

        // 租户管理员：L2 进入环 8 人工审批，生成审批任务并转为结构化观察
        AtomicReference<ModelRequest> adminSecond = new AtomicReference<>();
        AgentRequest adminReq = AgentRequest.builder().tenantId(TENANT).userId("admin-1").agentId(TEST_AGENT)
                .input("退款审批测试").traceId("trace-admin").role(ActorRole.TENANT_ADMIN).build();
        AgentResult adminResult = loop(toolThenConclude("refund_order", Map.of("orderId", "O-2"), adminSecond),
                RetryPolicy.fixed(3, 0)).execute(adminReq);
        assertEquals(AgentStatus.COMPLETED, adminResult.status());
        assertEquals(0, handlerCalls.get());
        AgentEvent adminToolResult = firstEvent(adminResult, AgentEventType.TOOL_RESULT);
        assertEquals(false, adminToolResult.payload().get("success"));
        assertEquals("APPROVAL_REQUIRED", adminToolResult.payload().get("errorCode"));
        Map<String, Object> adminMeta = metadata(adminToolResult);
        assertEquals("REQUIRE_APPROVAL", adminMeta.get("effect"));
        assertEquals("WAITING_APPROVAL", adminMeta.get("approvalStatus"));
        assertEquals("L2", adminMeta.get("riskLevel"));
        Object taskId = adminMeta.get("approvalTaskId");
        assertNotNull(taskId);
        assertNotNull(facade.approvals().get(String.valueOf(taskId)));
        AgentEvent waiting = firstEvent(adminResult, AgentEventType.APPROVAL_WAITING);
        assertEquals(taskId, waiting.payload().get("approvalTaskId"));
        assertEquals("WAITING_APPROVAL", waiting.payload().get("status"));
        assertTrue(adminResult.trace().stream().anyMatch(s -> s.phase().equals("APPROVAL_WAITING")));
        assertTrue(lastMessageContent(adminSecond.get()).contains("ERROR[APPROVAL_REQUIRED]"));
    }

    @Test
    void toolOutsideAgentConfiguredSetIsRejectedEvenIfRegistered() {
        catalog.register(new AgentDefinition("restricted-agent", "受限 Agent", "仅允许特定工具", "test",
                "restricted-model", "你是受限助手", Set.of("test-domain"), Set.of("allowed_tool"),
                4, 4000, Duration.ofSeconds(5)));
        catalog.enableForTenant(TENANT, "restricted-agent");

        AtomicInteger allowedCalls = new AtomicInteger();
        AtomicInteger hiddenCalls = new AtomicInteger();
        tools.register(toolDef("allowed_tool", RiskLevel.L1, "x"), (args, ctx) -> {
            allowedCalls.incrementAndGet();
            return "allowed";
        });
        tools.register(toolDef("hidden_tool", RiskLevel.L1, "x"), (args, ctx) -> {
            hiddenCalls.incrementAndGet();
            return "hidden";
        });

        AtomicInteger modelCalls = new AtomicInteger();
        Set<String> seenTools = ConcurrentHashMap.newKeySet();
        AtomicReference<ModelRequest> secondRequest = new AtomicReference<>();
        AgentModel model = req -> {
            if (modelCalls.incrementAndGet() == 1) {
                req.tools().forEach(t -> seenTools.add(t.toolId()));
                return ModelReply.toolCalls("调用隐藏工具",
                        List.of(ToolCallRequest.of("hidden_tool", Map.of("x", "1"))), 1, 1);
            }
            secondRequest.set(req);
            return ModelReply.text("已获知工具被拒", 1, 1);
        };
        AgentRequest req = AgentRequest.builder().tenantId(TENANT).userId("u-1")
                .agentId("restricted-agent").input("受限工具集测试").traceId("trace-r").build();

        AgentResult result = loop(model, RetryPolicy.fixed(3, 0)).execute(req);

        assertEquals(AgentStatus.COMPLETED, result.status());
        assertTrue(seenTools.contains("allowed_tool"));
        assertFalse(seenTools.contains("hidden_tool"));
        assertEquals(0, hiddenCalls.get());
        assertEquals(0, allowedCalls.get());
        AgentEvent toolResult = firstEvent(result, AgentEventType.TOOL_RESULT);
        assertEquals(false, toolResult.payload().get("success"));
        assertEquals("TOOL_REJECTED", toolResult.payload().get("errorCode"));
        assertTrue(lastMessageContent(secondRequest.get()).contains("ERROR[TOOL_REJECTED]"));
    }

    @Test
    void tenantScopedToolIsOnlyAvailableToOwningTenant() {
        catalog.enableForTenant("t-2", TEST_AGENT);
        AtomicInteger t2Calls = new AtomicInteger();
        tools.registerForTenant("t-2", toolDef("tenant_only", RiskLevel.L1, "x"), (args, ctx) -> {
            t2Calls.incrementAndGet();
            return "tenant-ok";
        });

        // t-1：不可见，强制调用返回未注册
        AtomicInteger t1ModelCalls = new AtomicInteger();
        Set<String> t1Tools = ConcurrentHashMap.newKeySet();
        AtomicReference<ModelRequest> t1Second = new AtomicReference<>();
        AgentModel t1Model = req -> {
            if (t1ModelCalls.incrementAndGet() == 1) {
                req.tools().forEach(t -> t1Tools.add(t.toolId()));
                return ModelReply.toolCalls("跨租户调用",
                        List.of(ToolCallRequest.of("tenant_only", Map.of("x", "1"))), 1, 1);
            }
            t1Second.set(req);
            return ModelReply.text("已获知不可用", 1, 1);
        };
        AgentResult t1Result = loop(t1Model, RetryPolicy.fixed(3, 0)).execute(request());
        assertEquals(AgentStatus.COMPLETED, t1Result.status());
        assertFalse(t1Tools.contains("tenant_only"));
        assertEquals(0, t2Calls.get());
        assertEquals("TOOL_NOT_REGISTERED",
                firstEvent(t1Result, AgentEventType.TOOL_RESULT).payload().get("errorCode"));
        assertTrue(lastMessageContent(t1Second.get()).contains("ERROR[TOOL_NOT_REGISTERED]"));

        // t-2：可见且可正常调用
        AtomicInteger t2ModelCalls = new AtomicInteger();
        Set<String> t2Tools = ConcurrentHashMap.newKeySet();
        AtomicReference<ModelRequest> t2Second = new AtomicReference<>();
        AgentModel t2Model = req -> {
            if (t2ModelCalls.incrementAndGet() == 1) {
                req.tools().forEach(t -> t2Tools.add(t.toolId()));
                return ModelReply.toolCalls("本租户调用",
                        List.of(ToolCallRequest.of("tenant_only", Map.of("x", "1"))), 1, 1);
            }
            t2Second.set(req);
            return ModelReply.text("本租户完成", 1, 1);
        };
        AgentRequest t2Req = AgentRequest.builder().tenantId("t-2").userId("u-2").agentId(TEST_AGENT)
                .input("租户作用域工具").traceId("trace-t2").build();

        AgentResult t2Result = loop(t2Model, RetryPolicy.fixed(3, 0)).execute(t2Req);

        assertEquals(AgentStatus.COMPLETED, t2Result.status());
        assertTrue(t2Tools.contains("tenant_only"));
        assertEquals(1, t2Calls.get());
        AgentEvent t2ToolResult = firstEvent(t2Result, AgentEventType.TOOL_RESULT);
        assertEquals(true, t2ToolResult.payload().get("success"));
        assertEquals("ALLOW", metadata(t2ToolResult).get("effect"));
        assertTrue(lastMessageContent(t2Second.get()).contains("tenant-ok"));
    }

    // ---------- 4.4 模型与工具有限重试 ----------

    @Test
    void transientModelErrorIsRetriedThenSucceeds() {
        AtomicInteger calls = new AtomicInteger();
        AgentModel model = req -> {
            if (calls.incrementAndGet() == 1) {
                throw new HarnessException(ErrorCode.MODEL_UPSTREAM_ERROR, "上游 502");
            }
            return ModelReply.text("重试后成功", 2, 3);
        };

        AgentResult result = loop(model, RetryPolicy.fixed(3, 0)).execute(request());

        assertEquals(AgentStatus.COMPLETED, result.status());
        assertEquals(2, calls.get());
        assertEquals("重试后成功", result.conclusion());
        assertEquals(5, result.totalTokens());
        List<AgentEvent> modelRequests = eventsOf(result, AgentEventType.MODEL_REQUEST);
        assertEquals(2, modelRequests.size());
        assertEquals(1, modelRequests.get(0).payload().get("attempt"));
        assertEquals(2, modelRequests.get(1).payload().get("attempt"));
        List<AgentEvent> errors = eventsOf(result, AgentEventType.ERROR);
        assertEquals(1, errors.size());
        Map<String, Object> errorPayload = errors.get(0).payload();
        assertEquals("MODEL", errorPayload.get("stage"));
        assertEquals("MODEL_UPSTREAM_ERROR", errorPayload.get("errorCode"));
        assertEquals("上游 502", errorPayload.get("message"));
        assertEquals(true, errorPayload.get("retryable"));
        assertEquals(true, errorPayload.get("willRetry"));
        assertEquals(1, errorPayload.get("attempt"));
        assertEquals(3, errorPayload.get("maxAttempts"));
        assertTrue(result.trace().stream()
                .anyMatch(s -> s.phase().equals("ERROR") && !s.success()));
    }

    @Test
    void modelRetryExhaustionFailsWithLastError() {
        AtomicInteger calls = new AtomicInteger();
        AgentModel model = req -> {
            calls.incrementAndGet();
            throw new HarnessException(ErrorCode.MODEL_UPSTREAM_ERROR, "上游持续异常");
        };

        AgentResult result = loop(model, RetryPolicy.fixed(3, 0)).execute(request());

        assertEquals(AgentStatus.FAILED, result.status());
        assertEquals("MODEL_UPSTREAM_ERROR", result.errorCode());
        assertTrue(result.terminationReason().contains("模型调用失败"));
        assertTrue(result.terminationReason().contains("上游持续异常"));
        assertEquals(result.terminationReason(), result.errorMessage());
        assertEquals(3, calls.get());
        List<AgentEvent> errors = eventsOf(result, AgentEventType.ERROR);
        assertEquals(3, errors.size());
        assertEquals(true, errors.get(0).payload().get("willRetry"));
        assertEquals(true, errors.get(1).payload().get("willRetry"));
        assertEquals(false, errors.get(2).payload().get("willRetry"));
        assertEquals(3, eventsOf(result, AgentEventType.MODEL_REQUEST).size());
        assertFalse(result.trace().isEmpty());
        assertEquals(AgentEventType.EXECUTION_FINISHED, lastEvent(result).type());
    }

    @Test
    void nonRetryableModelErrorFailsImmediatelyWithoutRetry() {
        AtomicInteger calls = new AtomicInteger();
        AgentModel model = req -> {
            calls.incrementAndGet();
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "请求参数非法");
        };

        AgentResult result = loop(model, RetryPolicy.fixed(3, 0)).execute(request());

        assertEquals(AgentStatus.FAILED, result.status());
        assertEquals("VALIDATION_ERROR", result.errorCode());
        assertEquals(1, calls.get());
        List<AgentEvent> errors = eventsOf(result, AgentEventType.ERROR);
        assertEquals(1, errors.size());
        assertEquals(false, errors.get(0).payload().get("retryable"));
        assertEquals(false, errors.get(0).payload().get("willRetry"));
    }

    @Test
    void unexpectedModelRuntimeErrorWrappedAsInternalWithoutRetry() {
        AtomicInteger calls = new AtomicInteger();
        AgentModel model = req -> {
            calls.incrementAndGet();
            throw new IllegalStateException("模型适配器爆炸");
        };

        AgentResult result = loop(model, RetryPolicy.fixed(3, 0)).execute(request());

        assertEquals(AgentStatus.FAILED, result.status());
        assertEquals("INTERNAL_ERROR", result.errorCode());
        assertEquals(1, calls.get());
        assertTrue(result.terminationReason().contains("模型适配器爆炸"));
        List<AgentEvent> errors = eventsOf(result, AgentEventType.ERROR);
        assertEquals(1, errors.size());
        assertEquals("MODEL", errors.get(0).payload().get("stage"));
        assertEquals("INTERNAL_ERROR", errors.get(0).payload().get("errorCode"));
        assertEquals(false, errors.get(0).payload().get("retryable"));
        assertEquals(false, errors.get(0).payload().get("willRetry"));
    }

    @Test
    void transientToolErrorIsRetriedThenSucceeds() {
        AtomicInteger handlerCalls = new AtomicInteger();
        tools.register(toolDef("flaky_tool", RiskLevel.L1, "x"), (args, ctx) -> {
            if (handlerCalls.incrementAndGet() == 1) {
                throw new HarnessException(ErrorCode.TIMEOUT, "下游超时");
            }
            return Map.of("status", "recovered");
        });
        AtomicReference<ModelRequest> secondRequest = new AtomicReference<>();

        AgentResult result = loop(toolThenConclude("flaky_tool", Map.of("x", "1"), secondRequest),
                RetryPolicy.fixed(3, 0)).execute(request());

        assertEquals(AgentStatus.COMPLETED, result.status());
        assertEquals(2, handlerCalls.get());
        AgentEvent toolResult = firstEvent(result, AgentEventType.TOOL_RESULT);
        assertEquals(true, toolResult.payload().get("success"));
        Map<String, Object> metadata = metadata(toolResult);
        assertEquals(2, metadata.get("attempts"));
        assertEquals("ALLOW", metadata.get("effect"));
        assertNotNull(metadata.get("credentialJti"));
        assertTrue(lastMessageContent(secondRequest.get()).contains("recovered"));
    }

    @Test
    void toolRetryExhaustionFeedsStructuredErrorBackToModel() {
        AtomicInteger handlerCalls = new AtomicInteger();
        tools.register(toolDef("flaky_tool", RiskLevel.L1, "x"), (args, ctx) -> {
            handlerCalls.incrementAndGet();
            throw new HarnessException(ErrorCode.TIMEOUT, "下游持续超时");
        });
        AtomicReference<ModelRequest> secondRequest = new AtomicReference<>();

        AgentResult result = loop(toolThenConclude("flaky_tool", Map.of("x", "1"), secondRequest),
                RetryPolicy.fixed(2, 0)).execute(request());

        assertEquals(AgentStatus.COMPLETED, result.status());
        assertEquals(2, handlerCalls.get());
        AgentEvent toolResult = firstEvent(result, AgentEventType.TOOL_RESULT);
        assertEquals(false, toolResult.payload().get("success"));
        assertEquals("TIMEOUT", toolResult.payload().get("errorCode"));
        Map<String, Object> metadata = metadata(toolResult);
        assertEquals(true, metadata.get("retryable"));
        assertEquals(true, metadata.get("retriesExhausted"));
        assertEquals(2, metadata.get("attempts"));
        assertTrue(lastMessageContent(secondRequest.get()).contains("ERROR[TIMEOUT]"));
    }

    @Test
    void nonRetryableToolErrorIsNotRetried() {
        AtomicInteger handlerCalls = new AtomicInteger();
        tools.register(toolDef("strict_tool", RiskLevel.L1, "x"), (args, ctx) -> {
            handlerCalls.incrementAndGet();
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "参数非法");
        });
        AtomicReference<ModelRequest> secondRequest = new AtomicReference<>();

        AgentResult result = loop(toolThenConclude("strict_tool", Map.of("x", "1"), secondRequest),
                RetryPolicy.fixed(3, 0)).execute(request());

        assertEquals(AgentStatus.COMPLETED, result.status());
        assertEquals(1, handlerCalls.get());
        AgentEvent toolResult = firstEvent(result, AgentEventType.TOOL_RESULT);
        assertEquals(false, toolResult.payload().get("success"));
        assertEquals("VALIDATION_ERROR", toolResult.payload().get("errorCode"));
        Map<String, Object> metadata = metadata(toolResult);
        assertEquals(false, metadata.get("retryable"));
        assertEquals(1, metadata.get("attempts"));
        assertNull(metadata.get("retriesExhausted"));
        assertTrue(lastMessageContent(secondRequest.get()).contains("ERROR[VALIDATION_ERROR]"));
    }

    // ---------- 4.5 垂直 Agent 配置化与租户隔离 ----------

    @Test
    void builtinCatalogDefinesSixVerticalAgents() {
        AgentCatalog builtin = new AgentCatalog();

        assertEquals(6, builtin.list().size());
        Set<String> expectedIds = Set.of(AgentCatalog.REPORT_GEN, AgentCatalog.RAG_CHAT,
                AgentCatalog.CUSTOMER_FOLLOWUP, AgentCatalog.STRESS_ORCHESTRATION,
                AgentCatalog.DEFECT_TRIAGE, AgentCatalog.CASE_HEAL);
        assertEquals(expectedIds, builtin.list().stream().map(AgentDefinition::agentId)
                .collect(Collectors.toSet()));
        for (AgentDefinition definition : builtin.list()) {
            assertEquals(definition.agentId(), definition.logicalModel());
            assertFalse(definition.systemPrompt().isBlank());
            assertFalse(definition.skillDomains().isEmpty());
            assertFalse(definition.tools().isEmpty());
            assertTrue(definition.maxIterations() > 0);
            assertTrue(definition.tokenBudget() > 0);
            assertNotNull(definition.timeout());
        }
        assertEquals(Set.of("evidence_search", "metric_query", "report_generate", "read_skill", "search_skill"),
                builtin.get(AgentCatalog.REPORT_GEN).orElseThrow().tools());
        assertEquals(Set.of("evidence_search", "graph_query", "metric_query", "read_skill", "search_skill"),
                builtin.get(AgentCatalog.RAG_CHAT).orElseThrow().tools());
        assertEquals(Set.of("customer_profile", "followup_draft", "memory_add", "read_skill", "search_skill"),
                builtin.get(AgentCatalog.CUSTOMER_FOLLOWUP).orElseThrow().tools());
        assertEquals(Set.of("stress_plan", "sandbox_execute", "report_generate", "read_skill", "search_skill"),
                builtin.get(AgentCatalog.STRESS_ORCHESTRATION).orElseThrow().tools());
        assertEquals(Set.of("log_query", "code_search", "evidence_search", "read_skill", "search_skill"),
                builtin.get(AgentCatalog.DEFECT_TRIAGE).orElseThrow().tools());
        assertEquals(Set.of("case_read", "case_update", "sandbox_execute", "read_skill", "search_skill"),
                builtin.get(AgentCatalog.CASE_HEAL).orElseThrow().tools());
    }

    @Test
    void agentEnablementIsTenantIsolatedAndUnexecutedAgentRejected() {
        AgentCatalog isolated = new AgentCatalog();
        isolated.enableForTenant("t-a", AgentCatalog.REPORT_GEN);
        isolated.enableForTenant("t-b", AgentCatalog.RAG_CHAT);

        assertTrue(isolated.isEnabledForTenant("t-a", AgentCatalog.REPORT_GEN));
        assertFalse(isolated.isEnabledForTenant("t-a", AgentCatalog.RAG_CHAT));
        assertTrue(isolated.isEnabledForTenant("t-b", AgentCatalog.RAG_CHAT));
        assertFalse(isolated.isEnabledForTenant("t-b", AgentCatalog.REPORT_GEN));
        assertEquals(List.of(AgentCatalog.REPORT_GEN),
                isolated.listForTenant("t-a").stream().map(AgentDefinition::agentId).toList());
        assertEquals(List.of(AgentCatalog.RAG_CHAT),
                isolated.listForTenant("t-b").stream().map(AgentDefinition::agentId).toList());
        assertEquals(AgentCatalog.REPORT_GEN, isolated.require("t-a", AgentCatalog.REPORT_GEN).agentId());

        HarnessException crossTenant = assertThrows(HarnessException.class,
                () -> isolated.require("t-b", AgentCatalog.REPORT_GEN));
        assertEquals(ErrorCode.FORBIDDEN, crossTenant.errorCode());
        assertEquals("t-b", crossTenant.details().get("tenantId"));
        assertEquals(AgentCatalog.REPORT_GEN, crossTenant.details().get("agentId"));

        HarnessException unknown = assertThrows(HarnessException.class,
                () -> isolated.require("t-a", "missing-agent"));
        assertEquals(ErrorCode.NOT_FOUND, unknown.errorCode());
        HarnessException enableUnknown = assertThrows(HarnessException.class,
                () -> isolated.enableForTenant("t-a", "missing-agent"));
        assertEquals(ErrorCode.NOT_FOUND, enableUnknown.errorCode());

        assertTrue(isolated.disableForTenant("t-b", AgentCatalog.RAG_CHAT));
        assertFalse(isolated.disableForTenant("t-b", AgentCatalog.RAG_CHAT));
        HarnessException disabled = assertThrows(HarnessException.class,
                () -> isolated.require("t-b", AgentCatalog.RAG_CHAT));
        assertEquals(ErrorCode.FORBIDDEN, disabled.errorCode());

        AgentLoop isolatedLoop = new AgentLoop(isolated, req -> ModelReply.text("不应执行", 0, 0), tools,
                new MiddlewareChain(), new ExecutionEventStream(), RetryPolicy.noRetry());
        AgentRequest forbiddenReq = AgentRequest.builder().tenantId("t-b").userId("u-b")
                .agentId(AgentCatalog.REPORT_GEN).input("未启用 Agent").build();
        HarnessException denied = assertThrows(HarnessException.class,
                () -> isolatedLoop.execute(forbiddenReq));
        assertEquals(ErrorCode.FORBIDDEN, denied.errorCode());
    }

    // ---------- helpers ----------

    private AgentLoop loop(AgentModel model, RetryPolicy policy) {
        MiddlewareChain chain = new MiddlewareChain().add(new ToolGovernanceMiddleware(tools, policy));
        return new AgentLoop(catalog, model, tools, chain, events, policy);
    }

    private AgentRequest request() {
        return AgentRequest.builder().tenantId(TENANT).userId("u-1").agentId(TEST_AGENT)
                .input("治理测试任务").traceId("trace-g").build();
    }

    private AgentModel toolThenConclude(String toolId, Map<String, Object> arguments,
                                        AtomicReference<ModelRequest> secondRequest) {
        AtomicInteger calls = new AtomicInteger();
        return req -> {
            if (calls.incrementAndGet() == 1) {
                return ModelReply.toolCalls("执行工具", List.of(ToolCallRequest.of(toolId, arguments)), 1, 1);
            }
            secondRequest.set(req);
            return ModelReply.text("已根据工具观察完成结论", 1, 1);
        };
    }

    private static ToolDefinition toolDef(String id, RiskLevel risk, String... required) {
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");
        if (required.length > 0) {
            schema.put("required", List.of(required));
        }
        String sideEffect = risk == RiskLevel.L0 ? "read" : "write";
        return new ToolDefinition(id, id, "测试工具 " + id, schema, risk,
                ToolRegistry.requiredGuardrails(sideEffect, "reversible", "single", "internal", false),
                "tenant", true);
    }

    private static AgentEvent firstEvent(AgentResult result, AgentEventType type) {
        return result.events().stream().filter(e -> e.type() == type).findFirst().orElseThrow();
    }

    private static List<AgentEvent> eventsOf(AgentResult result, AgentEventType type) {
        return result.events().stream().filter(e -> e.type() == type).toList();
    }

    private static AgentEvent lastEvent(AgentResult result) {
        return result.events().get(result.events().size() - 1);
    }

    private static String lastMessageContent(ModelRequest request) {
        return request.messages().get(request.messages().size() - 1).content();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> metadata(AgentEvent event) {
        return (Map<String, Object>) event.payload().get("metadata");
    }
}
