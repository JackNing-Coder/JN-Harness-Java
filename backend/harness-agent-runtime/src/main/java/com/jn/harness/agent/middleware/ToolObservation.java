package com.jn.harness.agent.middleware;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/** 工具调用观察结果：以结构化结果反馈给模型，成功或失败均不抛出到 Agent 主循环之外。 */
public record ToolObservation(
        String callId,
        String toolId,
        boolean success,
        String content,
        String errorCode,
        Map<String, Object> metadata) {

    public ToolObservation {
        content = content == null ? "" : content;
        Map<String, Object> cleaned = new LinkedHashMap<>();
        if (metadata != null) {
            metadata.forEach((key, value) -> {
                if (key != null && value != null) {
                    cleaned.put(key, value);
                }
            });
        }
        metadata = Collections.unmodifiableMap(cleaned);
    }

    public static ToolObservation succeeded(String callId, String toolId, String content,
                                            Map<String, Object> metadata) {
        return new ToolObservation(callId, toolId, true, content, null, metadata);
    }

    public static ToolObservation failed(String callId, String toolId, String errorCode, String content,
                                         Map<String, Object> metadata) {
        return new ToolObservation(callId, toolId, false, content, errorCode, metadata);
    }

    public String metadataString(String key) {
        Object value = metadata.get(key);
        return value == null ? null : String.valueOf(value);
    }
}
