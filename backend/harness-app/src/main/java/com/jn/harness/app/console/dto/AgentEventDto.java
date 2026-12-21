package com.jn.harness.app.console.dto;

import com.jn.harness.common.event.AgentEvent;

import java.time.Instant;
import java.util.Map;

/** 执行事件视图：显式映射事件字段以稳定输出 JSON，供事件时间线与 SSE 续传对齐。 */
public record AgentEventDto(
        long seq,
        String executionId,
        String sessionId,
        String tenantId,
        String agentId,
        String traceId,
        String type,
        Instant timestamp,
        Map<String, Object> payload) {

    public static AgentEventDto from(AgentEvent event) {
        if (event == null) {
            return null;
        }
        return new AgentEventDto(
                event.seq(),
                event.executionId(),
                event.sessionId(),
                event.tenantId(),
                event.agentId(),
                event.traceId(),
                event.type() == null ? null : event.type().name(),
                event.timestamp(),
                event.payload());
    }
}
