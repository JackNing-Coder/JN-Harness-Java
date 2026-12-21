package com.jn.harness.knowledge.tools;

import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.error.HarnessException;

import java.util.Map;

/** 平台工具调用上下文：透传租户、用户、Agent、执行与链路标识。 */
public record PlatformToolCall(
        String tenantId,
        String userId,
        String agentId,
        String executionId,
        String traceId) {

    public PlatformToolCall {
        if (tenantId == null || tenantId.isBlank()) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "平台工具调用缺少租户标识",
                    Map.<String, Object>of("field", "tenantId"));
        }
        tenantId = tenantId.trim();
    }
}
