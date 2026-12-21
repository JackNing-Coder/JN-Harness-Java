package com.jn.harness.session.model;

import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.error.HarnessException;

import java.util.Map;

/** 提交会话命令的请求。 */
public record SessionCommandRequest(
        String tenantId,
        String userId,
        String agentId,
        String sessionId,
        String commandId,
        String input,
        String traceId) {

    public SessionCommandRequest {
        if (tenantId == null || tenantId.isBlank()) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "提交命令缺少租户标识",
                    Map.<String, Object>of("field", "tenantId"));
        }
        if (sessionId == null || sessionId.isBlank()) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "提交命令缺少会话标识",
                    Map.<String, Object>of("field", "sessionId"));
        }
        if (input == null || input.isBlank()) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "提交命令内容不能为空",
                    Map.<String, Object>of("field", "input", "sessionId", sessionId));
        }
        userId = userId == null || userId.isBlank() ? "anonymous" : userId;
        agentId = agentId == null || agentId.isBlank() ? "default-agent" : agentId;
    }

    public static Builder builder() {
        return new Builder();
    }

    public static SessionCommandRequest of(String tenantId, String sessionId, String input) {
        return builder().tenantId(tenantId).sessionId(sessionId).input(input).build();
    }

    public static final class Builder {
        private String tenantId;
        private String userId;
        private String agentId;
        private String sessionId;
        private String commandId;
        private String input;
        private String traceId;

        public Builder tenantId(String value) { this.tenantId = value; return this; }
        public Builder userId(String value) { this.userId = value; return this; }
        public Builder agentId(String value) { this.agentId = value; return this; }
        public Builder sessionId(String value) { this.sessionId = value; return this; }
        public Builder commandId(String value) { this.commandId = value; return this; }
        public Builder input(String value) { this.input = value; return this; }
        public Builder traceId(String value) { this.traceId = value; return this; }

        public SessionCommandRequest build() {
            return new SessionCommandRequest(tenantId, userId, agentId, sessionId, commandId, input, traceId);
        }
    }
}
