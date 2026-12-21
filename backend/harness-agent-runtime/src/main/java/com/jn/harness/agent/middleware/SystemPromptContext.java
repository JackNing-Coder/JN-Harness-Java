package com.jn.harness.agent.middleware;

import com.jn.harness.agent.loop.AgentState;

/** 系统提示词钩子上下文：中间件可读取执行状态并改写或追加强化提示词。 */
public final class SystemPromptContext {

    private final AgentState state;
    private String systemPrompt;

    public SystemPromptContext(AgentState state, String systemPrompt) {
        this.state = state;
        this.systemPrompt = systemPrompt == null ? "" : systemPrompt;
    }

    public AgentState state() {
        return state;
    }

    public String systemPrompt() {
        return systemPrompt;
    }

    public void systemPrompt(String value) {
        this.systemPrompt = value == null ? "" : value;
    }

    public void append(String fragment) {
        if (fragment == null || fragment.isBlank()) {
            return;
        }
        this.systemPrompt = this.systemPrompt.isBlank()
                ? fragment
                : this.systemPrompt + "\n" + fragment;
    }
}
