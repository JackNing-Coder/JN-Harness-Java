package com.jn.harness.session.service;

import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.error.HarnessException;
import com.jn.harness.session.model.ExecutionState;
import com.jn.harness.session.model.ExecutionStatus;
import com.jn.harness.session.model.RecoveryEvent;
import com.jn.harness.session.model.SessionCommand;
import com.jn.harness.session.model.SessionState;
import com.jn.harness.session.model.SessionStatus;
import com.jn.harness.session.state.SessionStateMachine;
import com.jn.harness.session.state.SessionStateStore;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 会话注册中心：承载会话与执行双状态机的持久化、合法迁移校验、空闲过期、
 * 心跳上报与超时强制结束（forceEnd），并维护已完成命令游标与恢复事件。
 */
public class SessionRegistry {

    private final SessionStateStore store;
    private final Duration idleTtl;
    private final Clock clock;

    public SessionRegistry(SessionStateStore store, Duration idleTtl, Clock clock) {
        if (store == null) {
            throw new IllegalArgumentException("会话注册中心缺少状态存储");
        }
        if (idleTtl == null || idleTtl.isZero() || idleTtl.isNegative()) {
            throw new IllegalArgumentException("会话空闲过期时间必须为正");
        }
        this.store = store;
        this.idleTtl = idleTtl;
        this.clock = clock == null ? Clock.systemUTC() : clock;
    }

    public Optional<SessionState> findSession(String sessionId) {
        return store.findSession(sessionId);
    }

    public List<SessionState> listSessions() {
        return store.listSessions();
    }

    public SessionStatus statusOf(String sessionId) {
        return store.findSession(sessionId).map(SessionState::status).orElse(SessionStatus.NOT_EXISTS);
    }

    /**
     * 校验会话可接受新命令：跨租户访问拒绝；会话已空闲超期先迁移为 EXPIRED 再拒绝；
     * 终态会话（COMPLETED/CLOSED → SESSION_FINISHED，EXPIRED → SESSION_EXPIRED）拒绝。
     */
    public SessionState ensureAccepting(String sessionId, String tenantId) {
        SessionState state = store.findSession(sessionId).orElse(null);
        if (state == null) {
            SessionStateMachine.requireCanAcceptCommand(SessionStatus.NOT_EXISTS, sessionId);
            return null;
        }
        if (tenantId != null && !tenantId.isBlank() && !tenantId.equals(state.tenantId())) {
            throw new HarnessException(ErrorCode.FORBIDDEN, "跨租户访问会话被拒绝",
                    Map.<String, Object>of("sessionId", sessionId, "tenantId", tenantId,
                            "ownerTenantId", state.tenantId()));
        }
        if (isIdleExpired(state, clock.instant())) {
            transitionSession(sessionId, SessionStatus.EXPIRED);
            throw new HarnessException(ErrorCode.SESSION_EXPIRED, "会话空闲超期已过期",
                    Map.<String, Object>of("sessionId", sessionId, "status", SessionStatus.EXPIRED.name()));
        }
        SessionStateMachine.requireCanAcceptCommand(state.status(), sessionId);
        return state;
    }

    /** 激活会话：不存在时按 NOT_EXISTS → ACTIVE 创建；已存在时校验租户并刷新活跃时间。 */
    public SessionState activate(SessionCommand command) {
        Instant now = clock.instant();
        SessionState existing = store.findSession(command.sessionId()).orElse(null);
        if (existing == null) {
            SessionStateMachine.transitionSession(SessionStatus.NOT_EXISTS, SessionStatus.ACTIVE,
                    command.sessionId());
            SessionState created = new SessionState(command.sessionId(), command.tenantId(), command.userId(),
                    SessionStatus.ACTIVE, now, now, now);
            store.saveSession(created);
            return created;
        }
        if (!existing.tenantId().equals(command.tenantId())) {
            throw new HarnessException(ErrorCode.FORBIDDEN, "跨租户访问会话被拒绝",
                    Map.<String, Object>of("sessionId", command.sessionId(), "tenantId", command.tenantId(),
                            "ownerTenantId", existing.tenantId()));
        }
        SessionStateMachine.requireCanAcceptCommand(existing.status(), command.sessionId());
        SessionState touched = existing.touched(now);
        store.saveSession(touched);
        return touched;
    }

