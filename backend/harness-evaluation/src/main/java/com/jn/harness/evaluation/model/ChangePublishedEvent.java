package com.jn.harness.evaluation.model;

import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.error.HarnessException;
import com.jn.harness.common.event.DomainEvent;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/** 变更发布事件：承载变更类型与关联 Agent，经事件总线发布后驱动对应层的回归评测。 */
public record ChangePublishedEvent(
        String eventId,
        String tenantId,
        String changeId,
        ChangeType changeType,
        String agentId,
        String summary,
        long occurredAtMillis) {

    public static final String EVENT_TYPE = "change.published";

    public ChangePublishedEvent {
        if (eventId == null || eventId.isBlank()) {
            eventId = "change-evt-" + UUID.randomUUID();
        }
        if (tenantId == null || tenantId.isBlank()) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "变更发布事件缺少租户标识",
                    Map.<String, Object>of("field", "tenantId"));
        }
        if (changeId == null || changeId.isBlank()) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "变更发布事件缺少变更标识",
                    Map.<String, Object>of("field", "changeId"));
        }
        if (changeType == null) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "变更发布事件缺少变更类型",
                    Map.<String, Object>of("field", "changeType"));
        }
        agentId = agentId == null || agentId.isBlank() ? null : agentId;
        summary = summary == null ? "" : summary;
    }

    public static ChangePublishedEvent of(String tenantId, String changeId, ChangeType changeType,
                                          String agentId, String summary) {
        return new ChangePublishedEvent("change-evt-" + UUID.randomUUID(), tenantId, changeId,
                changeType, agentId, summary, System.currentTimeMillis());
    }

    public static ChangePublishedEvent of(String tenantId, String changeId, ChangeType changeType,
                                          String agentId, String summary, long occurredAtMillis) {
        return new ChangePublishedEvent("change-evt-" + UUID.randomUUID(), tenantId, changeId,
                changeType, agentId, summary, occurredAtMillis);
    }

    /** 转换为领域事件以经事件总线发布，payload 仅包含非空字段。 */
    public DomainEvent toDomainEvent() {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("changeId", changeId);
        payload.put("changeType", changeType.name());
        if (agentId != null) {
            payload.put("agentId", agentId);
        }
        if (summary != null && !summary.isBlank()) {
            payload.put("summary", summary);
        }
        payload.put("occurredAtMillis", occurredAtMillis);
        return DomainEvent.of(EVENT_TYPE, tenantId, "eval-change-" + changeId, payload);
    }

    /** 从领域事件还原变更发布事件，字段缺失或类型非法时抛出校验异常。 */
    public static ChangePublishedEvent fromDomainEvent(DomainEvent event) {
        if (event == null) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "变更发布事件为空",
                    Map.<String, Object>of("field", "event"));
        }
        Map<String, Object> payload = event.payload() == null ? Map.of() : event.payload();
        String changeId = text(payload.get("changeId"));
        if (changeId == null) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "变更发布事件缺少变更标识",
                    Map.<String, Object>of("field", "changeId"));
        }
        String typeName = text(payload.get("changeType"));
        if (typeName == null) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "变更发布事件缺少变更类型",
                    Map.<String, Object>of("field", "changeType"));
        }
        ChangeType changeType;
        try {
            changeType = ChangeType.valueOf(typeName);
        } catch (IllegalArgumentException ex) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "变更发布事件类型非法: " + typeName,
                    Map.<String, Object>of("field", "changeType", "changeType", typeName));
        }
        long occurredAt = payload.get("occurredAtMillis") instanceof Number number
                ? number.longValue()
                : (event.occurredAt() == null ? System.currentTimeMillis() : event.occurredAt().toEpochMilli());
        return new ChangePublishedEvent(event.eventId(), event.tenantId(), changeId, changeType,
                text(payload.get("agentId")), text(payload.get("summary")), occurredAt);
    }

    private static String text(Object value) {
        if (value == null) {
            return null;
        }
        String text = String.valueOf(value);
        return text.isBlank() ? null : text;
    }
}
