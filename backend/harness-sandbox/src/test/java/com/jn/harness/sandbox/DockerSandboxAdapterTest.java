package com.jn.harness.sandbox;

import com.jn.harness.sandbox.docker.DockerSandboxAdapter;
import com.jn.harness.sandbox.model.SandboxRequest;
import com.jn.harness.sandbox.model.SandboxResult;
import com.jn.harness.sandbox.model.SandboxStatus;
import com.jn.harness.sandbox.model.SandboxViolation;
import com.jn.harness.sandbox.policy.SandboxPolicyInspector;
import com.jn.harness.sandbox.process.ProcessExecutor;
import com.jn.harness.sandbox.process.ProcessOutcome;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 8.6 验证：Docker 沙箱适配的命令参数（网络/内存/CPU/受限目录）、超时/超资源分类、越权阻止与审计。 */
class DockerSandboxAdapterTest {

    private static final class StubExecutor implements ProcessExecutor {
        final AtomicBoolean invoked = new AtomicBoolean(false);
        final AtomicReference<List<String>> command = new AtomicReference<>();
        final AtomicReference<Path> workingDir = new AtomicReference<>();
        final AtomicReference<Duration> timeout = new AtomicReference<>();
        final AtomicBoolean dirExistedDuringCall = new AtomicBoolean(false);
        final AtomicBoolean sourceExistedDuringCall = new AtomicBoolean(false);
        final ProcessOutcome outcome;
        final RuntimeException failure;

        StubExecutor(ProcessOutcome outcome) {
            this.outcome = outcome;
            this.failure = null;
        }

        StubExecutor(RuntimeException failure) {
            this.outcome = null;
            this.failure = failure;
        }

        @Override
        public ProcessOutcome execute(List<String> command, Path workingDir, String stdin,
                                      Map<String, String> environment, Duration timeout) {
            invoked.set(true);
            this.command.set(command);
            this.workingDir.set(workingDir);
            this.timeout.set(timeout);
            this.dirExistedDuringCall.set(workingDir != null && Files.exists(workingDir));
            this.sourceExistedDuringCall.set(workingDir != null
                    && Files.exists(workingDir.resolve("SandboxMain.java")));
            if (failure != null) {
                throw failure;
            }
            return outcome;
        }
    }

    private static SandboxRequest request(String code) {
        return SandboxRequest.builder()
                .tenantId("tenant-a").userId("user-1").agentId("case-heal")
                .executionId("exec-docker-1").traceId("trace-docker-1")
                .code(code).timeoutMillis(2000).memoryLimitMb(256).cpuLimit(2).build();
    }

    @Test
    void buildsIsolatedDockerCommandAndReturnsCompletedAudit() {
        StubExecutor executor = new StubExecutor(new ProcessOutcome(0, "docker-ok\n", "", false, 120));
        DockerSandboxAdapter adapter = new DockerSandboxAdapter(executor, new SandboxPolicyInspector(),
                Clock.systemUTC());
        SandboxResult result = adapter.execute(request("System.out.println(\"docker-ok\");"));

        assertEquals(SandboxStatus.COMPLETED, result.status());
        assertEquals("docker", adapter.mode());
        assertEquals("docker", result.audit().mode());
        assertEquals(0, result.exitCode());
        assertTrue(result.stdout().contains("docker-ok"));

        assertTrue(executor.invoked.get());
        List<String> cmd = executor.command.get();
        assertEquals("docker", cmd.get(0));
        assertEquals("run", cmd.get(1));
        assertTrue(cmd.contains("--rm"));
        assertTrue(cmd.contains("--network=none"), "必须禁止容器网络访问");
        assertTrue(cmd.contains("--memory=256m"));
        assertTrue(cmd.contains("--memory-swap=256m"));
        assertTrue(cmd.contains("--cpus=2"));
        assertTrue(cmd.contains("--pids-limit=128"));
        assertTrue(cmd.contains("-w"));
        assertTrue(cmd.contains("/workspace"));
        assertTrue(cmd.contains(DockerSandboxAdapter.DEFAULT_IMAGE));
        assertTrue(cmd.contains("sh"));
        assertTrue(cmd.contains("-c"));
        String innerScript = cmd.get(cmd.size() - 1);
        assertTrue(innerScript.contains("javac"), "容器内编译，实际=" + innerScript);
        assertTrue(innerScript.contains("java -Xmx256m"));
        assertTrue(innerScript.contains("-XX:ActiveProcessorCount=2"));
        assertTrue(innerScript.contains("SandboxMain"));
        assertEquals(Duration.ofMillis(2000), executor.timeout.get());

        // 挂载目录为独立受限工作目录，执行结束后清理
        String volumeArg = cmd.get(cmd.indexOf("-v") + 1);
        assertTrue(volumeArg.endsWith(":/workspace"));
        assertTrue(executor.dirExistedDuringCall.get(), "执行期间挂载目录应存在");
        assertTrue(executor.sourceExistedDuringCall.get(), "执行期间应已写入待编译源码");
        assertFalse(Files.exists(executor.workingDir.get()), "执行结束后应清理工作目录");
    }

