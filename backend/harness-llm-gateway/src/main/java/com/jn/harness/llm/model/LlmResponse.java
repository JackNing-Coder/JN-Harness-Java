package com.jn.harness.llm.model;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 网关层模型响应：含逻辑/实际模型、token 用量、缓存命中、降级标记、工具调用与元数据。 */
public record LlmResponse(
        String content,
        String logicalModel,
        String actualModel,
        String backendId,
        String scene,
        int inputTokens,
        int outputTokens,
        boolean cacheHit,
        boolean degraded,
        String finishReason,
        Map<String, Object> metadata,
        List<ToolCall> toolCalls) {

    public LlmResponse {
        content = content == null ? "" : content;
        finishReason = finishReason == null ? "stop" : finishReason;
        metadata = metadata == null ? Map.of() : Map.copyOf(metadata);
        toolCalls = toolCalls == null ? List.of() : List.copyOf(toolCalls);
    }

    public LlmResponse(String content, String logicalModel, String actualModel, String backendId, String scene,
                       int inputTokens, int outputTokens, boolean cacheHit, boolean degraded,
                       String finishReason, Map<String, Object> metadata) {
        this(content, logicalModel, actualModel, backendId, scene, inputTokens, outputTokens, cacheHit, degraded,
                finishReason, metadata, List.of());
    }

    public int totalTokens() {
        return inputTokens + outputTokens;
    }

    public boolean hasToolCalls() {
        return !toolCalls.isEmpty();
    }

    public LlmResponse withCacheHit(boolean cacheHit) {
        return new LlmResponse(content, logicalModel, actualModel, backendId, scene, inputTokens, outputTokens,
                cacheHit, degraded, finishReason, metadata, toolCalls);
    }

    public LlmResponse withMetadata(Map<String, Object> newMetadata) {
        return new LlmResponse(content, logicalModel, actualModel, backendId, scene, inputTokens, outputTokens,
                cacheHit, degraded, finishReason, newMetadata, toolCalls);
    }

    /** 在现有元数据基础上合并增量键（忽略 null 值），返回新响应。 */
    public LlmResponse mergeMetadata(Map<String, Object> extra) {
        Map<String, Object> merged = new LinkedHashMap<>(metadata);
        if (extra != null) {
            extra.forEach((k, v) -> {
                if (k != null && v != null) {
                    merged.put(k, v);
                }
            });
        }
        return withMetadata(merged);
    }
}
