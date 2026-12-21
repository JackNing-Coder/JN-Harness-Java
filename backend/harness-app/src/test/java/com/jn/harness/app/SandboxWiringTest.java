package com.jn.harness.app;

import com.jn.harness.app.config.SandboxConfiguration;
import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.error.HarnessException;
import com.jn.harness.observability.audit.AuditRecord;
import com.jn.harness.observability.audit.AuditService;
import com.jn.harness.sandbox.docker.DockerSandboxAdapter;
import com.jn.harness.sandbox.local.LocalProcessSandbox;
import com.jn.harness.sandbox.model.SandboxRequest;
import com.jn.harness.sandbox.model.SandboxResult;
import com.jn.harness.sandbox.model.SandboxStatus;
import com.jn.harness.sandbox.policy.SandboxPolicyInspector;
import com.jn.harness.sandbox.port.SandboxPort;
import com.jn.harness.sandbox.process.ProcessExecutor;
import com.jn.harness.sandbox.service.SandboxService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.context.ActiveProfiles;

import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 阶段 8 沙箱装配集成测试：
 * 验证 local profile 下沙箱端口装配为本地受限子进程适配，执行结果与审计记录写入执行审计服务，
 * 越权代码被阻止并记录，沙箱模式选择遵循 harness.sandbox.mode 配置。
 */
@SpringBootTest
@ActiveProfiles("local")
class SandboxWiringTest {

    @Autowired
    private SandboxPort sandboxPort;

    @Autowired
    private SandboxService sandboxService;

    @Autowired
    private AuditService auditService;

    @Test
    void localSandboxPortIsWiredAndWritesAuditRecords() {
        assertEquals("local", sandboxPort.mode());
        assertInstanceOf(LocalProcessSandbox.class, sandboxPort);

        String executionId = "exec-sbx-wiring-" + uniqueSuffix();
        SandboxResult result = sandboxService.execute(SandboxRequest.builder()
                .tenantId("demo-tenant")
                .userId("u-sandbox")
                .agentId("case-heal")
                .executionId(executionId)
                .traceId("trace-sbx-wiring")
                .code("System.out.println(\"wired-ok\");")
                .timeoutMillis(5000)
                .memoryLimitMb(128)
                .cpuLimit(1)
                .build());

        assertEquals(SandboxStatus.COMPLETED, result.status(), "stderr=" + result.stderr());
        assertEquals(0, result.exitCode());
        assertTrue(result.stdout().contains("wired-ok"));

        List<AuditRecord> records = auditService.findByCategory(SandboxService.AUDIT_CATEGORY).stream()
                .filter(r -> executionId.equals(r.executionId())).toList();
        assertEquals(1, records.size(), "沙箱执行应写入一条 SANDBOX_EXECUTION 审计记录");
        AuditRecord record = records.get(0);
        assertEquals("demo-tenant", record.tenantId());
        assertEquals("u-sandbox", record.userId());
        assertEquals("case-heal", record.agentId());
        assertTrue(record.summary().contains("COMPLETED"));
        assertEquals("local", record.detail().get("mode"));
        assertTrue(String.valueOf(record.detail().get("codeDigest")).startsWith("sha256:"));
        assertEquals("COMPLETED", record.detail().get("status"));
        assertEquals(0, record.detail().get("exitCode"));
        assertEquals(false, record.detail().get("timedOut"));
        assertEquals(false, record.detail().get("resourceExceeded"));
        assertEquals(List.of(), record.detail().get("violations"));
        assertEquals(128, record.detail().get("memoryLimitMb"));
        assertEquals(1, record.detail().get("cpuLimit"));
        assertEquals(5000L, record.detail().get("timeoutMillis"));
    }

    @Test
    void violationIsBlockedAndAudited() {
        String executionId = "exec-sbx-blocked-" + uniqueSuffix();
        SandboxResult result = sandboxService.execute(SandboxRequest.builder()
                .tenantId("demo-tenant")
                .executionId(executionId)
                .code("new java.net.Socket(\"127.0.0.1\", 80);")
                .build());

        assertEquals(SandboxStatus.VIOLATION, result.status());
        assertEquals(-1, result.exitCode());
        assertTrue(result.violated());

        AuditRecord record = auditService.findByCategory(SandboxService.AUDIT_CATEGORY).stream()
                .filter(r -> executionId.equals(r.executionId())).findFirst().orElseThrow();
        assertEquals("VIOLATION", record.detail().get("status"));
        Object violations = record.detail().get("violations");
        assertTrue(violations instanceof List<?> && !((List<?>) violations).isEmpty());
    }

    @Test
    void sandboxModeSelectionFollowsConfiguration() {
        SandboxConfiguration configuration = new SandboxConfiguration();
        SandboxPolicyInspector inspector = configuration.sandboxPolicyInspector();
        ProcessExecutor executor = configuration.sandboxProcessExecutor();

        SandboxPort docker = configuration.sandboxPort(new MockEnvironment()
                .withProperty("harness.sandbox.mode", "docker")
                .withProperty("harness.sandbox.image", "custom/jdk:21"), executor, inspector);
        assertInstanceOf(DockerSandboxAdapter.class, docker);
        assertEquals("docker", docker.mode());

        SandboxPort local = configuration.sandboxPort(new MockEnvironment()
                .withProperty("harness.sandbox.mode", "local"), executor, inspector);
        assertInstanceOf(LocalProcessSandbox.class, local);
        assertEquals("local", local.mode());

        HarnessException ex = assertThrows(HarnessException.class, () -> configuration.sandboxPort(
                new MockEnvironment().withProperty("harness.sandbox.mode", "firecracker"), executor, inspector));
        assertEquals(ErrorCode.VALIDATION_ERROR, ex.errorCode());
        assertEquals("harness.sandbox.mode", ex.detail("field").orElse(""));
    }

    private static String uniqueSuffix() {
        return UUID.randomUUID().toString().substring(0, 8);
    }
}
