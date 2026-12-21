package com.jn.harness.session.model;

import java.time.Instant;

/** 单条会话命令的执行结果。 */
public record CommandExecutionResult(
        String commandId,
        String sessionId,
        String tenantId,
        CommandStatus status,
        String output,
        String errorCode,
        String errorMessage,
        int attempts,
        Instant startedAt,
        Instant finishedAt) {

    public boolean succeeded() {
        return status == CommandStatus.COMPLETED;
    }
}
