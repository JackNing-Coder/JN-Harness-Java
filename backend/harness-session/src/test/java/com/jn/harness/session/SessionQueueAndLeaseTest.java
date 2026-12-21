package com.jn.harness.session;

import com.jn.harness.infra.local.LocalAtomicStore;
import com.jn.harness.infra.local.LocalQueueStore;
import com.jn.harness.session.model.CommandExecutionResult;
import com.jn.harness.session.model.CommandStatus;
import com.jn.harness.session.model.ExecutionStatus;
import com.jn.harness.session.model.QueuedCommand;
import com.jn.harness.session.model.SessionCommand;
import com.jn.harness.session.model.SessionCommandRequest;
import com.jn.harness.session.model.SessionSchedulerOptions;
import com.jn.harness.session.queue.SessionCommandQueue;
import com.jn.harness.session.service.SessionCommandHandler;
import com.jn.harness.session.service.SessionHistoryService;
import com.jn.harness.session.service.SessionRegistry;
import com.jn.harness.session.service.SessionScheduler;
import com.jn.harness.session.state.LocalSessionStateStore;
import com.jn.harness.session.support.MutableClock;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 8.2 验证：RUNNING 期间 FIFO 队列顺序执行、持久化与重启恢复、租约防重复消费。 */
class SessionQueueAndLeaseTest {

