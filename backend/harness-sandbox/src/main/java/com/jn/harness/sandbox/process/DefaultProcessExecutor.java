package com.jn.harness.sandbox.process;

import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.error.HarnessException;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * 默认子进程执行器：标准输入输出重定向到工作目录临时文件避免管道阻塞，
 * 超时强制销毁子进程，输出按上限截断读取。
 */
public class DefaultProcessExecutor implements ProcessExecutor {

    private static final int MAX_OUTPUT_CHARS = 64_000;

    @Override
    public ProcessOutcome execute(List<String> command, Path workingDir, String stdin,
                                  Map<String, String> environment, Duration timeout) {
        if (command == null || command.isEmpty()) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "子进程命令不能为空",
                    Map.<String, Object>of("field", "command"));
        }
        if (workingDir == null) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "子进程缺少工作目录",
                    Map.<String, Object>of("field", "workingDir"));
        }
        long startNanos = System.nanoTime();
        Path outFile = null;
        Path errFile = null;
        Path inFile = null;
        try {
            Files.createDirectories(workingDir);
            outFile = Files.createTempFile(workingDir, "proc-out-", ".log");
            errFile = Files.createTempFile(workingDir, "proc-err-", ".log");
            inFile = Files.createTempFile(workingDir, "proc-in-", ".log");
            Files.writeString(inFile, stdin == null ? "" : stdin, StandardCharsets.UTF_8);

            ProcessBuilder builder = new ProcessBuilder(command);
            builder.directory(workingDir.toFile());
            builder.redirectInput(inFile.toFile());
            builder.redirectOutput(outFile.toFile());
            builder.redirectError(errFile.toFile());
            if (environment != null) {
                builder.environment().clear();
                builder.environment().putAll(environment);
            }
            Process process = builder.start();
            boolean finished;
            try {
                if (timeout == null || timeout.isZero() || timeout.isNegative()) {
                    process.waitFor();
                    finished = true;
                } else {
                    finished = process.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS);
                }
            } catch (InterruptedException e) {
                process.destroyForcibly();
                Thread.currentThread().interrupt();
                throw new HarnessException(ErrorCode.INTERNAL_ERROR, "子进程执行被中断",
                        Map.<String, Object>of("field", "process"));
            }
            boolean timedOut = false;
            int exitCode;
            if (!finished) {
                timedOut = true;
                process.destroyForcibly();
                try {
                    process.waitFor(2, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                exitCode = -1;
            } else {
                exitCode = process.exitValue();
            }
            String stdout = readLimited(outFile);
            String stderr = readLimited(errFile);
            long durationMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
            return new ProcessOutcome(exitCode, stdout, stderr, timedOut, durationMillis);
        } catch (IOException e) {
            throw new HarnessException(ErrorCode.INTERNAL_ERROR, "子进程执行失败: " + e.getMessage(),
                    Map.<String, Object>of("field", "process"));
        } finally {
            deleteQuietly(inFile);
            deleteQuietly(outFile);
            deleteQuietly(errFile);
        }
    }

    private static String readLimited(Path file) throws IOException {
        if (file == null || !Files.exists(file)) {
            return "";
        }
        IOException last = null;
        for (int attempt = 0; attempt < 3; attempt++) {
            try {
                String content = Files.readString(file, StandardCharsets.UTF_8);
                return content.length() > MAX_OUTPUT_CHARS ? content.substring(0, MAX_OUTPUT_CHARS) : content;
            } catch (IOException e) {
                last = e;
                try {
                    Thread.sleep(50L);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }
        if (last != null) {
            throw last;
        }
        return "";
    }

    private static void deleteQuietly(Path path) {
        if (path == null) {
            return;
        }
        try {
            Files.deleteIfExists(path);
        } catch (IOException ignored) {
            // 临时文件清理失败不覆盖主流程结果
        }
    }
}
