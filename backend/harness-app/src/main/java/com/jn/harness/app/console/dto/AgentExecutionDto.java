package com.jn.harness.app.console.dto;

import com.jn.harness.agent.loop.AgentResult;
import com.jn.harness.agent.loop.AgentStep;
import com.jn.harness.common.event.AgentEvent;

import java.time.Instant;
import java.util.List;

/** 执行详情：状态、终止原因、结论、迭代与 Token 统计、诊断信息、轨迹步骤与结构化事件。 */
public record AgentExecutionDto(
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
        List<AgentStep> trace,
        List<AgentEventDto> events) {

    public AgentExecutionDto {
        trace = trace == null ? List.of() : List.copyOf(trace);
        events = events == null ? List.of() : List.copyOf(events);
    }

    public static AgentExecutionDto from(AgentResult result, List<AgentEvent> events) {
        if (result == null) {
            return null;
        }
        List<AgentEvent> source = events == null ? result.events() : events;
        return new AgentExecutionDto(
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
                result.trace(),
                source.stream().map(AgentEventDto::from).toList());
    }
}
