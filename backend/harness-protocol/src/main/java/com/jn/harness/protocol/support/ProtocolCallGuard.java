package com.jn.harness.protocol.support;

import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.error.HarnessException;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 协议调用守护：为 MCP/A2A/AG-UI 适配层统一施加可配置超时。
 * 被调用的动作在独立守护线程中执行，超时后取消并抛出 TIMEOUT；
 * 业务 {@link HarnessException} 原样透传，其余异常包装为协议错误，实现协议错误隔离。
 */
public class ProtocolCallGuard implements AutoCloseable {

    private static final int MAX_THREADS = 32;

    private final ExecutorService executor;
    private final String name;

    public ProtocolCallGuard() {
        this("protocol-guard");
    }

    public ProtocolCallGuard(String name) {
        this.name = name == null || name.isBlank() ? "protocol-guard" : name;
        AtomicInteger counter = new AtomicInteger();
        ThreadFactory factory = runnable -> {
            Thread thread = new Thread(runnable, this.name + "-" + counter.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        };
        this.executor = new ThreadPoolExecutor(0, MAX_THREADS, 60, TimeUnit.SECONDS,
                new SynchronousQueue<>(), factory, new ThreadPoolExecutor.CallerRunsPolicy());
    }

    public <T> T call(String protocol, String operation, Duration timeout, Callable<T> action) {
        if (action == null) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "协议调用动作不能为空");
        }
        long timeoutMillis = timeout == null || timeout.isZero() || timeout.isNegative()
                ? ProtocolTimeoutConfig.DEFAULT_MCP_TIMEOUT.toMillis() : timeout.toMillis();
        String safeProtocol = protocol == null || protocol.isBlank() ? "UNKNOWN" : protocol;
        String safeOperation = operation == null || operation.isBlank() ? "unknown" : operation;
        Future<T> future = executor.submit(action);
        try {
            return future.get(timeoutMillis, TimeUnit.MILLISECONDS);
        } catch (TimeoutException ex) {
            future.cancel(true);
            Map<String, Object> details = new LinkedHashMap<>();
            details.put("protocol", safeProtocol);
            details.put("operation", safeOperation);
            details.put("timeoutMillis", timeoutMillis);
            throw new HarnessException(ErrorCode.TIMEOUT,
                    safeProtocol + " 协议调用超时(" + timeoutMillis + "ms): " + safeOperation, details);
        } catch (InterruptedException ex) {
            future.cancel(true);
            Thread.currentThread().interrupt();
            Map<String, Object> details = new LinkedHashMap<>();
            details.put("protocol", safeProtocol);
            details.put("operation", safeOperation);
            throw new HarnessException(ErrorCode.INTERNAL_ERROR,
                    safeProtocol + " 协议调用被中断: " + safeOperation, details);
        } catch (ExecutionException ex) {
            Throwable cause = ex.getCause() == null ? ex : ex.getCause();
            if (cause instanceof HarnessException harnessException) {
                throw harnessException;
            }
            Map<String, Object> details = new LinkedHashMap<>();
            details.put("protocol", safeProtocol);
            details.put("operation", safeOperation);
            details.put("cause", cause.getClass().getSimpleName());
            if (cause.getMessage() != null) {
                details.put("causeMessage", cause.getMessage());
            }
            throw new HarnessException(ErrorCode.PROTOCOL_ERROR,
                    safeProtocol + " 协议调用失败: " + safeOperation + " - "
                            + (cause.getMessage() == null ? cause.getClass().getSimpleName() : cause.getMessage()),
                    details);
        }
    }

    @Override
    public void close() {
        executor.shutdownNow();
    }
}
