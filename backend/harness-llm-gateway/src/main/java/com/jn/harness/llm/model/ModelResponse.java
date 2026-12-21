package com.jn.harness.llm.model;

import java.util.List;
import java.util.Map;

/** 上游模型客户端原始响应：文本内容、工具调用列表、token 用量与元数据。 */
public record ModelResponse(
        String content,
        String actualModel,
        int inputTokens,
        int outputTokens,
        String finishReason,
        Map<String, Object> metadata,
        List<ToolCall> toolCalls) {

    public ModelResponse {
        content = content == null ? "" : content;
        finishReason = finishReason == null ? "stop" : finishReason;
        metadata = metadata == null ? Map.of() : Map.copyOf(metadata);
        toolCalls = toolCalls == null ? List.of() : List.copyOf(toolCalls);
    }

    public ModelResponse(String content, String actualModel, int inputTokens, int outputTokens,
                         String finishReason, Map<String, Object> metadata) {
        this(content, actualModel, inputTokens, outputTokens, finishReason, metadata, List.of());
    }

    public static ModelResponse of(String content, String actualModel, int inputTokens, int outputTokens) {
        return new ModelResponse(content, actualModel, inputTokens, outputTokens, "stop", Map.of());
    }

    public int totalTokens() {
        return inputTokens + outputTokens;
    }

    public boolean hasToolCalls() {
        return !toolCalls.isEmpty();
    }

    public ModelResponse withActualModel(String model) {
        return new ModelResponse(content, model, inputTokens, outputTokens, finishReason, metadata, toolCalls);
    }
}
