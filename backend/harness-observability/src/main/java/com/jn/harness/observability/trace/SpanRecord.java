package com.jn.harness.observability.trace;

import java.util.Map;

/** 一次 span 的不可变记录。 */
public record SpanRecord(
        String spanId,
        String traceId,
        String parentSpanId,
        String name,
        long startMillis,
        long endMillis,
        long durationMs,
        String status,
        String tenantId,
        String executionId,
        String agentId,
        Map<String, Object> attributes) {

    public boolean isError() {
        return "ERROR".equals(status);
    }
}
