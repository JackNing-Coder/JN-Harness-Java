package com.jn.harness.app.console.dto;

import java.util.List;

/** 会话恢复响应：会话当前状态与该会话在恢复流程中产生的恢复事件。 */
public record SessionRecoverDto(
        String sessionId,
        String sessionStatus,
        int eventCount,
        List<SessionRecoveryEventDto> events) {

    public SessionRecoverDto {
        events = events == null ? List.of() : List.copyOf(events);
    }
}
