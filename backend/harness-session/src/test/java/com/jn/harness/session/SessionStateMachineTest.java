package com.jn.harness.session;

import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.error.HarnessException;
import com.jn.harness.session.model.ExecutionState;
import com.jn.harness.session.model.ExecutionStatus;
import com.jn.harness.session.model.RecoveryEvent;
import com.jn.harness.session.model.SessionCommand;
import com.jn.harness.session.model.SessionState;
import com.jn.harness.session.model.SessionStatus;
import com.jn.harness.session.service.SessionRegistry;
import com.jn.harness.session.state.LocalSessionStateStore;
import com.jn.harness.session.state.SessionStateMachine;
import com.jn.harness.session.support.MutableClock;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 8.1 验证：会话/执行双状态机迁移、终态拒绝、非法迁移保持原状态、会话内单 RUNNING、空闲过期与持久化。 */
class SessionStateMachineTest {

    private static final Instant T0 = Instant.parse("2026-01-01T00:00:00Z");

    private static SessionCommand command(String commandId, String sessionId, String input) {
        return new SessionCommand(commandId, sessionId, "tenant-a", "user-1", "report-gen", input, "trace-1", T0, 1);
    }

    @Test
    void normalSessionAndExecutionTransitions() {
        MutableClock clock = new MutableClock(T0);
        SessionRegistry registry = new SessionRegistry(new LocalSessionStateStore(), Duration.ofMinutes(30), clock);
        assertEquals(SessionStatus.NOT_EXISTS, registry.statusOf("s-1"));

        // NOT_EXISTS 首次创建 → ACTIVE
        SessionState active = registry.activate(command("c-1", "s-1", "生成月度报告"));
        assertEquals(SessionStatus.ACTIVE, active.status());
        assertEquals("tenant-a", active.tenantId());
        assertEquals(SessionStatus.ACTIVE, registry.statusOf("s-1"));

        // 执行状态机：NEW → DISPATCHING → RUNNING → IDLE
        ExecutionState dispatched = registry.prepareExecution(command("c-1", "s-1", "生成月度报告"));
        assertEquals(ExecutionStatus.DISPATCHING, dispatched.status());
        ExecutionState running = registry.transitionExecution("c-1", ExecutionStatus.RUNNING);
        assertEquals(ExecutionStatus.RUNNING, running.status());
        assertNotNull(running.startedAt());
        ExecutionState idle = registry.transitionExecution("c-1", ExecutionStatus.IDLE);
        assertEquals(ExecutionStatus.IDLE, idle.status());
        assertNotNull(idle.finishedAt());

        // ACTIVE → COMPLETED
        SessionState completed = registry.transitionSession("s-1", SessionStatus.COMPLETED);
        assertEquals(SessionStatus.COMPLETED, completed.status());
    }

    @Test
    void terminalSessionsRejectNewCommands() {
        MutableClock clock = new MutableClock(T0);
        SessionRegistry registry = new SessionRegistry(new LocalSessionStateStore(), Duration.ofMinutes(30), clock);

        for (SessionStatus terminal : List.of(SessionStatus.COMPLETED, SessionStatus.CLOSED)) {
            String sessionId = "s-" + terminal.name();
            registry.activate(command("c-" + terminal.name(), sessionId, "初始指令"));
            registry.transitionSession(sessionId, terminal);

            HarnessException ex = assertThrows(HarnessException.class,
                    () -> registry.ensureAccepting(sessionId, "tenant-a"));
            assertEquals(ErrorCode.SESSION_FINISHED, ex.errorCode());
            assertEquals(terminal.name(), ex.detail("status").orElse(""));
            assertEquals(terminal, registry.statusOf(sessionId), "终态拒绝新命令后状态保持不变");

            HarnessException activateEx = assertThrows(HarnessException.class,
                    () -> registry.activate(command("c2-" + terminal.name(), sessionId, "再来一条")));
            assertEquals(ErrorCode.SESSION_FINISHED, activateEx.errorCode());
        }

        registry.activate(command("c-exp", "s-exp", "初始指令"));
        registry.transitionSession("s-exp", SessionStatus.EXPIRED);
        HarnessException expiredEx = assertThrows(HarnessException.class,
                () -> registry.ensureAccepting("s-exp", "tenant-a"));
        assertEquals(ErrorCode.SESSION_EXPIRED, expiredEx.errorCode());
    }

