package com.jn.harness.session.model;

import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.error.HarnessException;

import java.time.Instant;
import java.util.Map;

/** 会话持久化状态。 */
public record SessionState(
        String sessionId,
        String tenantId,
        String userId,
        SessionStatus status,
        Instant createdAt,
        Instant lastActiveAt,
        Instant updatedAt) {

    public SessionState {
        if (sessionId == null || sessionId.isBlank()) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "会话标识不能为空",
                    Map.<String, Object>of("field", "sessionId"));
        }
        if (tenantId == null || tenantId.isBlank()) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "会话缺少租户标识",
                    Map.<String, Object>of("field", "tenantId", "sessionId", sessionId));
        }
        if (status == null) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "会话缺少状态",
                    Map.<String, Object>of("field", "status", "sessionId", sessionId));
        }
    }

    public SessionState withStatus(SessionStatus target, Instant now) {
        return new SessionState(sessionId, tenantId, userId, target, createdAt, lastActiveAt, now);
    }

    public SessionState touched(Instant now) {
        return new SessionState(sessionId, tenantId, userId, status, createdAt, now, now);
    }
}
