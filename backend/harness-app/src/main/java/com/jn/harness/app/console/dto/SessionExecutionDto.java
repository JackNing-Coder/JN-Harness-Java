package com.jn.harness.app.console.dto;

import com.jn.harness.session.model.ExecutionState;

import java.time.Instant;

/** 会话关联执行视图：执行状态、尝试次数、心跳与各阶段时间。 */
public record SessionExecutionDto(
        String executionId,
        String sessionId,
        String tenantId,
        String userId,
        String agentId,
        String input,
        String traceId,
        String status,
        int attempts,
        Instant createdAt,
        Instant startedAt,
        Instant finishedAt,
        Instant lastHeartbeatAt) {

    public static SessionExecutionDto from(ExecutionState state) {
        if (state == null) {
            return null;
        }
        return new SessionExecutionDto(
                state.executionId(),
                state.sessionId(),
                state.tenantId(),
                state.userId(),
                state.agentId(),
                state.input(),
                state.traceId(),
                state.status() == null ? null : state.status().name(),
                state.attempts(),
                state.createdAt(),
                state.startedAt(),
                state.finishedAt(),
                state.lastHeartbeatAt());
    }
}
