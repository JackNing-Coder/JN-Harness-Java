package com.jn.harness.app;

import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.error.HarnessException;
import com.jn.harness.session.model.CommandExecutionResult;
import com.jn.harness.session.model.CommandStatus;
import com.jn.harness.session.model.ExecutionState;
import com.jn.harness.session.model.ExecutionStatus;
import com.jn.harness.session.model.SessionCommandRequest;
import com.jn.harness.session.model.SessionHistoryMessage;
import com.jn.harness.session.model.SessionState;
import com.jn.harness.session.model.SessionStatus;
import com.jn.harness.session.service.SessionHistoryService;
import com.jn.harness.session.service.SessionRegistry;
import com.jn.harness.session.service.SessionScheduler;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 阶段 8 会话调度装配集成测试：
 * 验证会话状态存储/命令队列/调度器/历史服务在应用装配后可用，命令执行经 Agent 运行时产出结论，
 * 同会话命令串行且保留历史，跨租户会话访问被拒绝。
 */
@SpringBootTest(properties = {
        "harness.storage.local-dir=${java.io.tmpdir}/jn-harness-session-wiring-${random.uuid}",
        "harness.storage.queue-dir=${java.io.tmpdir}/jn-harness-session-wiring-${random.uuid}/queues"
})
@ActiveProfiles("local")
class SessionWiringTest {

    private static final String DEMO_TENANT = "demo-tenant";

    @Autowired
    private SessionScheduler sessionScheduler;

    @Autowired
    private SessionRegistry sessionRegistry;

    @Autowired
    private SessionHistoryService sessionHistoryService;

    @Test
    void sessionCommandExecutesThroughAgentRuntime() throws Exception {
        String sessionId = "sess-wiring-" + uniqueSuffix();
        String commandId = "cmd-wiring-" + uniqueSuffix();
        String suffix = uniqueSuffix();
        CompletableFuture<CommandExecutionResult> future = sessionScheduler.submit(
                SessionCommandRequest.builder()
                        .tenantId(DEMO_TENANT)
                        .userId("u-session")
                        .agentId("report-gen")
                        .sessionId(sessionId)
                        .commandId(commandId)
                        .input("会话装配验证：生成季度收入报告 " + suffix)
                        .traceId("trace-session-wiring")
                        .build());

        CommandExecutionResult result = future.get(15, TimeUnit.SECONDS);

        assertEquals(CommandStatus.COMPLETED, result.status(), "命令应执行成功，错误=" + result.errorMessage());
        assertTrue(result.succeeded());
        assertEquals(commandId, result.commandId());
        assertEquals(sessionId, result.sessionId());
        assertTrue(result.output().contains("确定性模型桩"),
                "结论应来自 LLM 网关确定性模型桩: " + result.output());
        assertEquals(1, result.attempts());

        SessionState state = sessionRegistry.findSession(sessionId).orElseThrow();
        assertEquals(SessionStatus.ACTIVE, state.status());
        assertEquals(DEMO_TENANT, state.tenantId());
        ExecutionState execution = sessionRegistry.findExecution(commandId).orElseThrow();
        assertEquals(ExecutionStatus.IDLE, execution.status());
        assertEquals(1, execution.attempts());
        assertTrue(sessionRegistry.isCommandCompleted(commandId));
        assertTrue(sessionScheduler.awaitIdle(sessionId, Duration.ofSeconds(5)));
    }

    @Test
    void sameSessionCommandsRunSeriallyAndKeepHistory() throws Exception {
        String sessionId = "sess-serial-" + uniqueSuffix();
        CompletableFuture<CommandExecutionResult> first = sessionScheduler.submit(
                request(sessionId, "第一轮：分析收入变化"));
        CompletableFuture<CommandExecutionResult> second = sessionScheduler.submit(
                request(sessionId, "第二轮：补充成本建议"));

        CommandExecutionResult firstResult = first.get(15, TimeUnit.SECONDS);
        CommandExecutionResult secondResult = second.get(15, TimeUnit.SECONDS);

        assertEquals(CommandStatus.COMPLETED, firstResult.status());
        assertEquals(CommandStatus.COMPLETED, secondResult.status());
        assertFalse(secondResult.startedAt().isBefore(firstResult.finishedAt()),
                "同会话命令应串行执行，后一条不得早于前一条完成前开始");

        List<SessionHistoryMessage> messages = sessionHistoryService.messagesOf(sessionId);
        assertEquals(4, messages.size(), "两轮命令应保留用户与助手各两条消息: " + messages);
        assertEquals(SessionHistoryMessage.ROLE_USER, messages.get(0).role());
        assertTrue(messages.get(0).content().contains("第一轮"));
        assertEquals(SessionHistoryMessage.ROLE_ASSISTANT, messages.get(1).role());
        assertFalse(messages.get(1).content().isBlank());
        assertEquals(SessionHistoryMessage.ROLE_USER, messages.get(2).role());
        assertTrue(messages.get(2).content().contains("第二轮"));
        assertEquals(SessionHistoryMessage.ROLE_ASSISTANT, messages.get(3).role());
        assertFalse(messages.get(3).content().isBlank());
        assertTrue(sessionScheduler.awaitIdle(sessionId, Duration.ofSeconds(5)));
    }

    @Test
    void crossTenantSessionAccessIsForbidden() throws Exception {
        String sessionId = "sess-tenant-" + uniqueSuffix();
        CommandExecutionResult first = sessionScheduler.submit(
                request(sessionId, "租户 A 建立会话")).get(15, TimeUnit.SECONDS);
        assertEquals(CommandStatus.COMPLETED, first.status());

        HarnessException ex = assertThrows(HarnessException.class, () -> sessionScheduler.submit(
                SessionCommandRequest.builder()
                        .tenantId("other-tenant")
                        .userId("u-other")
                        .agentId("report-gen")
                        .sessionId(sessionId)
                        .input("跨租户命令")
                        .build()));
        assertEquals(ErrorCode.FORBIDDEN, ex.errorCode());
        assertEquals(sessionId, ex.detail("sessionId").orElse(""));
    }

    private static SessionCommandRequest request(String sessionId, String input) {
        return SessionCommandRequest.builder()
                .tenantId(DEMO_TENANT)
                .userId("u-session")
                .agentId("report-gen")
                .sessionId(sessionId)
                .input(input + " " + uniqueSuffix())
                .traceId("trace-session-wiring")
                .build();
    }

    private static String uniqueSuffix() {
        return UUID.randomUUID().toString().substring(0, 8);
    }
}
