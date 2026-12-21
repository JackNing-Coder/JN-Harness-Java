package com.jn.harness.app.console.dto;

import java.time.Instant;
import java.util.List;

/** 会话详情视图：当前快照、经日志合并的流转历史、队列与租约、关联执行、命令记录与恢复事件。 */
public record SessionDetailDto(
        String sessionId,
        String tenantId,
        String userId,
        String status,
        Instant createdAt,
        Instant lastActiveAt,
        Instant updatedAt,
        List<SessionHistoryEntryDto> history,
        List<SessionQueuedCommandDto> queue,
        String leaseOwner,
        List<SessionExecutionDto> executions,
        List<SessionCommandRecordDto> commands,
        List<SessionRecoveryEventDto> recoveryEvents) {

    public SessionDetailDto {
        history = history == null ? List.of() : List.copyOf(history);
        queue = queue == null ? List.of() : List.copyOf(queue);
        executions = executions == null ? List.of() : List.copyOf(executions);
        commands = commands == null ? List.of() : List.copyOf(commands);
        recoveryEvents = recoveryEvents == null ? List.of() : List.copyOf(recoveryEvents);
    }
}
