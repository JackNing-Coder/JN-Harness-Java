package com.jn.harness.protocol.agui;

import com.jn.harness.common.event.AgentEvent;

import java.util.LinkedHashMap;
import java.util.Map;

/** 内部 AgentEvent 到 AG-UI 事件的映射器：负责类型映射、执行标识关联与数据展开。 */
public class AgUiEventMapper {

    public String externalType(AgUiEventType type) {
        return type == null ? "run.error" : type.wireType();
    }

    public AgUiEvent toAgUiEvent(AgentEvent event) {
        if (event == null) {
            return null;
        }
        String executionId = event.executionId();
        long seq = event.seq();
        Map<String, Object> data = new LinkedHashMap<>();
        if (event.payload() != null) {
            event.payload().forEach((key, value) -> {
                if (key != null && value != null) {
                    data.put(key, value);
                }
            });
        }
        long timestampMillis = event.timestamp() == null ? System.currentTimeMillis() : event.timestamp().toEpochMilli();
        putIfPresent(data, "executionId", executionId);
        putIfPresent(data, "seq", seq);
        putIfPresent(data, "sessionId", event.sessionId());
        putIfPresent(data, "tenantId", event.tenantId());
        putIfPresent(data, "agentId", event.agentId());
        putIfPresent(data, "traceId", event.traceId());
        putIfPresent(data, "internalType", event.type() == null ? null : event.type().name());
        putIfPresent(data, "timestampMillis", timestampMillis);
        AgUiEventType external = AgUiEventType.fromInternal(event.type());
        return new AgUiEvent(AgUiEvent.eventId(executionId, seq), external.wireType(), executionId, seq,
                timestampMillis, data);
    }

    private static void putIfPresent(Map<String, Object> target, String key, Object value) {
        if (key != null && value != null) {
            target.put(key, value);
        }
    }
}
