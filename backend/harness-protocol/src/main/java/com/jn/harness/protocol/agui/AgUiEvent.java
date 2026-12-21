package com.jn.harness.protocol.agui;

import java.util.LinkedHashMap;
import java.util.Map;

/** AG-UI 外部事件：携带执行标识、事件序号、外部类型与事件数据（自动过滤 null 值）。 */
public record AgUiEvent(
        String eventId,
        String type,
        String executionId,
        long seq,
        long timestampMillis,
        Map<String, Object> data) {

    public AgUiEvent {
        type = type == null ? "" : type;
        eventId = eventId == null || eventId.isBlank() ? executionId + ":" + seq : eventId;
        Map<String, Object> copy = new LinkedHashMap<>();
        if (data != null) {
            data.forEach((key, value) -> {
                if (key != null && value != null) {
                    copy.put(key, value);
                }
            });
        }
        data = Map.copyOf(copy);
    }

    public boolean terminal() {
        return "run.finished".equals(type) || "run.error".equals(type);
    }

    public static String eventId(String executionId, long seq) {
        return executionId + ":" + seq;
    }
}
