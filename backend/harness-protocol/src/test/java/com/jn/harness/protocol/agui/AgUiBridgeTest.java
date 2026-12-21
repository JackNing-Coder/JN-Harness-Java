package com.jn.harness.protocol.agui;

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
import com.jn.harness.agent.middleware.ToolGovernanceMiddleware;
import com.jn.harness.agent.model.AgentModel;
import com.jn.harness.agent.model.ModelReply;
import com.jn.harness.agent.model.ToolCallRequest;
import com.jn.harness.agent.tools.AgentToolRegistry;
import com.jn.harness.common.context.ActorRole;
import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.error.HarnessException;
import com.jn.harness.governance.approval.ApprovalStatus;
import com.jn.harness.governance.facade.GovernanceFacade;
import com.jn.harness.governance.gateway.ExecutionGateway;
import com.jn.harness.governance.model.RiskLevel;
import com.jn.harness.governance.model.ToolDefinition;
import com.jn.harness.governance.registry.ToolRegistry;
import com.jn.harness.infra.local.LocalAtomicStore;
import com.jn.harness.protocol.support.ProtocolTimeoutConfig;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** AG-UI 双向事件桥测试：审批确认/拒绝/中断/超时四条路径影响执行流程，事件历史与实时订阅一致，命令校验与执行隔离。 */
class AgUiBridgeTest {

    private static final String AGENT_ID = "agui-agent";
    private static final String TENANT_ID = "t-1";

    private static final class Stack implements AutoCloseable {

        final GovernanceFacade facade;
        final AgUiBridge bridge;
        final AgUiRunService runService;
        final AtomicInteger refundCalls = new AtomicInteger();

        Stack(ProtocolTimeoutConfig config) {
            facade = GovernanceFacade.createDefault(new LocalAtomicStore());
            ExecutionGateway gateway = new ExecutionGateway(facade);
            AgentToolRegistry tools = new AgentToolRegistry(facade, gateway);
            ExecutionEventStream events = new ExecutionEventStream();
            AgentCatalog catalog = new AgentCatalog();
            catalog.register(AgentDefinition.of(AGENT_ID, "AG-UI 测试 Agent", "测试用 Agent", "test",
                    "agui-model", "你是测试助手", Set.of("test"), Set.of("*")));
            catalog.enableForTenant(TENANT_ID, AGENT_ID);

            Map<String, Object> schema = new LinkedHashMap<>();
            schema.put("type", "object");
            schema.put("required", List.of("orderId"));
            tools.register(new ToolDefinition("refund_order", "退款工具", "退款工具", schema,
                    RiskLevel.L2,
                    ToolRegistry.requiredGuardrails("write", "reversible", "single", "internal", false),
                    "tenant", true), (arguments, context) -> {
                refundCalls.incrementAndGet();
                return Map.of("status", "refunded");
            });

            bridge = config == null
                    ? new AgUiBridge(events, facade.approvals())
                    : new AgUiBridge(events, facade.approvals(), config);

            AgentModel model = request -> {
                String input = request.messages().get(0).content();
                boolean hasToolMessage = request.messages().stream()
                        .anyMatch(message -> "tool".equals(message.role()));
                if (input.contains("需要审批")) {
                    if (!hasToolMessage) {
                        return ModelReply.toolCalls("发起退款审批",
                                List.of(ToolCallRequest.of("refund_order", Map.of("orderId", "O-1"))), 1, 1);
                    }
                    return ModelReply.text("已完成审批流程", 1, 1);
                }
                return ModelReply.text("普通任务完成", 1, 1);
            };
            MiddlewareChain chain = new MiddlewareChain()
                    .add(new ToolGovernanceMiddleware(tools, RetryPolicy.noRetry(), bridge));
            AgentLoop loop = new AgentLoop(catalog, model, tools, chain, events, RetryPolicy.noRetry());
            AgentRuntimeService runtime = new AgentRuntimeService(loop, new ExecutionStore());
            runService = new AgUiRunService(runtime, bridge);
        }