    /** 迁移会话状态：非法迁移抛出 INVALID_STATE_TRANSITION 且保持原状态不变。 */
    public synchronized SessionState transitionSession(String sessionId, SessionStatus target) {
        SessionState existing = store.findSession(sessionId)
                .orElseThrow(() -> new HarnessException(ErrorCode.NOT_FOUND, "会话不存在: " + sessionId,
                        Map.<String, Object>of("field", "sessionId", "sessionId", sessionId)));
        SessionStateMachine.transitionSession(existing.status(), target, sessionId);
        SessionState updated = existing.withStatus(target, clock.instant());
        store.saveSession(updated);
        return updated;
    }

    /** 刷新会话最近活跃时间。 */
    public SessionState touchSession(String sessionId) {
        Instant now = clock.instant();
        SessionState existing = store.findSession(sessionId).orElse(null);
        if (existing == null) {
            return null;
        }
        SessionState touched = existing.touched(now);
        store.saveSession(touched);
        return touched;
    }

    /** 将空闲超过 idleTtl 的 ACTIVE 会话迁移为 EXPIRED，返回过期数量。 */
    public synchronized int expireIdleSessions() {
        Instant now = clock.instant();
        int count = 0;
        for (SessionState state : store.listSessions()) {
            if (state.status() == SessionStatus.ACTIVE && isIdleExpired(state, now)) {
                transitionSession(state.sessionId(), SessionStatus.EXPIRED);
                count++;
            }
        }
        return count;
    }

    public boolean isIdleExpired(SessionState state, Instant now) {
        if (state == null || state.status() != SessionStatus.ACTIVE || state.lastActiveAt() == null) {
            return false;
        }
        return now.isAfter(state.lastActiveAt().plus(idleTtl));
    }

    // ------------------------------------------------------------------ 执行状态机

    public Optional<ExecutionState> findExecution(String executionId) {
        return store.findExecution(executionId);
    }

    public List<ExecutionState> listExecutions() {
        return store.listExecutions();
    }

    /** 准备执行：首次派发创建 DISPATCHING；IDLE 状态重入队重试则 IDLE → DISPATCHING 并累加尝试次数。 */
    public synchronized ExecutionState prepareExecution(SessionCommand command) {
        Instant now = clock.instant();
        ExecutionState existing = store.findExecution(command.commandId()).orElse(null);
        if (existing == null) {
            SessionStateMachine.transitionExecution(null, ExecutionStatus.DISPATCHING, command.commandId());
            ExecutionState created = new ExecutionState(command.commandId(), command.sessionId(),
                    command.tenantId(), command.userId(), command.agentId(), command.input(),
                    command.traceId(), ExecutionStatus.DISPATCHING, Math.max(1, command.attempts()),
                    now, null, null, null);
            store.saveExecution(created);
            return created;
        }
        SessionStateMachine.transitionExecution(existing.status(), ExecutionStatus.DISPATCHING,
                command.commandId());
        ExecutionState retried = new ExecutionState(existing.executionId(), command.sessionId(),
                command.tenantId(), command.userId(), command.agentId(), command.input(),
                command.traceId(), ExecutionStatus.DISPATCHING, existing.attempts() + 1,
                existing.createdAt(), null, null, null);
        store.saveExecution(retried);
        return retried;
    }

