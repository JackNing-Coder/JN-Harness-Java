package com.jn.harness.agent.middleware;

import com.jn.harness.agent.loop.AgentResult;
import com.jn.harness.agent.loop.AgentState;
import com.jn.harness.agent.model.ModelRequest;

/**
 * Agent 六阶段 Middleware 钩子：
 * 状态就绪（onAgentStateReady）→ 系统提示词构建（onSystemPrompt）→ 推理规划（onReasoning）→
 * 模型调用（onModelCall）→ 工具执行（onActing）→ 执行收尾（onAgent）。
 */
public interface AgentMiddleware {

    default void onAgentStateReady(AgentState state) {
    }

    default void onSystemPrompt(SystemPromptContext context) {
    }

    default void onReasoning(ReasoningContext context) {
    }

    default ModelRequest onModelCall(ModelRequest request) {
        return request;
    }

    default void onActing(ActingContext context) {
    }

    default void onAgent(AgentResult result) {
    }
}
