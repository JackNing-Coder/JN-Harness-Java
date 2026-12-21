package com.jn.harness.app.console.dto;

/** 强制结束响应：会话当前状态、被强制结束的执行（会话终态迁移时省略）与结束原因。 */
public record SessionForceEndDto(
        String sessionId,
        String sessionStatus,
        SessionExecutionDto execution,
        String reason) {
}
