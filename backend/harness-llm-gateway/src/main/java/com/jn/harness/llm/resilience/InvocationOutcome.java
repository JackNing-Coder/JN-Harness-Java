package com.jn.harness.llm.resilience;

import com.jn.harness.llm.model.ModelResponse;
import com.jn.harness.llm.routing.BackendEndpoint;

/** 带容错信息的模型调用结果：实际落地后端、是否降级、降级来源与尝试次数。 */
public record InvocationOutcome(
        ModelResponse response,
        BackendEndpoint backend,
        boolean degraded,
        String fallbackFromBackendId,
        int attempts) {
}