    @Test
    void illegalTransitionsKeepOriginalState() {
        // 状态机静态校验
        HarnessException e1 = assertThrows(HarnessException.class,
                () -> SessionStateMachine.transitionSession(SessionStatus.COMPLETED, SessionStatus.ACTIVE, "s-1"));
        assertEquals(ErrorCode.INVALID_STATE_TRANSITION, e1.errorCode());

        MutableClock clock = new MutableClock(T0);
        SessionRegistry registry = new SessionRegistry(new LocalSessionStateStore(), Duration.ofMinutes(30), clock);
        registry.activate(command("c-1", "s-1", "指令"));

        // ACTIVE → ACTIVE 非法，原状态保持 ACTIVE
        HarnessException e2 = assertThrows(HarnessException.class,
                () -> registry.transitionSession("s-1", SessionStatus.ACTIVE));
        assertEquals(ErrorCode.INVALID_STATE_TRANSITION, e2.errorCode());
        assertEquals(SessionStatus.ACTIVE, registry.statusOf("s-1"));

        // 已 COMPLETED 再迁移到 CLOSED 非法，原状态保持 COMPLETED
        registry.transitionSession("s-1", SessionStatus.COMPLETED);
        HarnessException e3 = assertThrows(HarnessException.class,
                () -> registry.transitionSession("s-1", SessionStatus.CLOSED));
        assertEquals(ErrorCode.INVALID_STATE_TRANSITION, e3.errorCode());
        assertEquals(SessionStatus.COMPLETED, registry.statusOf("s-1"));

        // 执行状态机：RUNNING → RUNNING / RUNNING → DISPATCHING 非法，原状态保持 RUNNING
        registry.prepareExecution(command("c-1", "s-1", "指令"));
        registry.transitionExecution("c-1", ExecutionStatus.RUNNING);
        HarnessException e4 = assertThrows(HarnessException.class,
                () -> registry.transitionExecution("c-1", ExecutionStatus.DISPATCHING));
        assertEquals(ErrorCode.INVALID_STATE_TRANSITION, e4.errorCode());
        assertEquals(ExecutionStatus.RUNNING, registry.findExecution("c-1").orElseThrow().status());
        HarnessException e5 = assertThrows(HarnessException.class,
                () -> registry.transitionExecution("c-1", ExecutionStatus.RUNNING));
        assertEquals(ErrorCode.INVALID_STATE_TRANSITION, e5.errorCode());
        assertEquals(ExecutionStatus.RUNNING, registry.findExecution("c-1").orElseThrow().status());

        // 不存在会话迁移会返回 NOT_FOUND
        HarnessException e6 = assertThrows(HarnessException.class,
                () -> registry.transitionSession("missing", SessionStatus.CLOSED));
        assertEquals(ErrorCode.NOT_FOUND, e6.errorCode());
    }

    @Test
    void singleRunningExecutionPerSession() {
        MutableClock clock = new MutableClock(T0);
        SessionRegistry registry = new SessionRegistry(new LocalSessionStateStore(), Duration.ofMinutes(30), clock);
        registry.activate(command("c-1", "s-1", "指令一"));
        registry.activate(command("c-2", "s-1", "指令二"));
        registry.prepareExecution(command("c-1", "s-1", "指令一"));
        registry.prepareExecution(command("c-2", "s-1", "指令二"));

        registry.transitionExecution("c-1", ExecutionStatus.RUNNING);

        HarnessException conflict = assertThrows(HarnessException.class,
                () -> registry.transitionExecution("c-2", ExecutionStatus.RUNNING));
        assertEquals(ErrorCode.INVALID_STATE_TRANSITION, conflict.errorCode());
        assertEquals("c-1", conflict.detail("runningExecutionId").orElse(""));
        assertEquals(ExecutionStatus.DISPATCHING, registry.findExecution("c-2").orElseThrow().status(),
                "冲突时原状态保持 DISPATCHING");

        registry.transitionExecution("c-1", ExecutionStatus.IDLE);
        ExecutionState second = registry.transitionExecution("c-2", ExecutionStatus.RUNNING);
        assertEquals(ExecutionStatus.RUNNING, second.status());
    }

