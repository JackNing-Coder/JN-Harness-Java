package com.jn.harness.app;

import com.jn.harness.agent.catalog.AgentCatalog;
import com.jn.harness.agent.catalog.AgentDefinition;
import com.jn.harness.agent.events.ExecutionEventStream;
import com.jn.harness.agent.execution.AgentRuntimeService;
import com.jn.harness.agent.execution.ExecutionStore;
import com.jn.harness.agent.loop.AgentLoop;
import com.jn.harness.agent.loop.AgentResult;
import com.jn.harness.agent.loop.AgentStatus;
import com.jn.harness.agent.loop.RetryPolicy;
import com.jn.harness.agent.middleware.MiddlewareChain;
import com.jn.harness.agent.model.AgentModel;
import com.jn.harness.agent.model.ModelReply;
import com.jn.harness.agent.model.ToolCallRequest;
import com.jn.harness.agent.tools.AgentToolRegistry;
import com.jn.harness.common.context.ActorRole;
import com.jn.harness.governance.approval.ApprovalStatus;
import com.jn.harness.governance.facade.GovernanceFacade;
import com.jn.harness.governance.model.RiskLevel;
import com.jn.harness.governance.model.ToolDefinition;
import com.jn.harness.governance.registry.ToolRegistry;
import com.jn.harness.protocol.agui.AgUiBridge;
import com.jn.harness.protocol.agui.AgUiCommand;
import com.jn.harness.protocol.agui.AgUiCommandResult;
import com.jn.harness.protocol.agui.AgUiCommandType;
import com.jn.harness.protocol.agui.AgUiEvent;
import com.jn.harness.protocol.agui.AgUiRunHandle;
import com.jn.harness.protocol.agui.AgUiRunRequest;
import com.jn.harness.protocol.agui.AgUiRunService;
import com.jn.harness.protocol.support.ProtocolTimeoutConfig;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 阶段 9（9.1-9.6）AG-UI 审批闭环装配集成测试：
 * 使用应用真实装配的工具注册表、治理门面、执行事件流、治理中间件链（含 AgUiBridge 审批拦截器）与协议超时配置，
 * 验证 L2 工具触发的人工审批等待事件，以及 confirm / reject / interrupt 三类上行命令对执行流程的实际影响。
 */
@SpringBootTest
@ActiveProfiles("local")
class ProtocolAgUiApprovalTest {

    private static final String TENANT = "agui-approval-tenant";
    private static final String AGENT_ID = "app-agui-approval-agent";
    private static final String TOOL_ID = "app_agui_refund_order";
    private static final String RUN_INPUT = "需要审批的退款任务";

    private static final AtomicInteger TOOL_CALLS = new AtomicInteger();
    private static final AtomicBoolean TOOL_REGISTERED = new AtomicBoolean(false);

    @Autowired
    private AgentToolRegistry registry;

    @Autowired
    private GovernanceFacade governanceFacade;

    @Autowired
    private ExecutionEventStream events;

    @Autowired
    private MiddlewareChain middlewareChain;

    @Autowired
    private AgUiBridge bridge;

    @Autowired
    private ProtocolTimeoutConfig timeoutConfig;

    @BeforeEach
    void setUp() {
        TOOL_CALLS.set(0);
        ensureToolRegistered();
    }

    // ------------------------------------------------------------------ 审批确认

