package com.jn.harness.llm.model;

import java.util.List;

/** 上游模型客户端调用请求（已路由到具体后端与真实模型，可携带工具声明）。 */
public record ModelCallRequest(
        String backendId,
        String actualModel,
        List<ChatMessage> messages,
        double temperature,
        int maxTokens,
        String scene,
        String traceId,
        List<ToolSpec> tools) {

    public ModelCallRequest {
        messages = messages == null ? List.of() : List.copyOf(messages);
        tools = tools == null ? List.of() : List.copyOf(tools);
    }

    public ModelCallRequest(String backendId, String actualModel, List<ChatMessage> messages,
                            double temperature, int maxTokens, String scene, String traceId) {
        this(backendId, actualModel, messages, temperature, maxTokens, scene, traceId, List.of());
    }
}
