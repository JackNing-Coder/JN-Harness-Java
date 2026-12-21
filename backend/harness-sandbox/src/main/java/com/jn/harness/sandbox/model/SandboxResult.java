package com.jn.harness.sandbox.model;

import java.util.List;

/** 沙箱执行结果：状态、标准输出/错误、退出码、耗时、代码摘要与审计记录。 */
public record SandboxResult(
        String sandboxId,
        SandboxStatus status,
        String stdout,
        String stderr,
        int exitCode,
        long durationMillis,
        String codeDigest,
        SandboxAuditRecord audit) {

    public boolean succeeded() {
        return status == SandboxStatus.COMPLETED;
    }

    public boolean timedOut() {
        return status == SandboxStatus.TIMEOUT;
    }

    public boolean resourceExceeded() {
        return status == SandboxStatus.RESOURCE_EXCEEDED;
    }

    public boolean violated() {
        return status == SandboxStatus.VIOLATION;
    }

    public List<SandboxViolation> violations() {
        return audit == null ? List.of() : audit.violations();
    }
}
