package com.jn.harness.agent.model;

import java.util.List;

/**
 * Agent 层模型请求：仅依赖逻辑模型标识，不绑定具体供应商或模型版本；
 * 携带系统提示词、对话消息、可用工具描述与执行标识，供模型适配器转换为网关请求。
 */
public record ModelRequest(
        String logicalModel,
        String systemPrompt,
        List<AgentMessage> messages,
        List<ToolDescriptor> tools,
        String traceId,
        String executionId,
        String agentId,
        String tenantId,
        String userId,
        String scene) {

    public ModelRequest {
        logicalModel = logicalModel == null ? "" : logicalModel;
        systemPrompt = systemPrompt == null ? "" : systemPrompt;
        messages = messages == null ? List.of() : List.copyOf(messages);
        tools = tools == null ? List.of() : List.copyOf(tools);
    }

    public ModelRequest withSystemPrompt(String newSystemPrompt) {
        return new ModelRequest(logicalModel, newSystemPrompt, messages, tools, traceId, executionId,
                agentId, tenantId, userId, scene);
    }

    public ModelRequest withMessages(List<AgentMessage> newMessages) {
        return new ModelRequest(logicalModel, systemPrompt, newMessages, tools, traceId, executionId,
                agentId, tenantId, userId, scene);
    }

    public ModelRequest withTools(List<ToolDescriptor> newTools) {
        return new ModelRequest(logicalModel, systemPrompt, messages, newTools, traceId, executionId,
                agentId, tenantId, userId, scene);
    }
}
