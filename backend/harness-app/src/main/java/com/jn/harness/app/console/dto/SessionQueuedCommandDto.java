package com.jn.harness.app.console.dto;

import com.jn.harness.session.model.QueuedCommand;
import com.jn.harness.session.model.SessionCommand;

import java.time.Instant;

/** 会话命令队列条目视图：队列序号与命令字段。 */
public record SessionQueuedCommandDto(
        long seq,
        String commandId,
        String sessionId,
        String tenantId,
        String userId,
        String agentId,
        String input,
        String traceId,
        Instant enqueuedAt,
        int attempts) {

    public static SessionQueuedCommandDto from(QueuedCommand item) {
        if (item == null) {
            return null;
        }
        SessionCommand command = item.command();
        return new SessionQueuedCommandDto(
                item.seq(),
                command.commandId(),
                command.sessionId(),
                command.tenantId(),
                command.userId(),
                command.agentId(),
                command.input(),
                command.traceId(),
                command.enqueuedAt(),
                command.attempts());
    }
}
