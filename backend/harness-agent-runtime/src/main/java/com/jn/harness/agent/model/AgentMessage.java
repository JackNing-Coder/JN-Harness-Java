package com.jn.harness.agent.model;

import java.util.List;

/** Agent 对话消息：角色（system/user/assistant/tool）、文本内容、可选的工具调用请求与工具调用标识。 */
public record AgentMessage(String role, String content, List<ToolCallRequest> toolCalls, String toolCallId) {

    public AgentMessage {
        role = role == null || role.isBlank() ? "user" : role;
        content = content == null ? "" : content;
        toolCalls = toolCalls == null ? List.of() : List.copyOf(toolCalls);
        toolCallId = toolCallId == null ? "" : toolCallId;
    }

    public AgentMessage(String role, String content, List<ToolCallRequest> toolCalls) {
        this(role, content, toolCalls, "");
    }

    public static AgentMessage system(String content) {
        return new AgentMessage("system", content, List.of());
    }

    public static AgentMessage user(String content) {
        return new AgentMessage("user", content, List.of());
    }

    public static AgentMessage assistant(String content) {
        return new AgentMessage("assistant", content, List.of());
    }

    public static AgentMessage assistant(String content, List<ToolCallRequest> toolCalls) {
        return new AgentMessage("assistant", content, toolCalls);
    }

    public static AgentMessage tool(String toolId, String content) {
        return toolResult("", toolId, content);
    }

    /** 工具观察消息：携带对应的调用标识，供上游模型在 tool 角色消息中关联 tool_call_id。 */
    public static AgentMessage toolResult(String toolCallId, String toolId, String content) {
        String text = content == null ? "" : content;
        return new AgentMessage("tool", "[" + (toolId == null ? "tool" : toolId) + "] " + text, List.of(),
                toolCallId);
    }
}
