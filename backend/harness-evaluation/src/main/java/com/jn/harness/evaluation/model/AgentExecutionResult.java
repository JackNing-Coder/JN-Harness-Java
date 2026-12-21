package com.jn.harness.evaluation.model;

import java.util.List;

/** Agent 端到端评测执行结果：完成状态、结论、执行轨迹标识与实际调用的工具列表。 */
public record AgentExecutionResult(
        boolean succeeded,
        String conclusion,
        String executionId,
        String traceId,
        List<String> toolsInvoked,
        String errorCode,
        String errorMessage) {

    public AgentExecutionResult {
        conclusion = conclusion == null ? "" : conclusion;
        executionId = executionId == null || executionId.isBlank() ? null : executionId;
        traceId = traceId == null || traceId.isBlank() ? null : traceId;
        toolsInvoked = toolsInvoked == null ? List.of() : List.copyOf(toolsInvoked);
        errorCode = errorCode == null || errorCode.isBlank() ? null : errorCode;
        errorMessage = errorMessage == null || errorMessage.isBlank() ? null : errorMessage;
    }

    public static AgentExecutionResult success(String conclusion, String executionId, String traceId,
                                               List<String> toolsInvoked) {
        return new AgentExecutionResult(true, conclusion, executionId, traceId, toolsInvoked, null, null);
    }

    public static AgentExecutionResult failure(String errorCode, String errorMessage, String executionId,
                                               String traceId, List<String> toolsInvoked) {
        return new AgentExecutionResult(false, "", executionId, traceId, toolsInvoked, errorCode, errorMessage);
    }
}
