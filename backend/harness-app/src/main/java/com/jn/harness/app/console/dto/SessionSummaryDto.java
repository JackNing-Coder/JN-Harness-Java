package com.jn.harness.app.console.dto;

import com.jn.harness.session.model.ExecutionState;
import com.jn.harness.session.model.ExecutionStatus;
import com.jn.harness.session.model.SessionState;

import java.time.Instant;
import java.util.List;

/** 会话列表条目：当前状态、时间字段与队列/执行计数概览。 */
public record SessionSummaryDto(
        String sessionId,
        String tenantId,
        String userId,
        String status,
        Instant createdAt,
        Instant lastActiveAt,
        Instant updatedAt,
        int queuedCommandCount,
        int executionCount,
        String runningExecutionId) {

    public static SessionSummaryDto from(SessionState state, int queuedCommandCount, List<ExecutionState> executions) {
        if (state == null) {
            return null;
        }
        String runningExecutionId = null;
        int executionCount = executions == null ? 0 : executions.size();
        if (executions != null) {
            for (ExecutionState execution : executions) {
                if (execution.status() == ExecutionStatus.RUNNING) {
                    runningExecutionId = execution.executionId();
                    break;
                }
            }
        }
        return new SessionSummaryDto(
                state.sessionId(),
                state.tenantId(),
                state.userId(),
                state.status() == null ? null : state.status().name(),
                state.createdAt(),
                state.lastActiveAt(),
                state.updatedAt(),
                queuedCommandCount,
                executionCount,
                runningExecutionId);
    }
}
