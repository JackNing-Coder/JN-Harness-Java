package com.jn.harness.agent.model;

import java.util.List;

/** 模型响应：文本内容、自主决定的工具调用列表、token 用量与结束原因。 */
public record ModelReply(
        String content,
        List<ToolCallRequest> toolCalls,
        int inputTokens,
        int outputTokens,
        String finishReason) {

    public ModelReply {
        content = content == null ? "" : content;
        toolCalls = toolCalls == null ? List.of() : List.copyOf(toolCalls);
        inputTokens = Math.max(0, inputTokens);
        outputTokens = Math.max(0, outputTokens);
        finishReason = finishReason == null || finishReason.isBlank() ? "stop" : finishReason;
    }

    public static ModelReply text(String content) {
        return new ModelReply(content, List.of(), 0, 0, "stop");
    }

    public static ModelReply text(String content, int inputTokens, int outputTokens) {
        return new ModelReply(content, List.of(), inputTokens, outputTokens, "stop");
    }

    public static ModelReply toolCalls(String content, List<ToolCallRequest> toolCalls,
                                       int inputTokens, int outputTokens) {
        return new ModelReply(content, toolCalls, inputTokens, outputTokens, "tool_calls");
    }

    public int totalTokens() {
        return inputTokens + outputTokens;
    }

    public boolean hasToolCalls() {
        return !toolCalls.isEmpty();
    }

    public ModelReply withUsage(int newInputTokens, int newOutputTokens) {
        return new ModelReply(content, toolCalls, newInputTokens, newOutputTokens, finishReason);
    }
}
