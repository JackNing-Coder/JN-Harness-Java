package com.jn.harness.session.model;

import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.error.HarnessException;

import java.time.Instant;
import java.util.Map;

/** 会话内命令执行状态（以命令标识作为执行标识）。 */
public record ExecutionState(
        String executionId,
        String sessionId,
        String tenantId,
        String userId,
        String agentId,
        String input,
        String traceId,
        ExecutionStatus status,
        int attempts,
        Instant createdAt,
        Instant startedAt,
        Instant finishedAt,
        Instant lastHeartbeatAt) {

    public ExecutionState {
        if (executionId == null || executionId.isBlank()) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "执行标识不能为空",
                    Map.<String, Object>of("field", "executionId"));
        }
        if (sessionId == null || sessionId.isBlank()) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "执行缺少会话标识",
                    Map.<String, Object>of("field", "sessionId", "executionId", executionId));
        }
        if (status == null) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "执行缺少状态",
                    Map.<String, Object>of("field", "status", "executionId", executionId));
        }
    }

    public ExecutionState withStatus(ExecutionStatus target, Instant now) {
        Instant newStartedAt = startedAt;
        Instant newFinishedAt = finishedAt;
        Instant newHeartbeatAt = lastHeartbeatAt;
        if (target == ExecutionStatus.RUNNING) {
            newStartedAt = now;
            newFinishedAt = null;
            newHeartbeatAt = now;
        } else if (target == ExecutionStatus.IDLE) {
            newFinishedAt = now;
        }
        return new ExecutionState(executionId, sessionId, tenantId, userId, agentId, input, traceId,
                target, attempts, createdAt, newStartedAt, newFinishedAt, newHeartbeatAt);
    }

    public ExecutionState withHeartbeat(Instant now) {
        return new ExecutionState(executionId, sessionId, tenantId, userId, agentId, input, traceId,
                status, attempts, createdAt, startedAt, finishedAt, now);
    }
}
