package com.jn.harness.app.console.dto;

import com.jn.harness.session.model.RecoveryEvent;

import java.time.Instant;
import java.util.List;

/** 会话恢复事件视图：类型、原因、重入队命令标识、时间与执行前后状态。 */
public record SessionRecoveryEventDto(
        String sessionId,
        String executionId,
        String type,
        String reason,
        List<String> requeuedCommandIds,
        Instant timestamp,
        String previousStatus,
        String currentStatus) {

    public SessionRecoveryEventDto {
        requeuedCommandIds = requeuedCommandIds == null ? List.of() : List.copyOf(requeuedCommandIds);
    }

    public static SessionRecoveryEventDto from(RecoveryEvent event) {
        return from(event, null, null);
    }

    public static SessionRecoveryEventDto from(RecoveryEvent event, String previousStatus, String currentStatus) {
        if (event == null) {
            return null;
        }
        return new SessionRecoveryEventDto(
                event.sessionId(),
                event.executionId(),
                event.type(),
                event.reason(),
                event.requeuedCommandIds(),
                event.timestamp(),
                previousStatus,
                currentStatus);
    }
}
