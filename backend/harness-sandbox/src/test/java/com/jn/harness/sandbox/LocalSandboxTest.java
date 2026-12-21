package com.jn.harness.sandbox;

import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.error.HarnessException;
import com.jn.harness.sandbox.local.LocalProcessSandbox;
import com.jn.harness.sandbox.model.SandboxAuditRecord;
import com.jn.harness.sandbox.model.SandboxRequest;
import com.jn.harness.sandbox.model.SandboxResult;
import com.jn.harness.sandbox.model.SandboxStatus;
import com.jn.harness.sandbox.model.SandboxViolation;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 8.6 验证：local 受限子进程正常执行、超时/超资源终止、越权访问被阻止与审计字段完整。 */
class LocalSandboxTest {

    private static SandboxRequest.Builder baseRequest(String code) {
        return SandboxRequest.builder()
                .tenantId("tenant-a")
                .userId("user-1")
                .agentId("stress-orchestration")
                .executionId("exec-sbx-1")
                .traceId("trace-sbx-1")
                .code(code)
                .timeoutMillis(5000)
                .memoryLimitMb(128)
                .cpuLimit(1);
    }

    @Test
    void normalExecutionReturnsResultWithCompleteAudit(@TempDir Path workRoot) throws Exception {
        LocalProcessSandbox sandbox = new LocalProcessSandbox(workRoot, Clock.systemUTC());
        String code = "System.out.println(\"hello sandbox\");";
        SandboxResult result = sandbox.execute(baseRequest(code).build());

        assertEquals(SandboxStatus.COMPLETED, result.status());
        assertEquals(0, result.exitCode());
        assertTrue(result.stdout().contains("hello sandbox"));
        assertTrue(result.succeeded());
        assertFalse(result.timedOut());
        assertFalse(result.resourceExceeded());
        assertFalse(result.violated());

        // 审计字段完整：代码摘要、资源消耗、退出结果与上下文
        SandboxAuditRecord audit = result.audit();
        assertNotNull(audit);
        assertTrue(audit.sandboxId().startsWith("sbx-"));
        assertEquals("tenant-a", audit.tenantId());
        assertEquals("user-1", audit.userId());
        assertEquals("stress-orchestration", audit.agentId());
        assertEquals("exec-sbx-1", audit.executionId());
        assertEquals("trace-sbx-1", audit.traceId());
        assertEquals("local", audit.mode());
        assertEquals("java", audit.language());
        assertTrue(audit.codeDigest().startsWith("sha256:"));
        assertEquals("sha256:".length() + 64, audit.codeDigest().length());
        assertEquals(result.codeDigest(), audit.codeDigest());
        assertEquals(code.length(), audit.codeLength());
        assertTrue(audit.durationMillis() >= 0);
        assertEquals(128, audit.memoryLimitMb());
        assertEquals(1, audit.cpuLimit());
        assertEquals(5000, audit.timeoutMillis());
        assertEquals(0, audit.exitCode());
        assertEquals(SandboxStatus.COMPLETED, audit.status());
        assertFalse(audit.timedOut());
        assertFalse(audit.resourceExceeded());
        assertTrue(audit.violations().isEmpty());
        assertEquals(result.stdout().getBytes(StandardCharsets.UTF_8).length, audit.stdoutBytes());
        assertEquals(result.stderr().getBytes(StandardCharsets.UTF_8).length, audit.stderrBytes());
        assertNotNull(audit.startedAt());
        assertNotNull(audit.finishedAt());

        // 工作目录在结束后清理
        assertFalse(Files.exists(workRoot.resolve(result.sandboxId())));
    }

