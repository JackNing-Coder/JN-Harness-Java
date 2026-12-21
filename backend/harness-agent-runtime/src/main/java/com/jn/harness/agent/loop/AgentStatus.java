package com.jn.harness.agent.loop;

/** Agent 执行终止状态。 */
public enum AgentStatus {
    COMPLETED,
    MAX_ITERATIONS,
    BUDGET_EXHAUSTED,
    TIMEOUT,
    CANCELLED,
    FAILED
}
