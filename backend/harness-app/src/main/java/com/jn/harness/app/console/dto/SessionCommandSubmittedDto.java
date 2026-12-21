package com.jn.harness.app.console.dto;

/** 命令提交响应：返回命令标识、执行标识（与命令标识一致）、会话标识与提交时状态。 */
public record SessionCommandSubmittedDto(
        String commandId,
        String executionId,
        String sessionId,
        String status,
        String traceId) {
}
