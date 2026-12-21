package com.jn.harness.session.model;

import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.error.HarnessException;

import java.time.Instant;
import java.util.Map;

/** 会话命令：提交到会话队列的一条待执行指令。 */
public record SessionCommand(
        String commandId,
        String sessionId,
        String tenantId,
        String userId,
        String agentId,
        String input,
        String traceId,
        Instant enqueuedAt,
        int attempts) {

    public SessionCommand {
        if (commandId == null || commandId.isBlank()) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "命令标识不能为空",
                    Map.<String, Object>of("field", "commandId"));
        }
        if (sessionId == null || sessionId.isBlank()) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "命令缺少会话标识",
                    Map.<String, Object>of("field", "sessionId", "commandId", commandId));
        }
        if (tenantId == null || tenantId.isBlank()) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "命令缺少租户标识",
                    Map.<String, Object>of("field", "tenantId", "commandId", commandId));
        }
        if (input == null || input.isBlank()) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "命令内容不能为空",
                    Map.<String, Object>of("field", "input", "commandId", commandId));
        }
        userId = userId == null || userId.isBlank() ? "anonymous" : userId;
        agentId = agentId == null || agentId.isBlank() ? "default-agent" : agentId;
    }

    public SessionCommand withAttempts(int newAttempts, Instant newEnqueuedAt) {
        return new SessionCommand(commandId, sessionId, tenantId, userId, agentId, input, traceId,
                newEnqueuedAt, newAttempts);
    }
}
