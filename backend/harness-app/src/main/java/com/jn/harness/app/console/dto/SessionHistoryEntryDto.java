package com.jn.harness.app.console.dto;

import java.time.Instant;

/** 会话详情流转历史条目：类型（SESSION/EXECUTION/COMMAND）、关联标识、前后状态、原因、触发方与时间。 */
public record SessionHistoryEntryDto(
        String kind,
        String sessionId,
        String executionId,
        String commandId,
        String from,
        String to,
        String reason,
        String trigger,
        Instant at) {
}
