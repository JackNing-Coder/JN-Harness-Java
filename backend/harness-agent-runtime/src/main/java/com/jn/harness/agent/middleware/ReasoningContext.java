package com.jn.harness.agent.middleware;

import com.jn.harness.agent.loop.AgentState;

/** 推理规划钩子上下文：在每轮模型调用前携带当前执行状态与迭代序号。 */
public record ReasoningContext(AgentState state, int iteration) {
}