    @Test
    void fullClassCodeExecutesWithClassName(@TempDir Path workRoot) {
        LocalProcessSandbox sandbox = new LocalProcessSandbox(workRoot, Clock.systemUTC());
        String code = "public class HelloSandbox {\n"
                + "    public static void main(String[] args) {\n"
                + "        System.out.println(\"class-ok:\" + (1 + 2));\n"
                + "    }\n"
                + "}\n";
        SandboxResult result = sandbox.execute(baseRequest(code).build());
        assertEquals(SandboxStatus.COMPLETED, result.status());
        assertEquals(0, result.exitCode());
        assertTrue(result.stdout().contains("class-ok:3"));
    }

    @Test
    void timeoutTerminatesProcessWithReason(@TempDir Path workRoot) {
        LocalProcessSandbox sandbox = new LocalProcessSandbox(workRoot, Clock.systemUTC());
        SandboxResult result = sandbox.execute(baseRequest("Thread.sleep(5000);")
                .timeoutMillis(300).build());
        assertEquals(SandboxStatus.TIMEOUT, result.status());
        assertTrue(result.timedOut());
        assertEquals(-1, result.exitCode());
        assertTrue(result.stderr().contains("超时"), "应返回超时原因，实际=" + result.stderr());
        assertTrue(result.audit().timedOut());
        assertEquals(SandboxStatus.TIMEOUT, result.audit().status());
        assertTrue(result.durationMillis() < 4500, "超时后应尽快强制终止子进程");
    }

    @Test
    void memoryLimitExceededTerminatesWithResourceReason(@TempDir Path workRoot) {
        LocalProcessSandbox sandbox = new LocalProcessSandbox(workRoot, Clock.systemUTC());
        String code = "byte[] block = new byte[64 * 1024 * 1024];\nSystem.out.println(block.length);";
        SandboxResult result = sandbox.execute(baseRequest(code)
                .memoryLimitMb(32).timeoutMillis(10000).build());
        assertEquals(SandboxStatus.RESOURCE_EXCEEDED, result.status(),
                "超过堆限制应判定为资源超限，stderr=" + result.stderr());
        assertTrue(result.resourceExceeded());
        assertEquals(SandboxStatus.RESOURCE_EXCEEDED, result.audit().status());
        assertTrue(result.audit().resourceExceeded());
        assertTrue(result.stderr().contains("资源超限"), "应返回资源超限原因，实际=" + result.stderr());
    }

    @Test
    void networkAccessViolationIsBlockedBeforeExecution(@TempDir Path workRoot) {
        LocalProcessSandbox sandbox = new LocalProcessSandbox(workRoot, Clock.systemUTC());
        String code = "System.out.println(\"before\");\n"
                + "java.net.Socket socket = new java.net.Socket(\"127.0.0.1\", 80);";
        SandboxResult result = sandbox.execute(baseRequest(code).build());
        assertEquals(SandboxStatus.VIOLATION, result.status());
        assertTrue(result.violated());
        assertEquals(-1, result.exitCode());
        assertTrue(result.stderr().contains("沙箱越权访问被阻止"));
        assertTrue(result.stdout().isEmpty(), "越权代码不得进入执行阶段");
        assertTrue(result.violations().stream()
                .anyMatch(v -> SandboxViolation.TYPE_NETWORK_ACCESS.equals(v.type())));
        assertEquals("local", result.audit().mode());
        assertFalse(result.audit().violations().isEmpty());
    }

    @Test
    void restrictedPathViolationIsBlocked(@TempDir Path workRoot) {
        LocalProcessSandbox sandbox = new LocalProcessSandbox(workRoot, Clock.systemUTC());
        SandboxResult result = sandbox.execute(baseRequest(
                "String path = \"/etc/passwd\"; System.out.println(path);").build());
        assertEquals(SandboxStatus.VIOLATION, result.status());
        assertTrue(result.violations().stream()
                .anyMatch(v -> SandboxViolation.TYPE_RESTRICTED_PATH.equals(v.type())));
        assertTrue(result.stderr().contains("restricted_path"));
    }

