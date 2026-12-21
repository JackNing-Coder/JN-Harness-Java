package com.jn.harness.sandbox.model;

import java.time.Instant;
import java.util.List;

/** 沙箱执行审计记录：代码摘要、资源消耗与退出结果等完整要素。 */
public record SandboxAuditRecord(
        String sandboxId,
        String tenantId,
        String userId,
        String agentId,
        String executionId,
        String traceId,
        String mode,
        String language,
        String codeDigest,
        int codeLength,
        long durationMillis,
        int memoryLimitMb,
        int cpuLimit,
        long timeoutMillis,
        int exitCode,
        SandboxStatus status,
        boolean timedOut,
        boolean resourceExceeded,
        List<SandboxViolation> violations,
        int stdoutBytes,
        int stderrBytes,
        Instant startedAt,
        Instant finishedAt) {

    public SandboxAuditRecord {
        violations = violations == null ? List.of() : List.copyOf(violations);
    }
}
