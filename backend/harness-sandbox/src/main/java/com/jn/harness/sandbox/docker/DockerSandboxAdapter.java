package com.jn.harness.sandbox.docker;

import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.error.HarnessException;
import com.jn.harness.common.util.HashUtils;
import com.jn.harness.sandbox.model.SandboxAuditRecord;
import com.jn.harness.sandbox.model.SandboxRequest;
import com.jn.harness.sandbox.model.SandboxResult;
import com.jn.harness.sandbox.model.SandboxStatus;
import com.jn.harness.sandbox.model.SandboxViolation;
import com.jn.harness.sandbox.policy.SandboxPolicyInspector;
import com.jn.harness.sandbox.port.SandboxPort;
import com.jn.harness.sandbox.process.ProcessExecutor;
import com.jn.harness.sandbox.process.ProcessOutcome;
import com.jn.harness.sandbox.process.SourcePreparation;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/**
 * prod Docker 沙箱适配：以 --network=none、内存/CPU/pids 限制与受限挂载目录运行一次性容器，
 * 容器内完成编译与执行；执行前同样经过策略检查并输出完整审计记录。
 */
public class DockerSandboxAdapter implements SandboxPort {

    public static final String MODE = "docker";
    public static final String DEFAULT_IMAGE = "eclipse-temurin:21-jdk";
    private static final int PIDS_LIMIT = 128;

    private final ProcessExecutor processExecutor;
    private final SandboxPolicyInspector inspector;
    private final Clock clock;
    private final String image;

    public DockerSandboxAdapter(ProcessExecutor processExecutor, SandboxPolicyInspector inspector, Clock clock) {
        this(processExecutor, inspector, clock, DEFAULT_IMAGE);
    }