    /**
     * 迁移执行状态：非法迁移或会话内已存在其他 RUNNING 执行时抛出 INVALID_STATE_TRANSITION，
     * 并保持原状态不变。
     */
    public synchronized ExecutionState transitionExecution(String executionId, ExecutionStatus target) {
        ExecutionState existing = store.findExecution(executionId)
                .orElseThrow(() -> new HarnessException(ErrorCode.NOT_FOUND, "执行状态不存在: " + executionId,
                        Map.<String, Object>of("field", "executionId", "executionId", executionId)));
        SessionStateMachine.transitionExecution(existing.status(), target, executionId);
        if (target == ExecutionStatus.RUNNING) {
            for (ExecutionState other : store.listExecutions()) {
                if (other.executionId().equals(executionId)) {
                    continue;
                }
                if (other.sessionId().equals(existing.sessionId()) && other.status() == ExecutionStatus.RUNNING) {
                    throw new HarnessException(ErrorCode.INVALID_STATE_TRANSITION,
                            "会话内同时只允许一个 RUNNING 执行",
                            Map.<String, Object>of("sessionId", existing.sessionId(),
                                    "executionId", executionId, "runningExecutionId", other.executionId()));
                }
            }
        }
        ExecutionState updated = existing.withStatus(target, clock.instant());
        store.saveExecution(updated);
        return updated;
    }

    /** 上报心跳：仅 RUNNING 执行允许上报。 */
    public synchronized ExecutionState heartbeat(String executionId) {
        ExecutionState existing = store.findExecution(executionId)
                .orElseThrow(() -> new HarnessException(ErrorCode.NOT_FOUND, "执行状态不存在: " + executionId,
                        Map.<String, Object>of("field", "executionId", "executionId", executionId)));
        if (existing.status() != ExecutionStatus.RUNNING) {
            throw new HarnessException(ErrorCode.INVALID_STATE_TRANSITION, "仅 RUNNING 执行可上报心跳",
                    Map.<String, Object>of("executionId", executionId, "status", existing.status().name()));
        }
        ExecutionState updated = existing.withHeartbeat(clock.instant());
        store.saveExecution(updated);
        return updated;
    }

    /** 返回心跳超时的 RUNNING 执行列表。 */
    public List<ExecutionState> staleRunningExecutions(Duration heartbeatTimeout) {
        Instant now = clock.instant();
        List<ExecutionState> stale = new ArrayList<>();
        for (ExecutionState execution : store.listExecutions()) {
            if (execution.status() == ExecutionStatus.RUNNING && execution.lastHeartbeatAt() != null
                    && now.isAfter(execution.lastHeartbeatAt().plus(heartbeatTimeout))) {
                stale.add(execution);
            }
        }
        return stale;
    }

    /** 强制结束执行：RUNNING/DISPATCHING → IDLE，保留执行记录供后续重试与审计。 */
    public ExecutionState forceEnd(String executionId, String reason) {
        ExecutionState existing = store.findExecution(executionId)
                .orElseThrow(() -> new HarnessException(ErrorCode.NOT_FOUND, "执行状态不存在: " + executionId,
                        Map.<String, Object>of("field", "executionId", "executionId", executionId)));
        if (existing.status() == ExecutionStatus.IDLE) {
            throw new HarnessException(ErrorCode.INVALID_STATE_TRANSITION,
                    "执行已处于空闲状态，无需强制结束",
                    Map.<String, Object>of("executionId", executionId, "status", existing.status().name(),
                            "reason", reason == null ? "" : reason));
        }
        return transitionExecution(executionId, ExecutionStatus.IDLE);
    }

    // ------------------------------------------------------------------ 已完成命令游标与恢复事件

    public boolean isCommandCompleted(String commandId) {
        return store.isCommandCompleted(commandId);
    }

    public void markCommandCompleted(String commandId) {
        store.markCommandCompleted(commandId);
    }

    public void recordRecoveryEvent(RecoveryEvent event) {
        store.appendRecoveryEvent(event);
    }

    public List<RecoveryEvent> recoveryEvents() {
        return store.recoveryEvents();
    }

    public List<RecoveryEvent> recoveryEventsForSession(String sessionId) {
        return store.recoveryEventsForSession(sessionId);
    }
}
