package com.jn.harness.app.console.dto;

import com.jn.harness.observability.log.LogEntry;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/** 结构化日志视图：trace、租户、组件、级别、消息、字段与时间戳。 */
public record ObservabilityLogDto(
        String traceId,
        String tenantId,
        String component,
        String level,
        String message,
        Map<String, Object> fields,
        long timestampMillis) {

    public ObservabilityLogDto {
        fields = fields == null
                ? Map.of()
                : Collections.unmodifiableMap(new LinkedHashMap<>(fields));
    }

    public static ObservabilityLogDto from(LogEntry entry) {
        if (entry == null) {
            return null;
        }
        return new ObservabilityLogDto(
                entry.traceId(),
                entry.tenantId(),
                entry.component(),
                entry.level(),
                entry.message(),
                entry.fields(),
                entry.timestamp() == null ? 0L : entry.timestamp().toEpochMilli());
    }
}
