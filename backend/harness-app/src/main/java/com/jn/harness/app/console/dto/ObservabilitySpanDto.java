package com.jn.harness.app.console.dto;

import com.jn.harness.observability.trace.SpanRecord;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/** 追踪 span 视图：包含父子关系、相对根 span 的层级深度、耗时、状态与属性。 */
public record ObservabilitySpanDto(
        String spanId,
        String traceId,
        String parentSpanId,
        String name,
        long startMillis,
        long endMillis,
        long durationMillis,
        String status,
        boolean error,
        String tenantId,
        String executionId,
        String agentId,
        int depth,
        Map<String, Object> attributes) {

    public ObservabilitySpanDto {
        attributes = attributes == null
                ? Map.of()
                : Collections.unmodifiableMap(new LinkedHashMap<>(attributes));
    }

    public static ObservabilitySpanDto from(SpanRecord span, int depth) {
        if (span == null) {
            return null;
        }
        return new ObservabilitySpanDto(
                span.spanId(),
                span.traceId(),
                span.parentSpanId(),
                span.name(),
                span.startMillis(),
                span.endMillis(),
                span.durationMs(),
                span.status(),
                span.isError(),
                span.tenantId(),
                span.executionId(),
                span.agentId(),
                depth,
                span.attributes());
    }
}