    @Test
    void confirmCommandApprovesPendingCallAndResumesExecution() throws Exception {
        assertNotNull(timeoutConfig);
        try (Stack stack = new Stack()) {
            String executionId = "exec-app-agui-confirm-" + uniqueSuffix();
            AgUiRunHandle handle = stack.start(executionId);

            AgUiEvent waiting = awaitEvent(executionId, "approval.waiting", 5000);
            assertEquals(TOOL_ID, waiting.data().get("toolId"));
            assertEquals("WAITING_APPROVAL", waiting.data().get("status"));
            assertEquals("L2", waiting.data().get("riskLevel"));
            assertEquals("L2 高风险工具需要人工审批", waiting.data().get("reason"));
            assertNotNull(waiting.data().get("callId"));
            String taskId = String.valueOf(waiting.data().get("approvalTaskId"));
            assertFalse(taskId.isBlank());
            assertTrue(bridge.hasPendingApproval(executionId));

            AgUiCommand command = bridge.commandParser().parseJson(
                    "{\"type\":\"confirm-approval\",\"executionId\":\"" + executionId
                            + "\",\"approvalTaskId\":\"" + taskId
                            + "\",\"approver\":\"admin-app\",\"reason\":\"同意\"}");
            assertEquals(AgUiCommandType.CONFIRM_APPROVAL, command.type());
            AgUiCommandResult commandResult = bridge.handleCommand(executionId, command);
            assertTrue(commandResult.accepted());
            assertEquals("CONFIRM_APPROVAL", commandResult.type());
            assertEquals(executionId, commandResult.executionId());
            assertEquals(taskId, commandResult.approvalTaskId());
            assertEquals("APPROVED", commandResult.status());
            assertEquals("审批确认已生效，流程恢复执行", commandResult.message());

            AgentResult result = handle.await(Duration.ofSeconds(5));
            assertTrue(result.succeeded());
            assertEquals(AgentStatus.COMPLETED, result.status());
            assertEquals("已完成审批流程", result.conclusion());
            assertEquals(1, TOOL_CALLS.get(), "审批确认后工具应被真实执行一次");

            List<AgUiEvent> history = bridge.history(executionId);
            List<AgUiEvent> waitingEvents = eventsOfType(history, "approval.waiting");
            assertEquals(1, waitingEvents.size());

            AgUiEvent resolved = firstOfType(history, "approval.resolved");
            assertEquals("APPROVED", resolved.data().get("status"));
            assertEquals("admin-app", resolved.data().get("approver"));
            assertEquals("同意", resolved.data().get("reason"));
            assertEquals(TOOL_ID, resolved.data().get("toolId"));
            assertEquals(taskId, resolved.data().get("approvalTaskId"));

            AgUiEvent toolResult = firstOfType(history, "tool.result");
            assertEquals(Boolean.TRUE, toolResult.data().get("success"));
            assertTrue(String.valueOf(toolResult.data().get("content")).contains("refunded"),
                    "工具结果应包含执行返回内容: " + toolResult.data().get("content"));
            Map<String, Object> metadata = metadataOf(toolResult);
            assertEquals("ALLOW", metadata.get("effect"));
            assertEquals("L2", metadata.get("riskLevel"));
            assertEquals(taskId, metadata.get("hitRuleId"));
            assertEquals("admin-app", metadata.get("approver"));
            assertEquals("APPROVED", metadata.get("approvalDecision"));
            assertFalse(String.valueOf(metadata.get("credentialJti")).isBlank(),
                    "审批通过后应签发工具调用凭证");

            AgUiEvent terminal = history.get(history.size() - 1);
            assertEquals("run.finished", terminal.type());
            assertTrue(terminal.terminal());
            assertEquals("COMPLETED", terminal.data().get("status"));

            assertFalse(bridge.hasPendingApproval(executionId));
            assertEquals(ApprovalStatus.CONSUMED, governanceFacade.approvals().effectiveStatus(taskId));
        }
    }

    // ------------------------------------------------------------------ 审批拒绝

