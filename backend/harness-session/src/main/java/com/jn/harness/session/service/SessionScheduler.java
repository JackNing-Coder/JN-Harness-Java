package com.jn.harness.session.service;

import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.error.HarnessException;
import com.jn.harness.observability.metrics.MetricsService;
import com.jn.harness.session.model.CommandExecutionResult;
import com.jn.harness.session.model.CommandStatus;
import com.jn.harness.session.model.ExecutionState;
import com.jn.harness.session.model.ExecutionStatus;
import com.jn.harness.session.model.PreparedSessionHistory;
import com.jn.harness.session.model.QueuedCommand;
import com.jn.harness.session.model.RecoveryEvent;
import com.jn.harness.session.model.SessionCommand;
import com.jn.harness.session.model.SessionCommandRequest;
import com.jn.harness.session.model.SessionSchedulerOptions;
import com.jn.harness.session.model.SessionState;
import com.jn.harness.session.model.SessionStatus;
import com.jn.harness.session.queue.SessionCommandQueue;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 会话调度器：
 * 1) 命令 FIFO 入队，单会话由租约保证同一时刻仅一个消费者，RUNNING 期间命令顺序执行；
 * 2) 执行期间定时上报心跳与续约，心跳超时由 detectStaleExecutions 强制结束并记录恢复事件，
 * 未完成命令保持原序留在队列等待重新调度（已完成命令不重复）；
 * 3) 多租户多会话并发调度，受全局并发会话数与租户并发配额约束，超限明确拒绝（OVERLOADED）。
 */
public class SessionScheduler implements AutoCloseable {

    private final SessionRegistry registry;
    private final SessionCommandQueue queue;
    private final SessionHistoryService historyService;
    private final SessionCommandHandler handler;
    private final SessionSchedulerOptions options;
    private final Clock clock;
    private final MetricsService metrics;
    private final ExecutorService workers;
    private final ScheduledExecutorService heartbeatTicker;
    private final boolean ownsWorkers;
    private final boolean ownsTicker;

    private final Object admissionLock = new Object();
    /** 正在调度或执行中的会话（受 admissionLock 保护）。 */
    private final java.util.Set<String> scheduledSessions = ConcurrentHashMap.newKeySet();
    private final Map<String, CompletableFuture<CommandExecutionResult>> pendingResults = new ConcurrentHashMap<>();

    public SessionScheduler(SessionRegistry registry, SessionCommandQueue queue,
                            SessionHistoryService historyService, SessionCommandHandler handler,
                            SessionSchedulerOptions options, Clock clock) {
        this(registry, queue, historyService, handler, options, clock, null, null, null);
    }

    public SessionScheduler(SessionRegistry registry, SessionCommandQueue queue,
                            SessionHistoryService historyService, SessionCommandHandler handler,
                            SessionSchedulerOptions options, Clock clock, MetricsService metrics) {
        this(registry, queue, historyService, handler, options, clock, null, null, metrics);
    }

    public SessionScheduler(SessionRegistry registry, SessionCommandQueue queue,
                            SessionHistoryService historyService, SessionCommandHandler handler,
                            SessionSchedulerOptions options, Clock clock,
                            ExecutorService workers, ScheduledExecutorService heartbeatTicker) {
        this(registry, queue, historyService, handler, options, clock, workers, heartbeatTicker, null);
    }

    public SessionScheduler(SessionRegistry registry, SessionCommandQueue queue,
                            SessionHistoryService historyService, SessionCommandHandler handler,
                            SessionSchedulerOptions options, Clock clock,
                            ExecutorService workers, ScheduledExecutorService heartbeatTicker,
                            MetricsService metrics) {
        if (registry == null || queue == null || historyService == null || handler == null || options == null) {
            throw new IllegalArgumentException("会话调度器缺少依赖");
        }
        this.registry = registry;
        this.queue = queue;
        this.historyService = historyService;
        this.handler = handler;
        this.options = options;
        this.clock = clock == null ? Clock.systemUTC() : clock;
        this.metrics = metrics;
        this.ownsWorkers = workers == null;
        this.ownsTicker = heartbeatTicker == null;
        this.workers = workers == null ? Executors.newCachedThreadPool(daemonFactory("harness-session-worker-")) : workers;
        this.heartbeatTicker = heartbeatTicker == null
                ? Executors.newSingleThreadScheduledExecutor(daemonFactory("harness-session-heartbeat-"))
                : heartbeatTicker;
    }

