package com.jn.harness.sandbox;

import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.error.HarnessException;
import com.jn.harness.observability.audit.AuditRecord;
import com.jn.harness.observability.audit.AuditService;
import com.jn.harness.sandbox.local.LocalProcessSandbox;
import com.jn.harness.sandbox.model.SandboxRequest;
import com.jn.harness.sandbox.model.SandboxResult;
import com.jn.harness.sandbox.model.SandboxStatus;
import com.jn.harness.sandbox.service.SandboxService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Clock;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 8.6 验证：沙箱执行服务输出审计记录并写入执行审计服务（SANDBOX_EXECUTION）。 */
class SandboxServiceTest {

    @Test
    void writesSandboxAuditRecordsToAuditService(@TempDir Path workRoot) {
        AuditService auditService = new AuditService();
        SandboxService service = new SandboxService(
                new LocalProcessSandbox(workRoot, Clock.systemUTC()), auditService);
        assertEquals("local", service.port().mode());

        SandboxResult ok = service.execute(SandboxRequest.builder()
                .tenantId("tenant-a").userId("user-1").agentId("case-heal")
                .executionId("exec-audit-1").traceId("trace-audit-1")
                .code("System.out.println(\"audit-ok\");").build());
        assertEquals(SandboxStatus.COMPLETED, ok.status());

        List<AuditRecord> records = auditService.findByCategory(SandboxService.AUDIT_CATEGORY);
        assertEquals(1, records.size());
        AuditRecord record = records.get(0);
        assertEquals("exec-audit-1", record.executionId());
        assertEquals("tenant-a", record.tenantId());
        assertEquals("user-1", record.userId());
        assertEquals("case-heal", record.agentId());
        assertEquals("SANDBOX_EXECUTION", record.category());
        assertTrue(record.summary().contains("COMPLETED"));
        assertEquals("local", record.detail().get("mode"));
        assertTrue(String.valueOf(record.detail().get("codeDigest")).startsWith("sha256:"));
        assertEquals("COMPLETED", record.detail().get("status"));
        assertEquals(0, record.detail().get("exitCode"));
        assertEquals(false, record.detail().get("timedOut"));
        assertEquals(false, record.detail().get("resourceExceeded"));
        assertEquals(List.of(), record.detail().get("violations"));
        assertNotNull(record.detail().get("durationMillis"));
        assertNotNull(record.detail().get("memoryLimitMb"));
        assertNotNull(record.detail().get("cpuLimit"));
        assertNotNull(record.detail().get("timeoutMillis"));
        assertNotNull(record.detail().get("stdoutBytes"));
        assertNotNull(record.detail().get("stderrBytes"));
        assertFalse(String.valueOf(record.detail().get("startedAt")).isBlank());
        assertFalse(String.valueOf(record.detail().get("finishedAt")).isBlank());

        // 越权访问同样写入审计，包含越权类型明细
        SandboxResult blocked = service.execute(SandboxRequest.builder()
                .tenantId("tenant-a").executionId("exec-audit-2")
                .code("new java.net.Socket(\"127.0.0.1\", 80);").build());
        assertEquals(SandboxStatus.VIOLATION, blocked.status());
        List<AuditRecord> all = auditService.findByCategory(SandboxService.AUDIT_CATEGORY);
        assertEquals(2, all.size());
        AuditRecord violationRecord = all.stream()
                .filter(r -> "exec-audit-2".equals(r.executionId())).findFirst().orElseThrow();
        assertEquals("VIOLATION", violationRecord.detail().get("status"));
        assertEquals(true, violationRecord.detail().get("timedOut").equals(false));
        @SuppressWarnings("unchecked")
        List<String> violations = (List<String>) violationRecord.detail().get("violations");
        assertFalse(violations.isEmpty());
        assertTrue(violations.get(0).contains("network_access"));
        assertEquals(2, service.auditRecords().size());
    }

    @Test
    void nullRequestIsRejected(@TempDir Path workRoot) {
        SandboxService service = new SandboxService(new LocalProcessSandbox(workRoot, Clock.systemUTC()));
        HarnessException ex = assertThrows(HarnessException.class, () -> service.execute(null));
        assertEquals(ErrorCode.VALIDATION_ERROR, ex.errorCode());
        assertEquals("request", ex.detail("field").orElse(""));
        assertTrue(service.auditRecords().isEmpty());
    }
}
