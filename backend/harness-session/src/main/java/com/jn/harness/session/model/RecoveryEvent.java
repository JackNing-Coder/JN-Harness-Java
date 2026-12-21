package com.jn.harness.session.model;

import java.time.Instant;
import java.util.List;

/** 会话恢复事件：记录心跳丢失强制结束与未完成命令按原序重入队情况。 */
public record RecoveryEvent(
        String sessionId,
        String executionId,
        String type,
        String reason,
        List<String> requeuedCommandIds,
        Instant timestamp) {

    public static final String TYPE_HEARTBEAT_LOST_FORCE_END = "HEARTBEAT_LOST_FORCE_END";

    public RecoveryEvent {
        requeuedCommandIds = requeuedCommandIds == null ? List.of() : List.copyOf(requeuedCommandIds);
    }
}
