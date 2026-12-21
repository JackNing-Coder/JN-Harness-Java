package com.jn.harness.evaluation.model;

/** Agent 端到端评测执行请求：逐用例独立执行并指定执行标识与轨迹标识。 */
public record AgentExecutionRequest(
        String tenantId,
        String userId,
        String agentId,
        String input,
        String executionId,
        String traceId) {
}
