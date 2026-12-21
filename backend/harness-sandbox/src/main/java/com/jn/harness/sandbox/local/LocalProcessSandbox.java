package com.jn.harness.sandbox.local;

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
import com.jn.harness.sandbox.process.DefaultProcessExecutor;
import com.jn.harness.sandbox.process.ProcessExecutor;
import com.jn.harness.sandbox.process.ProcessOutcome;
import com.jn.harness.sandbox.process.SourcePreparation;

import javax.tools.Diagnostic;
import javax.tools.DiagnosticCollector;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.StandardJavaFileManager;
import javax.tools.ToolProvider;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/**
 * local 受限子进程沙箱适配：
 * 1) 执行前策略检查，命中网络/受限路径/进程执行/敏感访问直接阻止；
 * 2) 在独立工作目录编译并运行 Java 代码，子进程限制堆内存、CPU 可用核数、运行超时与受限目录/最小环境变量；
 * 3) 输出含代码摘要、资源消耗与退出结果的审计记录，主进程与其他沙箱互不影响。
 */
public class LocalProcessSandbox implements SandboxPort {

    public static final String MODE = "local";

    private final Path workRoot;
    private final Clock clock;
    private final ProcessExecutor processExecutor;
    private final SandboxPolicyInspector inspector;

    public LocalProcessSandbox(Path workRoot, Clock clock) {
        this(workRoot, clock, new DefaultProcessExecutor(), new SandboxPolicyInspector());
    }

