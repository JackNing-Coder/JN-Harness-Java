package com.jn.harness.app.console.dto;

import java.util.List;

/** 执行事件增量响应：仅包含序号大于 afterSeq 的事件，maxSeq 用于前端续传游标推进。 */
public record AgentEventsDto(
        String executionId,
        long afterSeq,
        long maxSeq,
        List<AgentEventDto> events) {

    public AgentEventsDto {
        events = events == null ? List.of() : List.copyOf(events);
    }
}
