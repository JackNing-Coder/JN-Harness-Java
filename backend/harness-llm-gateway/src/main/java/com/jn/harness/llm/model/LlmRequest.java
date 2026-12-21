package com.jn.harness.llm.model;

import java.util.List;
import java.util.Map;

/** 网关层模型调用请求：虚拟 Key、逻辑模型名、场景标识、对话消息与可选的工具声明。 */
public record LlmRequest(
        String apiKey,
        String logicalModel,
        String scene,
        List<ChatMessage> messages,
        double temperature,
        int maxTokens,
        boolean stream,
        String agentId,
        String traceId,
        Map<String, Object> metadata,
        List<ToolSpec> tools) {

    public LlmRequest {
        messages = messages == null ? List.of() : List.copyOf(messages);
        temperature = temperature < 0 ? 0.7 : temperature;
        maxTokens = maxTokens <= 0 ? 1024 : maxTokens;
        metadata = metadata == null ? Map.of() : Map.copyOf(metadata);
        tools = tools == null ? List.of() : List.copyOf(tools);
    }

    public LlmRequest(String apiKey, String logicalModel, String scene, List<ChatMessage> messages,
                      double temperature, int maxTokens, boolean stream, String agentId, String traceId,
                      Map<String, Object> metadata) {
        this(apiKey, logicalModel, scene, messages, temperature, maxTokens, stream, agentId, traceId, metadata,
                List.of());
    }

    public static LlmRequest of(String apiKey, String logicalModel, String userContent) {
        return new LlmRequest(apiKey, logicalModel, null, List.of(ChatMessage.user(userContent)),
                0.7, 1024, false, null, null, Map.of());
    }

    public static LlmRequest of(String apiKey, String logicalModel, List<ChatMessage> messages) {
        return new LlmRequest(apiKey, logicalModel, null, messages, 0.7, 1024, false, null, null, Map.of());
    }

    public LlmRequest withScene(String scene) {
        return new LlmRequest(apiKey, logicalModel, scene, messages, temperature, maxTokens, stream,
                agentId, traceId, metadata, tools);
    }

    public LlmRequest withStream(boolean stream) {
        return new LlmRequest(apiKey, logicalModel, scene, messages, temperature, maxTokens, stream,
                agentId, traceId, metadata, tools);
    }

    public LlmRequest withAgentId(String agentId) {
        return new LlmRequest(apiKey, logicalModel, scene, messages, temperature, maxTokens, stream,
                agentId, traceId, metadata, tools);
    }

    public LlmRequest withTraceId(String traceId) {
        return new LlmRequest(apiKey, logicalModel, scene, messages, temperature, maxTokens, stream,
                agentId, traceId, metadata, tools);
    }

    public LlmRequest withMaxTokens(int maxTokens) {
        return new LlmRequest(apiKey, logicalModel, scene, messages, temperature, maxTokens, stream,
                agentId, traceId, metadata, tools);
    }

    public LlmRequest withTemperature(double temperature) {
        return new LlmRequest(apiKey, logicalModel, scene, messages, temperature, maxTokens, stream,
                agentId, traceId, metadata, tools);
    }

    public LlmRequest withMetadata(Map<String, Object> metadata) {
        return new LlmRequest(apiKey, logicalModel, scene, messages, temperature, maxTokens, stream,
                agentId, traceId, metadata, tools);
    }

    public LlmRequest withTools(List<ToolSpec> tools) {
        return new LlmRequest(apiKey, logicalModel, scene, messages, temperature, maxTokens, stream,
                agentId, traceId, metadata, tools);
    }
}