    @Test
    void idleExpiryTransitionsToExpired() {
        MutableClock clock = new MutableClock(T0);
        SessionRegistry registry = new SessionRegistry(new LocalSessionStateStore(), Duration.ofMinutes(30), clock);
        registry.activate(command("c-1", "s-1", "指令"));
        registry.activate(command("c-2", "s-2", "指令"));

        clock.advance(Duration.ofMinutes(10));
        registry.touchSession("s-1");
        clock.advance(Duration.ofMinutes(25));
        // s-2 已空闲 35 分钟超期，s-1 仅空闲 25 分钟未超期
        int expired = registry.expireIdleSessions();
        assertEquals(1, expired);
        assertEquals(SessionStatus.EXPIRED, registry.statusOf("s-2"));
        assertEquals(SessionStatus.ACTIVE, registry.statusOf("s-1"));

        // 超期会话 ensureAccepting 自动迁移为 EXPIRED 并抛出 SESSION_EXPIRED
        clock.advance(Duration.ofMinutes(10));
        HarnessException ex = assertThrows(HarnessException.class,
                () -> registry.ensureAccepting("s-1", "tenant-a"));
        assertEquals(ErrorCode.SESSION_EXPIRED, ex.errorCode());
        assertEquals(SessionStatus.EXPIRED, registry.statusOf("s-1"));
    }

    @Test
    void statePersistsAcrossRestart(@TempDir Path tempDir) {
        MutableClock clock = new MutableClock(T0);
        LocalSessionStateStore store1 = new LocalSessionStateStore(tempDir);
        SessionRegistry registry1 = new SessionRegistry(store1, Duration.ofMinutes(30), clock);
        registry1.activate(command("c-1", "s-1", "持久化指令"));
        registry1.prepareExecution(command("c-1", "s-1", "持久化指令"));
        registry1.transitionExecution("c-1", ExecutionStatus.RUNNING);
        registry1.markCommandCompleted("c-1");
        registry1.recordRecoveryEvent(new RecoveryEvent("s-1", "c-1", RecoveryEvent.TYPE_HEARTBEAT_LOST_FORCE_END,
                "测试事件", List.of("c-1"), T0));

        // 重建实例模拟重启后恢复
        LocalSessionStateStore store2 = new LocalSessionStateStore(tempDir);
        SessionRegistry registry2 = new SessionRegistry(store2, Duration.ofMinutes(30), clock);
        SessionState session = registry2.findSession("s-1").orElseThrow();
        assertEquals(SessionStatus.ACTIVE, session.status());
        assertEquals("tenant-a", session.tenantId());
        ExecutionState execution = registry2.findExecution("c-1").orElseThrow();
        assertEquals(ExecutionStatus.RUNNING, execution.status());
        assertEquals(execution.startedAt(), registry2.findExecution("c-1").orElseThrow().startedAt());
        assertTrue(registry2.isCommandCompleted("c-1"));
        List<RecoveryEvent> events = registry2.recoveryEvents();
        assertEquals(1, events.size());
        assertEquals("c-1", events.get(0).executionId());
        assertFalse(registry2.recoveryEventsForSession("s-1").isEmpty());
    }

    @Test
    void heartbeatOnlyAllowedForRunningAndForceEndReturnsToIdle() {
        MutableClock clock = new MutableClock(T0);
        SessionRegistry registry = new SessionRegistry(new LocalSessionStateStore(), Duration.ofMinutes(30), clock);
        registry.activate(command("c-1", "s-1", "指令"));
        registry.prepareExecution(command("c-1", "s-1", "指令"));

        HarnessException notRunning = assertThrows(HarnessException.class, () -> registry.heartbeat("c-1"));
        assertEquals(ErrorCode.INVALID_STATE_TRANSITION, notRunning.errorCode());

        registry.transitionExecution("c-1", ExecutionStatus.RUNNING);
        clock.advance(Duration.ofSeconds(5));
        ExecutionState beat = registry.heartbeat("c-1");
        assertEquals(T0.plusSeconds(5), beat.lastHeartbeatAt());

        ExecutionState ended = registry.forceEnd("c-1", "心跳丢失");
        assertEquals(ExecutionStatus.IDLE, ended.status());

        HarnessException alreadyIdle = assertThrows(HarnessException.class, () -> registry.forceEnd("c-1", "重复结束"));
        assertEquals(ErrorCode.INVALID_STATE_TRANSITION, alreadyIdle.errorCode());
    }
}
