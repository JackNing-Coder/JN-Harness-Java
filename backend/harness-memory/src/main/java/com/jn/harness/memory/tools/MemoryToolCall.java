package com.jn.harness.memory.tools;

import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.error.HarnessException;

import java.util.Map;

/** 记忆工具调用上下文：租户为必填，其余会话/执行/链路标识可选透传。 */
public record MemoryToolCall(
        String tenantId,
        String userId,
        String agentId,
        String sessionId,
        String executionId,
        String traceId) {

    public MemoryToolCall {
        if (tenantId == null || tenantId.isBlank()) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "记忆工具调用缺少租户标识",
                    Map.<String, Object>of("field", "tenantId"));
        }
        tenantId = tenantId.trim();
        userId = trimToNull(userId);
        agentId = trimToNull(agentId);
        sessionId = trimToNull(sessionId);
        executionId = trimToNull(executionId);
        traceId = trimToNull(traceId);
    }

    public static MemoryToolCall ofTenant(String tenantId) {
        return new MemoryToolCall(tenantId, null, null, null, null, null);
    }

    private static String trimToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }
}