    @Test
    void timeoutMapsToTimeoutStatus() {
        StubExecutor executor = new StubExecutor(new ProcessOutcome(-1, "partial", "", true, 2000));
        DockerSandboxAdapter adapter = new DockerSandboxAdapter(executor, new SandboxPolicyInspector(),
                Clock.systemUTC());
        SandboxResult result = adapter.execute(request("Thread.sleep(9999);"));
        assertEquals(SandboxStatus.TIMEOUT, result.status());
        assertTrue(result.timedOut());
        assertEquals(-1, result.exitCode());
        assertTrue(result.stderr().contains("超时"));
        assertTrue(result.audit().timedOut());
    }

    @Test
    void resourceExceededMapsFromOomExitOrMemoryKill() {
        DockerSandboxAdapter oom = new DockerSandboxAdapter(
                new StubExecutor(new ProcessOutcome(3, "", "java.lang.OutOfMemoryError: Java heap space", false, 30)),
                new SandboxPolicyInspector(), Clock.systemUTC());
        SandboxResult r1 = oom.execute(request("System.out.println(1);"));
        assertEquals(SandboxStatus.RESOURCE_EXCEEDED, r1.status());
        assertTrue(r1.resourceExceeded());
        assertTrue(r1.audit().resourceExceeded());

        DockerSandboxAdapter killed = new DockerSandboxAdapter(
                new StubExecutor(new ProcessOutcome(137, "", "Killed", false, 40)),
                new SandboxPolicyInspector(), Clock.systemUTC());
        SandboxResult r2 = killed.execute(request("System.out.println(1);"));
        assertEquals(SandboxStatus.RESOURCE_EXCEEDED, r2.status());
        assertTrue(r2.stderr().contains("资源超限"));
    }

    @Test
    void violationBlockedWithoutInvokingDocker() {
        StubExecutor executor = new StubExecutor(new ProcessOutcome(0, "should-not-run", "", false, 1));
        DockerSandboxAdapter adapter = new DockerSandboxAdapter(executor, new SandboxPolicyInspector(),
                Clock.systemUTC());
        SandboxResult result = adapter.execute(request("String s = System.getenv(\"PATH\"); System.out.println(s);"));
        assertEquals(SandboxStatus.VIOLATION, result.status());
        assertFalse(executor.invoked.get(), "越权代码不得调用 docker");
        assertTrue(result.violations().stream()
                .anyMatch(v -> SandboxViolation.TYPE_SENSITIVE_ACCESS.equals(v.type())));
        assertEquals("docker", result.audit().mode());
        assertTrue(result.stderr().contains("越权访问被阻止"));
    }

    @Test
    void nonZeroExitMapsToFailed() {
        StubExecutor executor = new StubExecutor(new ProcessOutcome(2, "", "error: boom", false, 50));
        DockerSandboxAdapter adapter = new DockerSandboxAdapter(executor, new SandboxPolicyInspector(),
                Clock.systemUTC());
        SandboxResult result = adapter.execute(request("throw new RuntimeException(\"boom\");"));
        assertEquals(SandboxStatus.FAILED, result.status());
        assertEquals(2, result.exitCode());
        assertTrue(result.stderr().contains("boom"));
        assertFalse(result.timedOut());
        assertFalse(result.resourceExceeded());
    }
}
