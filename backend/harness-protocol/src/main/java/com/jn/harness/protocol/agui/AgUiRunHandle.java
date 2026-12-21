package com.jn.harness.protocol.agui;

import com.jn.harness.agent.loop.AgentResult;
import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.error.HarnessException;

import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** AG-UI 异步运行句柄：提供执行标识与完成结果等待能力。 */
public record AgUiRunHandle(
        String executionId,
        String agentId,
        String sessionId,
        String tenantId,
        CompletableFuture<AgentResult> future) {

    public AgentResult await() {
        try {
            return future.get();
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new HarnessException(ErrorCode.CANCELLED, "等待 AG-UI 执行结果被中断");
        } catch (ExecutionException ex) {
            throw unwrap(ex.getCause());
        }
    }

    public AgentResult await(Duration timeout) {
        try {
            return future.get(timeout == null ? 5 : timeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new HarnessException(ErrorCode.CANCELLED, "等待 AG-UI 执行结果被中断");
        } catch (TimeoutException ex) {
            throw new HarnessException(ErrorCode.TIMEOUT, "等待 AG-UI 执行结果超时",
                    java.util.Map.of("executionId", executionId == null ? "unknown" : executionId));
        } catch (ExecutionException ex) {
            throw unwrap(ex.getCause());
        }
    }

    private static RuntimeException unwrap(Throwable cause) {
        if (cause instanceof HarnessException harness) {
            return harness;
        }
        if (cause instanceof RuntimeException runtime) {
            return runtime;
        }
        return new HarnessException(ErrorCode.INTERNAL_ERROR,
                cause == null ? "AG-UI 执行失败" : String.valueOf(cause.getMessage()));
    }
}