    public LocalProcessSandbox(Path workRoot, Clock clock, ProcessExecutor processExecutor,
                               SandboxPolicyInspector inspector) {
        if (workRoot == null) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "沙箱工作根目录不能为空",
                    Map.<String, Object>of("field", "workRoot"));
        }
        this.workRoot = workRoot;
        this.clock = clock == null ? Clock.systemUTC() : clock;
        this.processExecutor = processExecutor == null ? new DefaultProcessExecutor() : processExecutor;
        this.inspector = inspector == null ? new SandboxPolicyInspector() : inspector;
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
        Path work = workRoot.resolve(sandboxId).toAbsolutePath().normalize();

        List<SandboxViolation> violations = inspector.inspect(request.code());
        if (!violations.isEmpty()) {
            long durationMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
            String detail = violations.stream()
                    .map(v -> v.type() + ": " + v.detail())
                    .reduce((a, b) -> a + "; " + b).orElse("策略检查未通过");
            return buildResult(sandboxId, request, SandboxStatus.VIOLATION, "", "沙箱越权访问被阻止（" + detail + "）",
                    -1, durationMillis, violations, startedAt);
        }

        try {
            Files.createDirectories(work);
            Path sourceDir = work.resolve("src");
            Path classesDir = work.resolve("classes");
            Files.createDirectories(sourceDir);
            Files.createDirectories(classesDir);

            SourcePreparation.PreparedSource prepared = SourcePreparation.prepare(request.code());
            Path sourceFile = sourceDir.resolve(prepared.fileName());
            Files.writeString(sourceFile, prepared.sourceCode(), StandardCharsets.UTF_8);

            String compileError = compile(sourceFile, classesDir, request.language());
            if (compileError != null) {
                long durationMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
                return buildResult(sandboxId, request, SandboxStatus.FAILED, "", compileError, 1,
                        durationMillis, List.of(), startedAt);
            }

            List<String> command = new ArrayList<>();
            command.add(javaExecutable());
            command.add("-Xmx" + request.memoryLimitMb() + "m");
            command.add("-XX:ActiveProcessorCount=" + request.cpuLimit());
            command.add("-XX:+ExitOnOutOfMemoryError");
            command.add("-Dfile.encoding=UTF-8");
            command.add("-Djava.io.tmpdir=" + work);
            command.add("-cp");
            command.add(classesDir.toString());
            command.add(prepared.className());

            ProcessOutcome outcome = processExecutor.execute(command, work, request.stdin(),
                    minimalEnvironment(work), Duration.ofMillis(request.timeoutMillis()));
            long durationMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);

            SandboxStatus status;
            String stderr = outcome.stderr() == null ? "" : outcome.stderr();
            int exitCode = outcome.exitCode();
            String extra = null;
            if (outcome.timedOut()) {
                status = SandboxStatus.TIMEOUT;
                exitCode = -1;
                extra = "沙箱执行超时（超时阈值 " + request.timeoutMillis() + " ms），已强制终止";
            } else if (exitCode == 3 || stderr.contains("OutOfMemoryError")) {
                status = SandboxStatus.RESOURCE_EXCEEDED;
                extra = "沙箱资源超限（内存限制 " + request.memoryLimitMb() + " MB，CPU 限制 "
                        + request.cpuLimit() + "），已终止执行";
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
                    "沙箱执行环境准备失败: " + e.getMessage(), -1, durationMillis, List.of(), startedAt);
        } finally {
            deleteRecursively(work);
        }
    }

    // ------------------------------------------------------------------ 编译与运行环境

    private String compile(Path sourceFile, Path classesDir, String language) {
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        if (compiler == null) {
            return "沙箱编译失败：当前运行环境缺少 JDK 编译器";
        }
        DiagnosticCollector<JavaFileObject> diagnostics = new DiagnosticCollector<>();
        try (StandardJavaFileManager fileManager = compiler.getStandardFileManager(
                diagnostics, null, StandardCharsets.UTF_8)) {
            Iterable<? extends JavaFileObject> units = fileManager.getJavaFileObjects(sourceFile.toFile());
            List<String> options = List.of("-d", classesDir.toString(), "-encoding", "UTF-8");
            Boolean success = compiler.getTask(null, fileManager, diagnostics, options, null, units).call();
            if (Boolean.TRUE.equals(success)) {
                return null;
            }
            StringBuilder sb = new StringBuilder("沙箱编译失败：");
            for (Diagnostic<? extends JavaFileObject> diagnostic : diagnostics.getDiagnostics()) {
                if (diagnostic.getKind() == Diagnostic.Kind.ERROR) {
                    sb.append("行 ").append(diagnostic.getLineNumber()).append(" ")
                            .append(diagnostic.getMessage(null)).append("; ");
                }
            }
            return sb.toString();
        } catch (IOException e) {
            return "沙箱编译异常: " + e.getMessage();
        }
    }

    private String javaExecutable() {
        boolean windows = System.getProperty("os.name", "").toLowerCase().contains("win");
        return Path.of(System.getProperty("java.home"), "bin", windows ? "java.exe" : "java").toString();
    }

    private Map<String, String> minimalEnvironment(Path work) {
        Map<String, String> env = new LinkedHashMap<>();
        String systemRoot = System.getenv("SystemRoot");
        if (systemRoot != null && !systemRoot.isBlank()) {
            env.put("SystemRoot", systemRoot);
        }
        env.put("TMP", work.toString());
        env.put("TEMP", work.toString());
        env.put("TMPDIR", work.toString());
        return env;
    }

    private SandboxResult buildResult(String sandboxId, SandboxRequest request, SandboxStatus status,
                                      String stdout, String stderr, int exitCode, long durationMillis,
                                      List<SandboxViolation> violations, Instant startedAt) {
        String safeStdout = stdout == null ? "" : stdout;
        String safeStderr = stderr == null ? "" : stderr;
        String digest = "sha256:" + HashUtils.sha256Hex(request.code());
        Instant finishedAt = clock.instant();
        SandboxAuditRecord audit = new SandboxAuditRecord(
                sandboxId, request.tenantId(), request.userId(), request.agentId(), request.executionId(),
                request.traceId(), MODE, request.language(), digest, request.code().length(),
                durationMillis, request.memoryLimitMb(), request.cpuLimit(), request.timeoutMillis(),
                exitCode, status, status == SandboxStatus.TIMEOUT, status == SandboxStatus.RESOURCE_EXCEEDED,
                violations, safeStdout.getBytes(StandardCharsets.UTF_8).length,
                safeStderr.getBytes(StandardCharsets.UTF_8).length, startedAt, finishedAt);
        return new SandboxResult(sandboxId, status, safeStdout, safeStderr, exitCode, durationMillis, digest, audit);
    }

    private static void deleteRecursively(Path dir) {
        if (dir == null) {
            return;
        }
        // 子进程被强制终止后，Windows 下重定向文件句柄释放存在短暂延迟，需重试清理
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
