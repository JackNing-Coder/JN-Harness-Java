package com.jn.harness.agent.loop;

import com.jn.harness.common.event.AgentEvent;

import java.time.Instant;
import java.util.List;

/** Agent 执行结果：终止状态、结论、token 统计、错误诊断、执行轨迹与完整事件列表。 */
public record AgentResult(
        String executionId,
        String sessionId,
        String tenantId,
        String agentId,
        String traceId,
        AgentStatus status,
        String terminationReason,
        String conclusion,
        int iterations,
        int inputTokens,
        int outputTokens,
        int totalTokens,
        String errorCode,
        String errorMessage,
        Instant startedAt,
        Instant finishedAt,
        List<AgentStep> trace,
        List<AgentEvent> events) {

    public AgentResult {
        terminationReason = terminationReason == null ? "" : terminationReason;
        conclusion = conclusion == null ? "" : conclusion;
        trace = trace == null ? List.of() : List.copyOf(trace);
        events = events == null ? List.of() : List.copyOf(events);
    }

    public boolean succeeded() {
        return status == AgentStatus.COMPLETED;
    }

    public long elapsedMillis() {
        if (startedAt == null || finishedAt == null) {
            return 0L;
        }
        return Math.max(0L, finishedAt.toEpochMilli() - startedAt.toEpochMilli());
    }
}
