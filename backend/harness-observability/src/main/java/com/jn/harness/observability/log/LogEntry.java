package com.jn.harness.observability.log;

import java.time.Instant;
import java.util.Map;

/** 结构化日志条目，携带 trace_id、租户与组件标识。 */
public record LogEntry(
        String traceId,
        String tenantId,
        String component,
        String level,
        String message,
        Map<String, Object> fields,
        Instant timestamp) {
}