        AgUiRunHandle start(String executionId, String input) {
            return runService.startAsync(AgUiRunRequest.builder()
                    .tenantId(TENANT_ID)
                    .userId("admin-1")
                    .agentId(AGENT_ID)
                    .input(input)
                    .executionId(executionId)
                    .traceId("trace-agui")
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
        return (Map<String, Object>) event.data().get("metadata");
    }

    private static List<AgUiEvent> eventsOfType(List<AgUiEvent> events, String type) {
        return events.stream().filter(event -> type.equals(event.type())).toList();
    }

    private static AgUiEvent firstOfType(List<AgUiEvent> events, String type) {
        return eventsOfType(events, type).stream().findFirst()
                .orElseThrow(() -> new AssertionError("未找到事件类型: " + type));
    }

    private static AgUiEvent awaitEvent(AgUiBridge bridge, String executionId, String type,
                                        long timeoutMillis) throws InterruptedException {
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

    private static String awaitApprovalTask(AgUiBridge bridge, String executionId,
                                            long timeoutMillis) throws InterruptedException {
        Object taskId = awaitEvent(bridge, executionId, "approval.waiting", timeoutMillis)
                .data().get("approvalTaskId");
        return String.valueOf(taskId);
    }

    private static void assertHarness(ThrowingCallable action, ErrorCode code, String messagePart) {
        assertThatThrownBy(action)
                .isInstanceOf(HarnessException.class)
                .satisfies(ex -> {
                    HarnessException harness = (HarnessException) ex;
                    assertThat(harness.errorCode()).isEqualTo(code);
                    if (messagePart != null) {
                        assertThat(harness.getMessage()).contains(messagePart);
                    }
                });
    }

    @Test
    void confirmsApprovalAndResumesExecution() throws Exception {
        try (Stack stack = new Stack(null)) {
            String executionId = "agui-run-confirm";
            List<AgUiEvent> live = new CopyOnWriteArrayList<>();
            AutoCloseable subscription = stack.bridge.subscribe(executionId, live::add);
            try {
                AgUiRunHandle handle = stack.start(executionId, "需要审批的退款任务");
                AgUiEvent waiting = awaitEvent(stack.bridge, executionId, "approval.waiting", 5000);
                assertThat(waiting.data().get("toolId")).isEqualTo("refund_order");
                assertThat(waiting.data().get("status")).isEqualTo("WAITING_APPROVAL");
                assertThat(waiting.data().get("riskLevel")).isEqualTo("L2");
                assertThat(waiting.data().get("reason")).isEqualTo("L2 高风险工具需要人工审批");
                String taskId = String.valueOf(waiting.data().get("approvalTaskId"));
                assertThat(taskId).isNotBlank();
                assertThat(stack.bridge.hasPendingApproval(executionId)).isTrue();

                AgUiCommand command = stack.bridge.commandParser().parseJson(
                        "{\"type\":\"confirm-approval\",\"executionId\":\"" + executionId
                                + "\",\"approvalTaskId\":\"" + taskId
                                + "\",\"approver\":\"admin-1\",\"reason\":\"同意\"}");
                assertThat(command.type()).isEqualTo(AgUiCommandType.CONFIRM_APPROVAL);
                AgUiCommandResult commandResult = stack.bridge.handleCommand(executionId, command);
                assertThat(commandResult.accepted()).isTrue();
                assertThat(commandResult.commandId()).startsWith("cmd-");
                assertThat(commandResult.type()).isEqualTo("CONFIRM_APPROVAL");
                assertThat(commandResult.executionId()).isEqualTo(executionId);
                assertThat(commandResult.approvalTaskId()).isEqualTo(taskId);
                assertThat(commandResult.status()).isEqualTo("APPROVED");
                assertThat(commandResult.message()).isEqualTo("审批确认已生效，流程恢复执行");

                AgentResult result = handle.await();
                assertThat(result.succeeded()).isTrue();
                assertThat(result.status()).isEqualTo(AgentStatus.COMPLETED);
                assertThat(result.conclusion()).isEqualTo("已完成审批流程");
                assertThat(stack.refundCalls.get()).isEqualTo(1);

                List<AgUiEvent> history = stack.bridge.history(executionId);
                assertThat(eventsOfType(history, "approval.waiting")).hasSize(1);
                AgUiEvent resolved = firstOfType(history, "approval.resolved");
                assertThat(resolved.data().get("status")).isEqualTo("APPROVED");
                assertThat(resolved.data().get("approver")).isEqualTo("admin-1");
                assertThat(resolved.data().get("reason")).isEqualTo("同意");
                assertThat(resolved.data().get("toolId")).isEqualTo("refund_order");
                assertThat(resolved.data().get("approvalTaskId")).isEqualTo(taskId);

                AgUiEvent toolResult = firstOfType(history, "tool.result");
                assertThat(toolResult.data().get("success")).isEqualTo(true);
                assertThat(String.valueOf(toolResult.data().get("content"))).contains("refunded");
                Map<String, Object> metadata = metadataOf(toolResult);
                assertThat(metadata.get("effect")).isEqualTo("ALLOW");
                assertThat(metadata.get("riskLevel")).isEqualTo("L2");
                assertThat(metadata.get("hitRuleId")).isEqualTo(taskId);
                assertThat(String.valueOf(metadata.get("credentialJti"))).isNotBlank();
                assertThat(metadata.get("approver")).isEqualTo("admin-1");
                assertThat(metadata.get("approvalDecision")).isEqualTo("APPROVED");

                AgUiEvent terminal = history.get(history.size() - 1);
                assertThat(terminal.type()).isEqualTo("run.finished");
                assertThat(terminal.terminal()).isTrue();
                assertThat(terminal.data().get("status")).isEqualTo("COMPLETED");
                for (int i = 0; i < history.size(); i++) {
                    AgUiEvent event = history.get(i);
                    assertThat(event.seq()).isEqualTo(i + 1L);
                    assertThat(event.eventId()).isEqualTo(executionId + ":" + event.seq());
                }
                assertThat(live).hasSameSizeAs(history);
                assertThat(live.stream().map(AgUiEvent::seq).toList())
                        .containsExactlyElementsOf(history.stream().map(AgUiEvent::seq).toList());
                assertThat(stack.bridge.hasPendingApproval(executionId)).isFalse();
                assertThat(stack.facade.approvals().effectiveStatus(taskId))
                        .isEqualTo(ApprovalStatus.CONSUMED);
                assertThat(stack.bridge.activeSubscriberCount()).isEqualTo(1);
            } finally {
                subscription.close();
            }
            assertThat(stack.bridge.activeSubscriberCount()).isZero();
        }
    }

    @Test
    void rejectsApprovalAndPreventsToolExecution() throws Exception {
        try (Stack stack = new Stack(null)) {
            String executionId = "agui-run-reject";
            AgUiRunHandle handle = stack.start(executionId, "需要审批的退款任务");
            String taskId = awaitApprovalTask(stack.bridge, executionId, 5000);

            AgUiCommand command = stack.bridge.commandParser().parseJson(
                    "{\"type\":\"reject-approval\",\"executionId\":\"" + executionId
                            + "\",\"approvalTaskId\":\"" + taskId
                            + "\",\"approver\":\"admin-2\",\"reason\":\"风险过高\"}");
            assertThat(command.type()).isEqualTo(AgUiCommandType.REJECT_APPROVAL);
            AgUiCommandResult commandResult = stack.bridge.handleCommand(executionId, command);
            assertThat(commandResult.accepted()).isTrue();
            assertThat(commandResult.type()).isEqualTo("REJECT_APPROVAL");
            assertThat(commandResult.approvalTaskId()).isEqualTo(taskId);
            assertThat(commandResult.status()).isEqualTo("REJECTED");
            assertThat(commandResult.message()).isEqualTo("审批已拒绝，调用已终止");

            AgentResult result = handle.await();
            assertThat(result.succeeded()).isTrue();
            assertThat(result.conclusion()).isEqualTo("已完成审批流程");
            assertThat(stack.refundCalls.get()).isZero();

            List<AgUiEvent> history = stack.bridge.history(executionId);
            AgUiEvent resolved = firstOfType(history, "approval.resolved");
            assertThat(resolved.data().get("status")).isEqualTo("REJECTED");
            assertThat(resolved.data().get("approver")).isEqualTo("admin-2");
            assertThat(resolved.data().get("reason")).isEqualTo("风险过高");
            assertThat(resolved.data().get("toolId")).isEqualTo("refund_order");

            AgUiEvent toolResult = firstOfType(history, "tool.result");
            assertThat(toolResult.data().get("success")).isEqualTo(false);
            assertThat(toolResult.data().get("errorCode")).isEqualTo("APPROVAL_REJECTED");
            assertThat(String.valueOf(toolResult.data().get("content"))).contains("风险过高");
            Map<String, Object> metadata = metadataOf(toolResult);
            assertThat(metadata.get("riskLevel")).isEqualTo("L2");
            assertThat(metadata.get("approver")).isEqualTo("admin-2");
            assertThat(metadata).doesNotContainKey("credentialJti");
            assertThat(stack.facade.approvals().effectiveStatus(taskId))
                    .isEqualTo(ApprovalStatus.REJECTED);
            assertThat(stack.bridge.hasPendingApproval(executionId)).isFalse();
        }
    }

    @Test
    void interruptsExecutionAndTerminatesPendingApproval() throws Exception {
        try (Stack stack = new Stack(null)) {
            String executionId = "agui-run-interrupt";
            AgUiRunHandle handle = stack.start(executionId, "需要审批的退款任务");
            String taskId = awaitApprovalTask(stack.bridge, executionId, 5000);

            AgUiCommand command = stack.bridge.commandParser().parseJson(
                    "{\"type\":\"interrupt\",\"executionId\":\"" + executionId + "\"}");
            assertThat(command.type()).isEqualTo(AgUiCommandType.INTERRUPT);
            AgUiCommandResult commandResult = stack.bridge.handleCommand(executionId, command);
            assertThat(commandResult.accepted()).isTrue();
            assertThat(commandResult.type()).isEqualTo("INTERRUPT");
            assertThat(commandResult.status()).isEqualTo("INTERRUPTED");
            assertThat(commandResult.approvalTaskId()).isEqualTo(taskId);
            assertThat(commandResult.message()).contains("已中断执行并终止 1 个待审批调用");

            AgentResult result = handle.await();
            assertThat(result.succeeded()).isFalse();
            assertThat(result.status()).isEqualTo(AgentStatus.CANCELLED);
            assertThat(result.errorCode()).isEqualTo("CANCELLED");
            assertThat(result.terminationReason()).isEqualTo("执行已取消");
            assertThat(stack.refundCalls.get()).isZero();

            List<AgUiEvent> history = stack.bridge.history(executionId);
            AgUiEvent resolved = firstOfType(history, "approval.resolved");
            assertThat(resolved.data().get("status")).isEqualTo("INTERRUPTED");
            assertThat(resolved.data().get("approver")).isEqualTo("agui-operator");
            assertThat(resolved.data().get("reason")).isEqualTo("工作台人工中断");
            assertThat(resolved.data().get("toolId")).isEqualTo("refund_order");
            assertThat(resolved.data().get("approvalTaskId")).isEqualTo(taskId);

            AgUiEvent toolResult = firstOfType(history, "tool.result");
            assertThat(toolResult.data().get("success")).isEqualTo(false);
            assertThat(toolResult.data().get("errorCode")).isEqualTo("CANCELLED");
            assertThat(String.valueOf(toolResult.data().get("content"))).contains("工作台人工中断");
            Map<String, Object> metadata = metadataOf(toolResult);
            assertThat(metadata.get("riskLevel")).isEqualTo("L2");
            assertThat(metadata).doesNotContainKey("approver");

            AgUiEvent terminal = history.get(history.size() - 1);
            assertThat(terminal.type()).isEqualTo("run.finished");
            assertThat(terminal.data().get("status")).isEqualTo("CANCELLED");
            assertThat(terminal.data().get("errorCode")).isEqualTo("CANCELLED");
            assertThat(stack.facade.approvals().effectiveStatus(taskId))
                    .isEqualTo(ApprovalStatus.REJECTED);
            assertThat(stack.bridge.hasPendingApproval(executionId)).isFalse();
        }
    }

    @Test
    void timesOutApprovalWaitAndIsolatesFlow() throws Exception {
        ProtocolTimeoutConfig config = ProtocolTimeoutConfig.defaults()
                .withApprovalWaitTimeout(Duration.ofMillis(250));
        try (Stack stack = new Stack(config)) {
            String executionId = "agui-run-timeout";
            AgUiRunHandle handle = stack.start(executionId, "需要审批的退款任务");
            AgentResult result = handle.await();
            assertThat(result.succeeded()).isTrue();
            assertThat(result.conclusion()).isEqualTo("已完成审批流程");
            assertThat(stack.refundCalls.get()).isZero();
            assertThat(stack.bridge.hasPendingApproval(executionId)).isFalse();

            List<AgUiEvent> history = stack.bridge.history(executionId);
            assertThat(eventsOfType(history, "approval.waiting")).hasSize(1);
            AgUiEvent waiting = firstOfType(history, "approval.waiting");
            String taskId = String.valueOf(waiting.data().get("approvalTaskId"));

            AgUiEvent resolved = firstOfType(history, "approval.resolved");
            assertThat(resolved.data().get("status")).isEqualTo("TIMEOUT");
            assertThat(String.valueOf(resolved.data().get("reason"))).contains("超时");
            assertThat(resolved.data()).doesNotContainKey("approver");
            assertThat(resolved.data().get("toolId")).isEqualTo("refund_order");

            AgUiEvent toolResult = firstOfType(history, "tool.result");
            assertThat(toolResult.data().get("success")).isEqualTo(false);
            assertThat(toolResult.data().get("errorCode")).isEqualTo("APPROVAL_TIMEOUT");
            Map<String, Object> metadata = metadataOf(toolResult);
            assertThat(metadata.get("riskLevel")).isEqualTo("L2");
            assertThat(metadata).doesNotContainKey("approver");
            assertThat(stack.facade.approvals().effectiveStatus(taskId))
                    .isEqualTo(ApprovalStatus.REJECTED);
        }
    }

    @Test
    void validatesCommandsAndIsolatesExecutions() throws Exception {
        try (Stack stack = new Stack(null)) {
            AgUiCommandParser parser = stack.bridge.commandParser();
            assertHarness(() -> parser.parseJson(null), ErrorCode.PROTOCOL_ERROR, "AG-UI 命令消息不能为空");
            assertHarness(() -> parser.parseJson("   "), ErrorCode.PROTOCOL_ERROR, "AG-UI 命令消息不能为空");
            assertHarness(() -> parser.parseJson("{}"), ErrorCode.PROTOCOL_ERROR, "AG-UI 命令消息不能为空");
            assertHarness(() -> parser.parseJson("not-json"), ErrorCode.PROTOCOL_ERROR, "不是合法 JSON");
            assertHarness(() -> parser.parseJson("{\"type\":\"unknown-cmd\"}"),
                    ErrorCode.PROTOCOL_ERROR, "不支持的 AG-UI 命令类型");
            assertHarness(() -> parser.parse(null), ErrorCode.PROTOCOL_ERROR, "AG-UI 命令消息不能为空");
            assertThat(parser.parseJson("{\"action\":\"approve\"}").type())
                    .isEqualTo(AgUiCommandType.CONFIRM_APPROVAL);
            assertThat(parser.parseJson("{\"type\":\"REJECTED\"}").type())
                    .isEqualTo(AgUiCommandType.REJECT_APPROVAL);
            assertThat(parser.parseJson("{\"action\":\"stop\"}").type())
                    .isEqualTo(AgUiCommandType.INTERRUPT);

            AgUiRunHandle isoHandle = stack.start("agui-run-iso", "需要审批的隔离任务");
            String isoTaskId = awaitApprovalTask(stack.bridge, "agui-run-iso", 5000);
            assertThat(isoTaskId).isNotBlank();
            AgUiRunHandle plainHandle = stack.start("agui-run-plain", "普通任务");
            AgentResult plainResult = plainHandle.await();
            assertThat(plainResult.succeeded()).isTrue();
            assertThat(plainResult.conclusion()).isEqualTo("普通任务完成");

            assertThat(stack.bridge.hasPendingApproval("agui-run-iso")).isTrue();
            assertThat(eventsOfType(stack.bridge.history("agui-run-iso"), "run.finished")).isEmpty();

            assertHarness(() -> stack.bridge.handleCommand("agui-run-iso",
                            new AgUiCommand(null, AgUiCommandType.CONFIRM_APPROVAL, "agui-run-iso",
                                    "approval-missing", "admin-1", "x")),
                    ErrorCode.NOT_FOUND, "审批节点不存在或已结束");
            assertHarness(() -> stack.bridge.handleCommand("agui-run-iso",
                            new AgUiCommand(null, AgUiCommandType.INTERRUPT, "other-exec", null, null, null)),
                    ErrorCode.PROTOCOL_ERROR, "AG-UI 命令执行标识与路径不一致");
            assertHarness(() -> stack.bridge.handleCommand("missing-exec",
                            AgUiCommand.of(AgUiCommandType.INTERRUPT, "missing-exec")),
                    ErrorCode.NOT_FOUND, "AG-UI 执行不存在或未激活");
            assertHarness(() -> stack.bridge.handleCommand("agui-run-iso", null),
                    ErrorCode.PROTOCOL_ERROR, "AG-UI 命令不能为空");
            assertHarness(() -> stack.bridge.subscribe(null, event -> {
            }), ErrorCode.VALIDATION_ERROR, "AG-UI 订阅缺少执行标识");
            assertHarness(() -> stack.bridge.subscribe("agui-run-iso", null),
                    ErrorCode.VALIDATION_ERROR, "AG-UI 订阅缺少事件回调");
            assertThat(stack.bridge.history(null)).isEmpty();
            assertThat(stack.bridge.history("  ")).isEmpty();
            assertThat(stack.bridge.hasPendingApproval(null)).isFalse();
            assertThat(stack.bridge.hasPendingApproval("  ")).isFalse();

            AgUiCommandResult interrupted = stack.bridge.handleCommand("agui-run-iso",
                    AgUiCommand.of(AgUiCommandType.INTERRUPT, "agui-run-iso"));
            assertThat(interrupted.accepted()).isTrue();
            assertThat(interrupted.type()).isEqualTo("INTERRUPT");
            assertThat(interrupted.status()).isEqualTo("INTERRUPTED");
            assertThat(interrupted.message()).contains("已中断执行并终止 1 个待审批调用");
            AgentResult isoResult = isoHandle.await();
            assertThat(isoResult.status()).isEqualTo(AgentStatus.CANCELLED);
        }
    }

    @Test
    void executionIdsExposeReadOnlySnapshotOfPreparedChannels() {
        try (Stack stack = new Stack(null)) {
            assertThat(stack.bridge.executionIds()).isEmpty();

            stack.bridge.prepare("exec-agui-1");
            stack.bridge.prepare("exec-agui-2");
            Set<String> ids = stack.bridge.executionIds();
            assertThat(ids).containsExactlyInAnyOrder("exec-agui-1", "exec-agui-2");

            // 返回集合为只读快照：修改尝试被拒绝且不影响内部状态
            assertThatThrownBy(() -> ids.add("exec-forged"))
                    .isInstanceOf(UnsupportedOperationException.class);
            assertThatThrownBy(() -> ids.remove("exec-agui-1"))
                    .isInstanceOf(UnsupportedOperationException.class);
            assertThat(stack.bridge.executionIds()).containsExactlyInAnyOrder("exec-agui-1", "exec-agui-2");

            // 后续 prepare 不改变旧快照，但新视图可见（仍为只读）
            stack.bridge.prepare("exec-agui-3");
            assertThat(ids).doesNotContain("exec-agui-3");
            assertThat(stack.bridge.executionIds()).containsExactlyInAnyOrder(
                    "exec-agui-1", "exec-agui-2", "exec-agui-3");
        }
    }
}