    @Test
    void processExecutionViolationIsBlocked(@TempDir Path workRoot) {
        LocalProcessSandbox sandbox = new LocalProcessSandbox(workRoot, Clock.systemUTC());
        SandboxResult result = sandbox.execute(baseRequest(
                "Runtime.getRuntime().exec(\"whoami\");").build());
        assertEquals(SandboxStatus.VIOLATION, result.status());
        assertTrue(result.violations().stream()
                .anyMatch(v -> SandboxViolation.TYPE_PROCESS_EXECUTION.equals(v.type())));
    }

    @Test
    void sensitiveAccessViolationIsBlocked(@TempDir Path workRoot) {
        LocalProcessSandbox sandbox = new LocalProcessSandbox(workRoot, Clock.systemUTC());
        SandboxResult result = sandbox.execute(baseRequest(
                "System.out.println(System.getenv(\"PATH\"));").build());
        assertEquals(SandboxStatus.VIOLATION, result.status());
        assertTrue(result.violations().stream()
                .anyMatch(v -> SandboxViolation.TYPE_SENSITIVE_ACCESS.equals(v.type())));
    }

    @Test
    void nonZeroExitIsFailedWithStderr(@TempDir Path workRoot) {
        LocalProcessSandbox sandbox = new LocalProcessSandbox(workRoot, Clock.systemUTC());
        SandboxResult result = sandbox.execute(baseRequest(
                "throw new IllegalStateException(\"boom\");").build());
        assertEquals(SandboxStatus.FAILED, result.status());
        assertTrue(result.exitCode() != 0);
        assertTrue(result.stderr().contains("boom"));
        assertEquals(SandboxStatus.FAILED, result.audit().status());
        assertFalse(result.timedOut());
        assertFalse(result.resourceExceeded());
    }

    @Test
    void compileErrorReturnsFailedWithDiagnostics(@TempDir Path workRoot) {
        LocalProcessSandbox sandbox = new LocalProcessSandbox(workRoot, Clock.systemUTC());
        SandboxResult result = sandbox.execute(baseRequest("this is not valid java code").build());
        assertEquals(SandboxStatus.FAILED, result.status());
        assertEquals(1, result.exitCode());
        assertTrue(result.stderr().contains("编译失败"), "编译错误应输出诊断信息，实际=" + result.stderr());
    }

    @Test
    void invalidRequestIsRejectedWithValidationError() {
        HarnessException noTenant = assertThrows(HarnessException.class,
                () -> SandboxRequest.builder().code("System.out.println(1);").build());
        assertEquals(ErrorCode.VALIDATION_ERROR, noTenant.errorCode());
        assertEquals("tenantId", noTenant.detail("field").orElse(""));

        HarnessException noCode = assertThrows(HarnessException.class,
                () -> SandboxRequest.builder().tenantId("t").code("  ").build());
        assertEquals(ErrorCode.VALIDATION_ERROR, noCode.errorCode());

        HarnessException badLanguage = assertThrows(HarnessException.class,
                () -> SandboxRequest.builder().tenantId("t").code("print(1)").language("python").build());
        assertEquals(ErrorCode.VALIDATION_ERROR, badLanguage.errorCode());
        assertEquals("language", badLanguage.detail("field").orElse(""));

        HarnessException badTimeout = assertThrows(HarnessException.class,
                () -> SandboxRequest.builder().tenantId("t").code("System.out.println(1);")
                        .timeoutMillis(0).build());
        assertEquals(ErrorCode.VALIDATION_ERROR, badTimeout.errorCode());

        HarnessException badMemory = assertThrows(HarnessException.class,
                () -> SandboxRequest.builder().tenantId("t").code("System.out.println(1);")
                        .memoryLimitMb(0).build());
        assertEquals(ErrorCode.VALIDATION_ERROR, badMemory.errorCode());

        HarnessException badCpu = assertThrows(HarnessException.class,
                () -> SandboxRequest.builder().tenantId("t").code("System.out.println(1);")
                        .cpuLimit(0).build());
        assertEquals(ErrorCode.VALIDATION_ERROR, badCpu.errorCode());
    }
}
