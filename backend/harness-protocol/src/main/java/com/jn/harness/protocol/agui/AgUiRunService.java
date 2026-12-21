package com.jn.harness.protocol.agui;

import com.jn.harness.agent.execution.AgentRuntimeService;
import com.jn.harness.agent.loop.AgentRequest;
import com.jn.harness.agent.loop.AgentResult;
import com.jn.harness.agent.loop.CancelSignal;
import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.error.HarnessException;
import com.jn.harness.common.trace.TraceContext;

import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * AG-UI 运行服务：工作台发起异步 Agent 执行，预挂载事件频道与取消信号后由后台线程驱动，
 * 审核命令经 {@link AgUiBridge} 作用于同一执行，进度与结果通过桥的事件频道推送。
 */
public class AgUiRunService implements AutoCloseable {

    private final AgentRuntimeService runtime;
    private final AgUiBridge bridge;
    private final ExecutorService executor;
    private final boolean ownsExecutor;

    public AgUiRunService(AgentRuntimeService runtime, AgUiBridge bridge) {
        this(runtime, bridge, defaultExecutor(), true);
    }

    public AgUiRunService(AgentRuntimeService runtime, AgUiBridge bridge, ExecutorService executor) {
        this(runtime, bridge, executor, false);
    }

    private AgUiRunService(AgentRuntimeService runtime, AgUiBridge bridge, ExecutorService executor,
                           boolean ownsExecutor) {
        if (runtime == null || bridge == null) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "AG-UI 运行服务缺少 Agent 运行时或事件桥");
        }
        this.runtime = runtime;
        this.bridge = bridge;
        this.executor = executor == null ? defaultExecutor() : executor;
        this.ownsExecutor = ownsExecutor;
    }

    public AgUiBridge bridge() {
        return bridge;
    }

    /** 异步启动一次 AG-UI 执行：返回执行标识与完成句柄，进度由桥事件频道推送。 */
    public AgUiRunHandle startAsync(AgUiRunRequest request) {
        if (request == null) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "AG-UI 运行请求不能为空");
        }
        String executionId = request.executionId() == null || request.executionId().isBlank()
                ? "exec-" + UUID.randomUUID() : request.executionId();
        String traceId = request.traceId() == null || request.traceId().isBlank()
                ? TraceContext.currentOrNew() : request.traceId();
        CancelSignal signal = new CancelSignal();
        AgentRequest.Builder builder = AgentRequest.builder()
                .tenantId(request.tenantId())
                .userId(request.userId())
                .agentId(request.agentId())
                .input(request.input())
                .executionId(executionId)
                .traceId(traceId)
                .role(request.role())
                .permissions(request.permissions())
                .allowedTools(request.allowedTools())
                .cancelSignal(signal);
        if (request.sessionId() != null && !request.sessionId().isBlank()) {
            builder.sessionId(request.sessionId());
        }
        if (request.maxIterations() != null) {
            builder.maxIterations(request.maxIterations());
        }
        if (request.tokenBudget() != null) {
            builder.tokenBudget(request.tokenBudget());
        }
        if (request.timeout() != null) {
            builder.timeout(request.timeout());
        }
        AgentRequest agentRequest = builder.build();

        bridge.prepare(executionId);
        bridge.registerCancelSignal(executionId, signal);
        CompletableFuture<AgentResult> future = CompletableFuture.supplyAsync(() -> {
            try {
                return runtime.execute(agentRequest);
            } finally {
                bridge.unregisterCancelSignal(executionId, signal);
            }
        }, executor);
        return new AgUiRunHandle(executionId, agentRequest.agentId(), agentRequest.sessionId(),
                agentRequest.tenantId(), future);
    }

    @Override
    public void close() {
        if (ownsExecutor) {
            executor.shutdownNow();
        }
    }

    private static ExecutorService defaultExecutor() {
        AtomicInteger counter = new AtomicInteger();
        ThreadFactory factory = runnable -> {
            Thread thread = new Thread(runnable, "agui-run-" + counter.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        };
        return Executors.newCachedThreadPool(factory);
    }
}
