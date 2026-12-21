package com.jn.harness.app.console.dto;

/** 心跳丢失模拟响应：执行前后状态、是否合成执行、恢复事件与执行快照。 */
public record SessionHeartbeatLossDto(
        String sessionId,
        String executionId,
        String previousStatus,
        String currentStatus,
        boolean synthesized,
        SessionRecoveryEventDto recoveryEvent,
        SessionExecutionDto execution) {
}
