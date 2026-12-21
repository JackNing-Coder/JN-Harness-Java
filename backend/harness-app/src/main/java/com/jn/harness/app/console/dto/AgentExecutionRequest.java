package com.jn.harness.app.console.dto;

/** 控制台触发 Agent 执行请求：支持前端预生成 executionId 以便执行前订阅事件流，可选逻辑模型覆盖。 */
public record AgentExecutionRequest(
        String agentId,
        String input,
        String sessionId,
        String executionId,
        Integer maxIterations,
        Integer tokenBudget,
        Long timeoutMs,
        String logicalModel) {
}