    @Test
    void rejectCommandTerminatesCallWithoutExecutingTool() throws Exception {
        try (Stack stack = new Stack()) {
            String executionId = "exec-app-agui-reject-" + uniqueSuffix();
            AgUiRunHandle handle = stack.start(executionId);
            String taskId = awaitApprovalTask(executionId, 5000);

            AgUiCommand command = bridge.commandParser().parseJson(
                    "{\"type\":\"reject-approval\",\"executionId\":\"" + executionId
                            + "\",\"approvalTaskId\":\"" + taskId
                            + "\",\"approver\":\"admin-app\",\"reason\":\"风险过高\"}");
            assertEquals(AgUiCommandType.REJECT_APPROVAL, command.type());
            AgUiCommandResult commandResult = bridge.handleCommand(executionId, command);
            assertTrue(commandResult.accepted());
            assertEquals("REJECT_APPROVAL", commandResult.type());
            assertEquals(taskId, commandResult.approvalTaskId());
            assertEquals("REJECTED", commandResult.status());
            assertEquals("审批已拒绝，调用已终止", commandResult.message());

            AgentResult result = handle.await(Duration.ofSeconds(5));
            assertTrue(result.succeeded());
            assertEquals(AgentStatus.COMPLETED, result.status());
            assertEquals("已完成审批流程", result.conclusion());
            assertEquals(0, TOOL_CALLS.get(), "审批拒绝后工具不应被执行");

            List<AgUiEvent> history = bridge.history(executionId);
            AgUiEvent resolved = firstOfType(history, "approval.resolved");
            assertEquals("REJECTED", resolved.data().get("status"));
            assertEquals("admin-app", resolved.data().get("approver"));
            assertEquals("风险过高", resolved.data().get("reason"));
            assertEquals(TOOL_ID, resolved.data().get("toolId"));
            assertEquals(taskId, resolved.data().get("approvalTaskId"));

            AgUiEvent toolResult = firstOfType(history, "tool.result");
            assertEquals(Boolean.FALSE, toolResult.data().get("success"));
            assertEquals("APPROVAL_REJECTED", toolResult.data().get("errorCode"));
            assertTrue(String.valueOf(toolResult.data().get("content")).contains("风险过高"),
                    "拒绝原因应回传至工具结果: " + toolResult.data().get("content"));
            Map<String, Object> metadata = metadataOf(toolResult);
            assertEquals("L2", metadata.get("riskLevel"));
            assertEquals("admin-app", metadata.get("approver"));
            assertFalse(metadata.containsKey("credentialJti"), "审批拒绝不应签发工具调用凭证");

            assertFalse(bridge.hasPendingApproval(executionId));
            assertEquals(ApprovalStatus.REJECTED, governanceFacade.approvals().effectiveStatus(taskId));
        }
    }

    // ------------------------------------------------------------------ 人工中断

    @Test
    void interruptCommandCancelsExecutionAndPendingApproval() throws Exception {
        try (Stack stack = new Stack()) {
            String executionId = "exec-app-agui-interrupt-" + uniqueSuffix();
            AgUiRunHandle handle = stack.start(executionId);
            String taskId = awaitApprovalTask(executionId, 5000);

            AgUiCommand command = bridge.commandParser().parseJson(
                    "{\"type\":\"interrupt\",\"executionId\":\"" + executionId + "\"}");
            assertEquals(AgUiCommandType.INTERRUPT, command.type());
            AgUiCommandResult commandResult = bridge.handleCommand(executionId, command);
            assertTrue(commandResult.accepted());
            assertEquals("INTERRUPT", commandResult.type());
            assertEquals("INTERRUPTED", commandResult.status());
            assertEquals(taskId, commandResult.approvalTaskId());
            assertTrue(commandResult.message().contains("已中断执行并终止 1 个待审批调用"),
                    "中断结果应说明终止的待审批调用数量: " + commandResult.message());

            AgentResult result = handle.await(Duration.ofSeconds(5));
            assertFalse(result.succeeded());
            assertEquals(AgentStatus.CANCELLED, result.status());
            assertEquals("CANCELLED", result.errorCode());
            assertEquals("执行已取消", result.terminationReason());
            assertEquals(0, TOOL_CALLS.get(), "执行中断后工具不应被执行");

            List<AgUiEvent> history = bridge.history(executionId);
            AgUiEvent resolved = firstOfType(history, "approval.resolved");
            assertEquals("INTERRUPTED", resolved.data().get("status"));
            assertEquals("agui-operator", resolved.data().get("approver"));
            assertEquals("工作台人工中断", resolved.data().get("reason"));
            assertEquals(TOOL_ID, resolved.data().get("toolId"));
            assertEquals(taskId, resolved.data().get("approvalTaskId"));

            AgUiEvent toolResult = firstOfType(history, "tool.result");
            assertEquals(Boolean.FALSE, toolResult.data().get("success"));
            assertEquals("CANCELLED", toolResult.data().get("errorCode"));
            assertTrue(String.valueOf(toolResult.data().get("content")).contains("工作台人工中断"),
                    "中断原因应回传至工具结果: " + toolResult.data().get("content"));
            Map<String, Object> metadata = metadataOf(toolResult);
            assertEquals("L2", metadata.get("riskLevel"));
            assertFalse(metadata.containsKey("approver"), "中断结果不应记录审批人");
            assertFalse(metadata.containsKey("credentialJti"), "中断结果不应签发工具调用凭证");

            AgUiEvent terminal = history.get(history.size() - 1);
            assertEquals("run.finished", terminal.type());
            assertTrue(terminal.terminal());
            assertEquals("CANCELLED", terminal.data().get("status"));
            assertEquals("CANCELLED", terminal.data().get("errorCode"));

            assertFalse(bridge.hasPendingApproval(executionId));
            assertEquals(ApprovalStatus.REJECTED, governanceFacade.approvals().effectiveStatus(taskId));
        }
    }