    @Test
    void runningSessionExecutesCommandsInFifoOrder() throws Exception {
        LocalQueueStore queueStore = new LocalQueueStore();
        LocalAtomicStore atomicStore = new LocalAtomicStore();
        SessionSchedulerOptions options = SessionSchedulerOptions.builder()
                .heartbeatInterval(Duration.ofSeconds(1))
                .heartbeatTimeout(Duration.ofSeconds(5))
                .build();
        SessionRegistry registry = new SessionRegistry(new LocalSessionStateStore(), options.idleTtl(), Clock.systemUTC());
        SessionCommandQueue queue = new SessionCommandQueue(queueStore, atomicStore, options.leaseTtl());

        List<String> executionOrder = new CopyOnWriteArrayList<>();
        CountDownLatch firstStarted = new CountDownLatch(1);
        CountDownLatch releaseFirst = new CountDownLatch(1);
        SessionCommandHandler handler = (command, history) -> {
            executionOrder.add(command.input());
            if ("A".equals(command.input())) {
                firstStarted.countDown();
                try {
                    assertTrue(releaseFirst.await(5, TimeUnit.SECONDS));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            return "reply:" + command.input();
        };

        try (SessionScheduler scheduler = new SessionScheduler(registry, queue,
                new SessionHistoryService(), handler, options, Clock.systemUTC())) {
            CompletableFuture<CommandExecutionResult> fa = scheduler.submit(SessionCommandRequest.builder()
                    .tenantId("tenant-a").sessionId("s-1").commandId("cmd-A").input("A").build());
            assertTrue(firstStarted.await(5, TimeUnit.SECONDS), "首条命令应开始执行");
            // A 处于 RUNNING 期间提交 B、C，入队顺序 A/B/C
            assertEquals(ExecutionStatus.RUNNING, registry.findExecution("cmd-A").orElseThrow().status());
            CompletableFuture<CommandExecutionResult> fb = scheduler.submit(SessionCommandRequest.builder()
                    .tenantId("tenant-a").sessionId("s-1").commandId("cmd-B").input("B").build());
            CompletableFuture<CommandExecutionResult> fc = scheduler.submit(SessionCommandRequest.builder()
                    .tenantId("tenant-a").sessionId("s-1").commandId("cmd-C").input("C").build());
            assertEquals(List.of("A", "B", "C"), queue.list("s-1").stream()
                    .map(item -> item.command().input()).toList(), "RUNNING 期间新命令按入队顺序排队");

            releaseFirst.countDown();
            CommandExecutionResult ra = fa.get(5, TimeUnit.SECONDS);
            CommandExecutionResult rb = fb.get(5, TimeUnit.SECONDS);
            CommandExecutionResult rc = fc.get(5, TimeUnit.SECONDS);
            assertEquals(CommandStatus.COMPLETED, ra.status());
            assertEquals(CommandStatus.COMPLETED, rb.status());
            assertEquals(CommandStatus.COMPLETED, rc.status());
            assertEquals("reply:A", ra.output());
            assertEquals("reply:B", rb.output());
            assertEquals("reply:C", rc.output());
            assertEquals(List.of("A", "B", "C"), executionOrder, "会话内命令必须按 A/B/C 顺序执行");
            assertTrue(scheduler.awaitIdle("s-1", Duration.ofSeconds(5)));
            assertTrue(queue.list("s-1").isEmpty(), "执行完成后队列应清空");
        }
    }

    @Test
    void restartRecoversQueueInOrderWithoutRepeatingCompletedCommands(@TempDir Path tempDir) throws Exception {
        Path queueDir = tempDir.resolve("queues");
        MutableClock clock = new MutableClock(Instant.parse("2026-01-01T00:00:00Z"));

        // 第一段运行：会话已激活、A/B/C 已入队、A 已完成（模拟崩溃前完成但未出队）
        LocalSessionStateStore store1 = new LocalSessionStateStore(tempDir);
        SessionRegistry registry1 = new SessionRegistry(store1, Duration.ofMinutes(30), clock);
        SessionCommandQueue queue1 = new SessionCommandQueue(new LocalQueueStore(queueDir),
                new LocalAtomicStore(), Duration.ofSeconds(30));
        SessionCommand cmdA = new SessionCommand("cmd-A", "s-restart", "tenant-a", "user-1", "report-gen",
                "A", "trace-a", clock.instant(), 1);
        SessionCommand cmdB = new SessionCommand("cmd-B", "s-restart", "tenant-a", "user-1", "report-gen",
                "B", "trace-b", clock.instant(), 1);
        SessionCommand cmdC = new SessionCommand("cmd-C", "s-restart", "tenant-a", "user-1", "report-gen",
                "C", "trace-c", clock.instant(), 1);
        registry1.activate(cmdA);
        queue1.enqueue(cmdA);
        queue1.enqueue(cmdB);
        queue1.enqueue(cmdC);
        registry1.markCommandCompleted("cmd-A");

        // 第二段运行：基于同一持久化目录重建存储与调度器
        LocalSessionStateStore store2 = new LocalSessionStateStore(tempDir);
        SessionRegistry registry2 = new SessionRegistry(store2, Duration.ofMinutes(30), clock);
        SessionCommandQueue queue2 = new SessionCommandQueue(new LocalQueueStore(queueDir),
                new LocalAtomicStore(), Duration.ofSeconds(30));
        List<String> executed = Collections.synchronizedList(new ArrayList<>());
        SessionCommandHandler handler = (command, history) -> {
            executed.add(command.input());
            return "reply:" + command.input();
        };
        SessionSchedulerOptions options = SessionSchedulerOptions.builder()
                .heartbeatInterval(Duration.ofMillis(50))
                .build();
        try (SessionScheduler scheduler2 = new SessionScheduler(registry2, queue2,
                new SessionHistoryService(), handler, options, clock)) {
            assertEquals(3, queue2.list("s-restart").size(), "持久化队列应恢复全部条目与原顺序");
            scheduler2.recover();
            assertTrue(scheduler2.awaitAllIdle(Duration.ofSeconds(5)), "重启恢复应完成全部未完成命令");
            assertEquals(List.of("B", "C"), executed, "已完成命令 A 不重复执行，B/C 按原序执行");
            assertTrue(queue2.list("s-restart").isEmpty(), "恢复完成后队列应清空");
            assertTrue(registry2.isCommandCompleted("cmd-B"));
            assertTrue(registry2.isCommandCompleted("cmd-C"));
            assertEquals(ExecutionStatus.IDLE, registry2.findExecution("cmd-B").orElseThrow().status());
        }
    }

    @Test
    void leasePreventsDuplicateConsumption() {
        SessionCommandQueue queue = new SessionCommandQueue(new LocalQueueStore(),
                new LocalAtomicStore(), Duration.ofSeconds(30));
        String sessionId = "s-lease";
        SessionCommand command = new SessionCommand("cmd-1", sessionId, "tenant-a", "user-1", "report-gen",
                "分析目标", "trace-1", Instant.parse("2026-01-01T00:00:00Z"), 1);
        QueuedCommand queued = queue.enqueue(command);
        assertTrue(queued.seq() > 0);

        // 负载往返完整
        QueuedCommand head = queue.head(sessionId).orElseThrow();
        assertEquals("cmd-1", head.command().commandId());
        assertEquals("分析目标", head.command().input());
        assertEquals("trace-1", head.command().traceId());
        assertEquals(command.enqueuedAt(), head.command().enqueuedAt());

        // 租约：同一时刻仅一个消费者可持有
        assertTrue(queue.acquireLease(sessionId, "consumer-1"));
        assertFalse(queue.acquireLease(sessionId, "consumer-2"), "租约已被占用时第二个消费者不得获取");
        assertEquals("consumer-1", queue.leaseOwner(sessionId).orElse(""));
        assertTrue(queue.renewLease(sessionId, "consumer-1"));
        assertFalse(queue.renewLease(sessionId, "consumer-2"), "非持有者不得续约");
        assertFalse(queue.releaseLease(sessionId, "consumer-2"), "非持有者不得释放");
        assertTrue(queue.releaseLease(sessionId, "consumer-1"));
        assertTrue(queue.acquireLease(sessionId, "consumer-2"), "原租约释放后其他消费者可接管");
        assertFalse(queue.acquireLease(sessionId, "consumer-1"));
    }

    @Test
    void completedCommandResidueIsSkippedAndRemovedOnRecovery(@TempDir Path tempDir) throws Exception {
        MutableClock clock = new MutableClock(Instant.parse("2026-01-01T00:00:00Z"));
        LocalSessionStateStore store = new LocalSessionStateStore(tempDir);
        SessionRegistry registry = new SessionRegistry(store, Duration.ofMinutes(30), clock);
        SessionCommandQueue queue = new SessionCommandQueue(new LocalQueueStore(tempDir.resolve("q")),
                new LocalAtomicStore(), Duration.ofSeconds(30));
        SessionCommand command = new SessionCommand("cmd-done", "s-done", "tenant-a", "user-1", "report-gen",
                "已完成指令", null, clock.instant(), 1);
        registry.activate(command);
        queue.enqueue(command);
        registry.markCommandCompleted("cmd-done");

        AtomicInteger invocations = new AtomicInteger();
        SessionCommandHandler handler = (cmd, history) -> {
            invocations.incrementAndGet();
            return "should-not-run";
        };
        SessionSchedulerOptions options = SessionSchedulerOptions.builder().heartbeatInterval(Duration.ofMillis(50)).build();
        try (SessionScheduler scheduler = new SessionScheduler(registry, queue, new SessionHistoryService(),
                handler, options, clock)) {
            // 直接对残留已完成队列项执行 drain 入口：recover 不会为无未完成命令的会话调度，这里显式提交同会话新命令触发消费
            SessionCommand next = new SessionCommand("cmd-new", "s-done", "tenant-a", "user-1", "report-gen",
                    "新指令", null, clock.instant(), 1);
            queue.enqueue(next);
            scheduler.recover();
            assertTrue(scheduler.awaitAllIdle(Duration.ofSeconds(5)));
            assertEquals(1, invocations.get(), "残留已完成命令 cmd-done 不重复执行，仅执行新指令");
            assertTrue(queue.list("s-done").isEmpty());
        }
    }
}