    // ------------------------------------------------------------------ 提交与准入

    /**
     * 提交会话命令：完成会话校验、队列容量与并发配额准入后入队，返回异步执行结果。
     * 过载时明确抛出 OVERLOADED（reason: queue_full / max_concurrent_sessions / tenant_quota）。
     */
    public CompletableFuture<CommandExecutionResult> submit(SessionCommandRequest request) {
        if (request == null) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "会话命令请求不能为空",
                    Map.<String, Object>of("field", "request"));
        }
        String commandId = request.commandId() == null || request.commandId().isBlank()
                ? "cmd-" + UUID.randomUUID() : request.commandId();
        Instant now = clock.instant();
        SessionCommand command = new SessionCommand(commandId, request.sessionId(), request.tenantId(),
                request.userId(), request.agentId(), request.input(), request.traceId(), now, 1);

        synchronized (admissionLock) {
            registry.ensureAccepting(command.sessionId(), command.tenantId());
            if (queue.size(command.sessionId()) >= options.maxQueuedCommandsPerSession()) {
                throw new HarnessException(ErrorCode.OVERLOADED, "会话命令队列已满，拒绝新命令",
                        Map.<String, Object>of("reason", "queue_full", "sessionId", command.sessionId(),
                                "limit", options.maxQueuedCommandsPerSession()));
            }
            boolean alreadyScheduled = scheduledSessions.contains(command.sessionId());
            if (!alreadyScheduled) {
                if (scheduledSessions.size() >= options.maxConcurrentSessions()) {
                    throw new HarnessException(ErrorCode.OVERLOADED, "系统并发会话已达上限，拒绝新命令",
                            Map.<String, Object>of("reason", "max_concurrent_sessions",
                                    "limit", options.maxConcurrentSessions()));
                }
                if (countTenantSessions(command.tenantId()) >= options.maxRunningPerTenant()) {
                    throw new HarnessException(ErrorCode.OVERLOADED, "租户并发会话已达配额上限，拒绝新命令",
                            Map.<String, Object>of("reason", "tenant_quota", "tenantId", command.tenantId(),
                                    "limit", options.maxRunningPerTenant()));
                }
            }
            registry.activate(command);
            queue.enqueue(command);
            recordQueue(command.tenantId(), command.sessionId(), 0L);
            CompletableFuture<CommandExecutionResult> future = new CompletableFuture<>();
            pendingResults.put(commandId, future);
            if (!alreadyScheduled) {
                scheduledSessions.add(command.sessionId());
                workers.submit(() -> drain(command.sessionId()));
            }
            return future;
        }
    }

    private int countTenantSessions(String tenantId) {
        int count = 0;
        for (String sessionId : scheduledSessions) {
            Optional<SessionState> state = registry.findSession(sessionId);
            if (state.isPresent() && tenantId.equals(state.get().tenantId())) {
                count++;
            }
        }
        return count;
    }

    // ------------------------------------------------------------------ 工作线程

    private void drain(String sessionId) {
        String owner = "worker-" + UUID.randomUUID();
        if (!queue.acquireLease(sessionId, owner)) {
            synchronized (admissionLock) {
                scheduledSessions.remove(sessionId);
            }
            return;
        }
        ScheduledFuture<?> leaseRenew = heartbeatTicker.scheduleAtFixedRate(() -> {
            try {
                queue.renewLease(sessionId, owner);
            } catch (Exception ignored) {
                // 续约失败不中断主流程，租约过期后由其他消费者接管
            }
        }, options.heartbeatInterval().toMillis(), options.heartbeatInterval().toMillis(), TimeUnit.MILLISECONDS);

        try {
            while (true) {
                Optional<QueuedCommand> head = queue.head(sessionId);
                if (head.isEmpty()) {
                    synchronized (admissionLock) {
                        if (queue.head(sessionId).isEmpty()) {
                            scheduledSessions.remove(sessionId);
                            return;
                        }
                    }
                    continue;
                }
                executeHead(sessionId, head.get());
            }
        } finally {
            leaseRenew.cancel(false);
            queue.releaseLease(sessionId, owner);
            synchronized (admissionLock) {
                if (queue.head(sessionId).isEmpty()) {
                    scheduledSessions.remove(sessionId);
                }
            }
        }
    }

    private void executeHead(String sessionId, QueuedCommand head) {
        SessionCommand command = head.command();
        if (registry.isCommandCompleted(command.commandId())) {
            // 已完成命令不重复执行：崩溃恢复后仅清理残留队列项
            queue.remove(sessionId, head.seq());
            return;
        }
        CommandExecutionResult result;
        ScheduledFuture<?> heartbeatTask = null;
        ExecutionState execution;
        try {
            execution = registry.prepareExecution(command);
            execution = registry.transitionExecution(command.commandId(), ExecutionStatus.RUNNING);
        } catch (HarnessException e) {
            // 会话内已存在其他 RUNNING 等生命周期冲突：命令标记失败并出队，避免阻塞后续命令
            result = new CommandExecutionResult(command.commandId(), sessionId, command.tenantId(),
                    CommandStatus.FAILED, null, e.errorCode().name(), e.getMessage(), 1,
                    clock.instant(), clock.instant());
            queue.remove(sessionId, head.seq());
            completePending(command.commandId(), result);
            return;
        }

        Instant startedAt = execution.startedAt() == null ? clock.instant() : execution.startedAt();
        long waitMs = command.enqueuedAt() == null ? 0L
                : Duration.between(command.enqueuedAt(), clock.instant()).toMillis();
        recordQueue(command.tenantId(), sessionId, waitMs);
        heartbeatTask = heartbeatTicker.scheduleAtFixedRate(() -> {
            try {
                registry.heartbeat(command.commandId());
            } catch (Exception ignored) {
                // 执行已结束或已被强制结束时忽略心跳异常
            }
        }, options.heartbeatInterval().toMillis(), options.heartbeatInterval().toMillis(), TimeUnit.MILLISECONDS);

        try {
            registry.touchSession(sessionId);
            PreparedSessionHistory history = historyService.prepareForCommand(sessionId, command.input());
            String output = handler.execute(command, history);
            historyService.recordAssistantMessage(sessionId, output == null ? "" : output);
            registry.markCommandCompleted(command.commandId());
            result = new CommandExecutionResult(command.commandId(), sessionId, command.tenantId(),
                    CommandStatus.COMPLETED, output, null, null, execution.attempts(),
                    startedAt, clock.instant());
        } catch (HarnessException e) {
            result = new CommandExecutionResult(command.commandId(), sessionId, command.tenantId(),
                    CommandStatus.FAILED, null, e.errorCode().name(), e.getMessage(), execution.attempts(),
                    startedAt, clock.instant());
        } catch (Exception e) {
            result = new CommandExecutionResult(command.commandId(), sessionId, command.tenantId(),
                    CommandStatus.FAILED, null, ErrorCode.INTERNAL_ERROR.name(), e.getMessage(),
                    execution.attempts(), startedAt, clock.instant());
        } finally {
            if (heartbeatTask != null) {
                heartbeatTask.cancel(false);
            }
            try {
                registry.transitionExecution(command.commandId(), ExecutionStatus.IDLE);
            } catch (HarnessException ignored) {
                // 已被 forceEnd 置为 IDLE 等情况下忽略状态冲突
            }
        }
        queue.remove(sessionId, head.seq());
        registry.touchSession(sessionId);
        completePending(command.commandId(), result);
    }

    private void completePending(String commandId, CommandExecutionResult result) {
        CompletableFuture<CommandExecutionResult> future = pendingResults.remove(commandId);
        if (future != null) {
            future.complete(result);
        }
    }

    private void recordQueue(String tenantId, String sessionId, long waitMs) {
        if (metrics == null || tenantId == null || tenantId.isBlank()) {
            return;
        }
        metrics.recordQueue(tenantId, queue.size(sessionId), Math.max(0L, waitMs));
    }

    // ------------------------------------------------------------------ 心跳恢复与重启恢复

    /**
     * 检测心跳超时的 RUNNING 执行：执行 forceEnd 强制结束，并将该会话队列中未完成命令
     * 按原序保留（重入队语义），已完成命令清理出队，同时记录恢复事件。
     */
    public List<RecoveryEvent> detectStaleExecutions() {
        List<ExecutionState> stale = registry.staleRunningExecutions(options.heartbeatTimeout());
        List<RecoveryEvent> events = new ArrayList<>();
        for (ExecutionState execution : stale) {
            String sessionId = execution.sessionId();
            List<QueuedCommand> items = queue.list(sessionId);
            List<String> requeued = new ArrayList<>();
            for (QueuedCommand item : items) {
                if (!registry.isCommandCompleted(item.command().commandId())) {
                    requeued.add(item.command().commandId());
                }
            }
            try {
                registry.forceEnd(execution.executionId(), "心跳丢失强制结束");
            } catch (HarnessException e) {
                continue;
            }
            if (metrics != null && execution.tenantId() != null && !execution.tenantId().isBlank()) {
                metrics.recordHeartbeat(execution.tenantId(), true, true);
            }
            // 清理已完成命令的残留队列项，未完成命令保持原序留在队列等待重试
            for (QueuedCommand item : items) {
                if (registry.isCommandCompleted(item.command().commandId())) {
                    queue.remove(sessionId, item.seq());
                }
            }
            RecoveryEvent event = new RecoveryEvent(sessionId, execution.executionId(),
                    RecoveryEvent.TYPE_HEARTBEAT_LOST_FORCE_END, "心跳超时，强制结束并保留未完成命令按原序重入队",
                    requeued, clock.instant());
            registry.recordRecoveryEvent(event);
            events.add(event);
        }
        return events;
    }

    /**
     * 恢复：过期空闲会话、处理心跳丢失执行、对 ACTIVE 且有残留未完成命令的会话
     * （重启恢复场景）在并发配额内重新调度，已完成命令不重复执行。
     */
    public List<RecoveryEvent> recover() {
        registry.expireIdleSessions();
        List<RecoveryEvent> events = detectStaleExecutions();
        synchronized (admissionLock) {
            for (SessionState session : registry.listSessions()) {
                if (session.status() != SessionStatus.ACTIVE) {
                    continue;
                }
                String sessionId = session.sessionId();
                if (scheduledSessions.contains(sessionId)) {
                    continue;
                }
                boolean hasPending = queue.list(sessionId).stream()
                        .anyMatch(item -> !registry.isCommandCompleted(item.command().commandId()));
                if (!hasPending) {
                    continue;
                }
                if (scheduledSessions.size() >= options.maxConcurrentSessions()) {
                    break;
                }
                if (countTenantSessions(session.tenantId()) >= options.maxRunningPerTenant()) {
                    continue;
                }
                scheduledSessions.add(sessionId);
                workers.submit(() -> drain(sessionId));
            }
        }
        return events;
    }

    // ------------------------------------------------------------------ 等待与关闭

    /** 等待指定会话队列清空且无运行中执行。 */
    public boolean awaitIdle(String sessionId, Duration timeout) {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            if (isSessionIdle(sessionId)) {
                return true;
            }
            sleepQuietly();
        }
        return isSessionIdle(sessionId);
    }

    /** 等待全部会话空闲（队列为空且无调度中的工作线程）。 */
    public boolean awaitAllIdle(Duration timeout) {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            boolean idle = scheduledSessions.isEmpty() && pendingResults.isEmpty()
                    && registry.listExecutions().stream().noneMatch(e -> e.status() == ExecutionStatus.RUNNING);
            if (idle) {
                boolean anyQueued = registry.listSessions().stream().anyMatch(s -> !queue.list(s.sessionId()).isEmpty());
                if (!anyQueued) {
                    return true;
                }
            }
            sleepQuietly();
        }
        return false;
    }

    private boolean isSessionIdle(String sessionId) {
        if (scheduledSessions.contains(sessionId)) {
            return false;
        }
        if (!queue.list(sessionId).isEmpty()) {
            return false;
        }
        return registry.listExecutions().stream().noneMatch(
                e -> sessionId.equals(e.sessionId()) && e.status() == ExecutionStatus.RUNNING);
    }

    private static void sleepQuietly() {
        try {
            Thread.sleep(20L);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @Override
    public void close() {
        if (ownsTicker) {
            heartbeatTicker.shutdownNow();
        }
        if (ownsWorkers) {
            workers.shutdownNow();
        }
    }

    private static ThreadFactory daemonFactory(String prefix) {
        AtomicInteger counter = new AtomicInteger();
        return runnable -> {
            Thread thread = new Thread(runnable, prefix + counter.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        };
    }
}
