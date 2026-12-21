package com.jn.harness.agent.model;

import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.error.HarnessException;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/** 模型发起的一次工具调用请求：调用标识、工具标识与参数。 */
public record ToolCallRequest(String callId, String toolId, Map<String, Object> arguments) {

    public ToolCallRequest {
        if (toolId == null || toolId.isBlank()) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "工具调用缺少工具标识");
        }
        callId = callId == null || callId.isBlank()
                ? "call-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12)
                : callId;
        arguments = arguments == null
                ? Map.of()
                : Collections.unmodifiableMap(new LinkedHashMap<>(arguments));
    }

    public static ToolCallRequest of(String toolId, Map<String, Object> arguments) {
        return new ToolCallRequest(null, toolId, arguments);
    }

    public ToolCallRequest withArguments(Map<String, Object> newArguments) {
        return new ToolCallRequest(callId, toolId, newArguments);
    }
}