    // ------------------------------------------------------------------ helpers

    private void ensureToolRegistered() {
        if (!TOOL_REGISTERED.compareAndSet(false, true)) {
            return;
        }
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");
        schema.put("required", List.of("orderId"));
        registry.registerForTenant(TENANT, new ToolDefinition(TOOL_ID, "AG-UI 装配验证退款工具",
                        "L2 退款工具", schema, RiskLevel.L2,
                        ToolRegistry.requiredGuardrails("write", "reversible", "single", "internal", false),
                        "tenant", true),
                (arguments, context) -> {
                    TOOL_CALLS.incrementAndGet();
                    return Map.of("status", "refunded");
                });
    }

    private final class Stack implements AutoCloseable {

        final AgUiRunService runService;

        Stack() {
            AgentCatalog localCatalog = new AgentCatalog();
            localCatalog.register(AgentDefinition.of(AGENT_ID, "AG-UI 装配验证 Agent",
                    "验证 AG-UI 审批闭环的测试 Agent", "test", "rag-chat",
                    "你是审批流程验证助手", Set.of("test"), Set.of(TOOL_ID)));
            localCatalog.enableForTenant(TENANT, AGENT_ID);

            AgentModel model = request -> {
                boolean hasToolMessage = request.messages().stream()
                        .anyMatch(message -> "tool".equals(message.role()));
                if (hasToolMessage) {
                    return ModelReply.text("已完成审批流程", 1, 1);
                }
                return ModelReply.toolCalls("发起退款审批",
                        List.of(ToolCallRequest.of(TOOL_ID, Map.of("orderId", "O-APP-1"))), 1, 1);
            };
            AgentLoop loop = new AgentLoop(localCatalog, model, registry, middlewareChain, events,
                    RetryPolicy.noRetry());
            AgentRuntimeService runtime = new AgentRuntimeService(loop, new ExecutionStore());
            runService = new AgUiRunService(runtime, bridge);
        }

        AgUiRunHandle start(String executionId) {
            return runService.startAsync(AgUiRunRequest.builder()
                    .tenantId(TENANT)
                    .userId("admin-app")
                    .agentId(AGENT_ID)
                    .input(RUN_INPUT)
                    .executionId(executionId)
                    .traceId("trace-app-agui-approval")
                    .role(ActorRole.TENANT_ADMIN)
                    .build());
        }

        @Override
        public void close() {
            runService.close();
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> metadataOf(AgUiEvent event) {
        Object metadata = event.data().get("metadata");
        assertTrue(metadata instanceof Map<?, ?>, "工具结果应包含治理元数据: " + metadata);
        return (Map<String, Object>) metadata;
    }

    private static List<AgUiEvent> eventsOfType(List<AgUiEvent> events, String type) {
        return events.stream().filter(event -> type.equals(event.type())).toList();
    }

    private static AgUiEvent firstOfType(List<AgUiEvent> events, String type) {
        return eventsOfType(events, type).stream().findFirst()
                .orElseThrow(() -> new AssertionError("未找到事件类型: " + type));
    }

    private AgUiEvent awaitEvent(String executionId, String type, long timeoutMillis)
            throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMillis;
        while (System.currentTimeMillis() < deadline) {
            for (AgUiEvent event : bridge.history(executionId)) {
                if (type.equals(event.type())) {
                    return event;
                }
            }
            Thread.sleep(10);
        }
        throw new AssertionError("等待 AG-UI 事件超时: " + type + " @ " + executionId);
    }

    private String awaitApprovalTask(String executionId, long timeoutMillis) throws InterruptedException {
        Object taskId = awaitEvent(executionId, "approval.waiting", timeoutMillis)
                .data().get("approvalTaskId");
        return String.valueOf(taskId);
    }

    private static String uniqueSuffix() {
        return UUID.randomUUID().toString().substring(0, 8);
    }
}
