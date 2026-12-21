package com.jn.harness.app.console.dto;

import com.jn.harness.app.console.journal.ConsoleSessionJournal;

import java.time.Instant;

/** 命令提交与完成状态视图：来自会话日志，队列清空后仍可查看命令结论或错误。 */
public record SessionCommandRecordDto(
        String commandId,
        String executionId,
        String sessionId,
        String tenantId,
        String userId,
        String agentId,
        String input,
        String traceId,
        String status,
        String conclusion,
        String errorCode,
        String errorMessage,
        int attempts,
        Instant submittedAt,
        Instant startedAt,
        Instant finishedAt) {

    public static SessionCommandRecordDto from(ConsoleSessionJournal.CommandRecord record) {
        if (record == null) {
            return null;
        }
        return new SessionCommandRecordDto(
                record.commandId(),
                record.executionId(),
                record.sessionId(),
                record.tenantId(),
                record.userId(),
                record.agentId(),
                record.input(),
                record.traceId(),
                record.status(),
                record.conclusion(),
                record.errorCode(),
                record.errorMessage(),
                record.attempts(),
                record.submittedAt(),
                record.startedAt(),
                record.finishedAt());
    }
}