    public DockerSandboxAdapter(ProcessExecutor processExecutor, SandboxPolicyInspector inspector, Clock clock,
                                String image) {
        if (processExecutor == null) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "Docker 沙箱缺少进程执行器",
                    Map.<String, Object>of("field", "processExecutor"));
        }
        this.processExecutor = processExecutor;
        this.inspector = inspector == null ? new SandboxPolicyInspector() : inspector;
        this.clock = clock == null ? Clock.systemUTC() : clock;
        this.image = image == null || image.isBlank() ? DEFAULT_IMAGE : image.trim();
    }

    @Override
    public String mode() {
        return MODE;
    }

    @Override
    public SandboxResult execute(SandboxRequest request) {
        if (request == null) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "沙箱执行请求不能为空",
                    Map.<String, Object>of("field", "request"));
        }
        String sandboxId = "sbx-" + UUID.randomUUID();
        Instant startedAt = clock.instant();
        long startNanos = System.nanoTime();
        Path work = Path.of(System.getProperty("java.io.tmpdir"), "jn-harness-docker-" + sandboxId)
                .toAbsolutePath().normalize();

        List<SandboxViolation> violations = inspector.inspect(request.code());
        if (!violations.isEmpty()) {
            long durationMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
            String detail = violations.stream().map(v -> v.type() + ": " + v.detail())
                    .reduce((a, b) -> a + "; " + b).orElse("策略检查未通过");
            return buildResult(sandboxId, request, SandboxStatus.VIOLATION, "", "沙箱越权访问被阻止（" + detail + "）",
                    -1, durationMillis, violations, startedAt);
        }

        try {
            Files.createDirectories(work);
            SourcePreparation.PreparedSource prepared = SourcePreparation.prepare(request.code());
            Files.writeString(work.resolve(prepared.fileName()), prepared.sourceCode(), StandardCharsets.UTF_8);

            String innerScript = "javac -encoding UTF-8 " + prepared.fileName()
                    + " && java -Xmx" + request.memoryLimitMb() + "m"
                    + " -XX:ActiveProcessorCount=" + request.cpuLimit()
                    + " -XX:+ExitOnOutOfMemoryError -cp . " + prepared.className();

            List<String> command = new ArrayList<>();
            command.add("docker");
            command.add("run");
            command.add("--rm");
            command.add("--network=none");
            command.add("--memory=" + request.memoryLimitMb() + "m");
            command.add("--memory-swap=" + request.memoryLimitMb() + "m");
            command.add("--cpus=" + request.cpuLimit());
            command.add("--pids-limit=" + PIDS_LIMIT);
            command.add("-v");
            command.add(work + ":/workspace");
            command.add("-w");
            command.add("/workspace");
            command.add(image);
            command.add("sh");
            command.add("-c");
            command.add(innerScript);

            ProcessOutcome outcome = processExecutor.execute(command, work, request.stdin(), null,
                    Duration.ofMillis(request.timeoutMillis()));
            long durationMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);

            SandboxStatus status;
            String stderr = outcome.stderr() == null ? "" : outcome.stderr();
            int exitCode = outcome.exitCode();
            String extra = null;
            if (outcome.timedOut()) {
                status = SandboxStatus.TIMEOUT;
                exitCode = -1;
                extra = "沙箱执行超时（超时阈值 " + request.timeoutMillis() + " ms），容器已强制终止";
            } else if (exitCode == 3 || exitCode == 137 || stderr.contains("OutOfMemoryError")) {
                status = SandboxStatus.RESOURCE_EXCEEDED;
                extra = "沙箱资源超限（内存限制 " + request.memoryLimitMb() + " MB，CPU 限制 "
                        + request.cpuLimit() + "），容器已终止";
            } else if (exitCode == 0) {
                status = SandboxStatus.COMPLETED;
            } else {
                status = SandboxStatus.FAILED;
            }
            if (extra != null) {
                stderr = stderr.isBlank() ? extra : stderr.trim() + "\n" + extra;
            }
            return buildResult(sandboxId, request, status, outcome.stdout() == null ? "" : outcome.stdout(),
                    stderr, exitCode, durationMillis, List.of(), startedAt);
        } catch (IOException e) {
            long durationMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
            return buildResult(sandboxId, request, SandboxStatus.FAILED, "",
                    "Docker 沙箱准备失败: " + e.getMessage(), -1, durationMillis, List.of(), startedAt);
        } finally {
            deleteRecursively(work);
        }
    }

    private SandboxResult buildResult(String sandboxId, SandboxRequest request, SandboxStatus status,
                                      String stdout, String stderr, int exitCode, long durationMillis,
                                      List<SandboxViolation> violations, Instant startedAt) {
        String safeStdout = stdout == null ? "" : stdout;
        String safeStderr = stderr == null ? "" : stderr;
        String digest = "sha256:" + HashUtils.sha256Hex(request.code());
        SandboxAuditRecord audit = new SandboxAuditRecord(
                sandboxId, request.tenantId(), request.userId(), request.agentId(), request.executionId(),
                request.traceId(), MODE, request.language(), digest, request.code().length(),
                durationMillis, request.memoryLimitMb(), request.cpuLimit(), request.timeoutMillis(),
                exitCode, status, status == SandboxStatus.TIMEOUT, status == SandboxStatus.RESOURCE_EXCEEDED,
                violations, safeStdout.getBytes(StandardCharsets.UTF_8).length,
                safeStderr.getBytes(StandardCharsets.UTF_8).length, startedAt, clock.instant());
        return new SandboxResult(sandboxId, status, safeStdout, safeStderr, exitCode, durationMillis, digest, audit);
    }

    private static void deleteRecursively(Path dir) {
        if (dir == null) {
            return;
        }
        // 容器进程被强制终止后，Windows 下文件句柄释放存在短暂延迟，需重试清理
        for (int attempt = 0; attempt < 10; attempt++) {
            if (!Files.exists(dir)) {
                return;
            }
            try (var stream = Files.walk(dir)) {
                stream.sorted(Comparator.reverseOrder()).forEach(path -> {
                    try {
                        Files.deleteIfExists(path);
                    } catch (IOException ignored) {
                        // 句柄尚未释放，交由下一轮重试
                    }
                });
            } catch (IOException ignored) {
                // 句柄尚未释放，交由下一轮重试
            }
            if (!Files.exists(dir)) {
                return;
            }
            try {
                Thread.sleep(50L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }
}
