package com.jn.harness.common.event;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;

/** 跨模块领域事件。 */
public record DomainEvent(
        String eventId,
        String type,
        String tenantId,
        String traceId,
        Instant occurredAt,
        Map<String, Object> payload) {

    public static DomainEvent of(String type, String tenantId, String traceId, Map<String, Object> payload) {
        return new DomainEvent("evt-" + UUID.randomUUID(), type, tenantId, traceId, Instant.now(),
                payload == null ? Map.of() : Map.copyOf(payload));
    }
}
