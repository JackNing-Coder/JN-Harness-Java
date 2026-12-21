package com.jn.harness.app.console.dto;

import com.jn.harness.agent.loop.AgentResult;

import java.time.Instant;

/** 执行记录摘要：用于历史执行列表，包含状态、终止原因、结论、迭代与 Token 统计。 */
public record AgentExecutionSummaryDto(
        String executionId,
        String sessionId,
        String tenantId,
        String agentId,
        String traceId,
        String status,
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
        long elapsedMs,
        int traceStepCount,
        int eventCount) {

    public static AgentExecutionSummaryDto from(AgentResult result) {
        if (result == null) {
            return null;
        }
        return new AgentExecutionSummaryDto(
                result.executionId(),
                result.sessionId(),
                result.tenantId(),
                result.agentId(),
                result.traceId(),
                result.status() == null ? null : result.status().name(),
                result.terminationReason(),
                result.conclusion(),
                result.iterations(),
                result.inputTokens(),
                result.outputTokens(),
                result.totalTokens(),
                result.errorCode(),
                result.errorMessage(),
                result.startedAt(),
                result.finishedAt(),
                result.elapsedMillis(),
                result.trace().size(),
                result.events().size());
    }
}
