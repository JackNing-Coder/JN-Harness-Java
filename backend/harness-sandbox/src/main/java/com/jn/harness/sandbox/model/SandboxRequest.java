package com.jn.harness.sandbox.model;

import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.error.HarnessException;

import java.util.Map;

/** 沙箱执行请求：待执行代码、语言、资源限制与租户/执行上下文。 */
public record SandboxRequest(
        String tenantId,
        String userId,
        String agentId,
        String executionId,
        String traceId,
        String code,
        String language,
        String stdin,
        long timeoutMillis,
        int memoryLimitMb,
        int cpuLimit) {

    public static final long DEFAULT_TIMEOUT_MILLIS = 5000L;
    public static final int DEFAULT_MEMORY_LIMIT_MB = 128;
    public static final int DEFAULT_CPU_LIMIT = 1;

    public SandboxRequest {
        if (tenantId == null || tenantId.isBlank()) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "沙箱请求缺少租户标识",
                    Map.<String, Object>of("field", "tenantId"));
        }
        if (code == null || code.isBlank()) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "沙箱待执行代码不能为空",
                    Map.<String, Object>of("field", "code"));
        }
        if (language == null || language.isBlank()) {
            language = "java";
        } else {
            language = language.trim().toLowerCase();
        }
        if (!"java".equals(language)) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "沙箱当前仅支持 java 语言",
                    Map.<String, Object>of("field", "language", "language", language));
        }
        if (timeoutMillis <= 0) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "沙箱超时阈值必须为正数",
                    Map.<String, Object>of("field", "timeoutMillis"));
        }
        if (memoryLimitMb <= 0) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "沙箱内存限制必须为正数",
                    Map.<String, Object>of("field", "memoryLimitMb"));
        }
        if (cpuLimit <= 0) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "沙箱 CPU 限制必须为正数",
                    Map.<String, Object>of("field", "cpuLimit"));
        }
        userId = userId == null || userId.isBlank() ? "anonymous" : userId;
    }

    public static Builder builder() {
        return new Builder();
    }

    public static final class Builder {
        private String tenantId;
        private String userId;
        private String agentId;
        private String executionId;
        private String traceId;
        private String code;
        private String language = "java";
        private String stdin;
        private long timeoutMillis = DEFAULT_TIMEOUT_MILLIS;
        private int memoryLimitMb = DEFAULT_MEMORY_LIMIT_MB;
        private int cpuLimit = DEFAULT_CPU_LIMIT;

        public Builder tenantId(String value) { this.tenantId = value; return this; }
        public Builder userId(String value) { this.userId = value; return this; }
        public Builder agentId(String value) { this.agentId = value; return this; }
        public Builder executionId(String value) { this.executionId = value; return this; }
        public Builder traceId(String value) { this.traceId = value; return this; }
        public Builder code(String value) { this.code = value; return this; }
        public Builder language(String value) { this.language = value; return this; }
        public Builder stdin(String value) { this.stdin = value; return this; }
        public Builder timeoutMillis(long value) { this.timeoutMillis = value; return this; }
        public Builder memoryLimitMb(int value) { this.memoryLimitMb = value; return this; }
        public Builder cpuLimit(int value) { this.cpuLimit = value; return this; }

        public SandboxRequest build() {
            return new SandboxRequest(tenantId, userId, agentId, executionId, traceId, code, language, stdin,
                    timeoutMillis, memoryLimitMb, cpuLimit);
        }
    }
}
