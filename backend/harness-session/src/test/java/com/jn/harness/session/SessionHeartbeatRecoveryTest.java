package com.jn.harness.session;

import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.error.HarnessException;
import com.jn.harness.infra.local.LocalAtomicStore;
import com.jn.harness.infra.local.LocalQueueStore;
import com.jn.harness.session.model.ExecutionState;
import com.jn.harness.session.model.ExecutionStatus;
import com.jn.harness.session.model.RecoveryEvent;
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

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 8.3 验证：心跳上报、心跳丢失触发 forceEnd、未完成命令按原序重入队、已完成命令不重复、恢复事件记录。 */
class SessionHeartbeatRecoveryTest {

    private static final Instant T0 = Instant.parse("2026-01-01T00:00:00Z");

    @Test
    void heartbeatTimeoutTriggersForceEndAndKeepsUnfinishedCommandsInOrder() throws Exception {
        MutableClock clock = new MutableClock(T0);
        SessionSchedulerOptions options = SessionSchedulerOptions.builder()
                .heartbeatInterval(Duration.ofMillis(50))
                .heartbeatTimeout(Duration.ofSeconds(15))
                .build();
        LocalSessionStateStore store = new LocalSessionStateStore();
        SessionRegistry registry = new SessionRegistry(store, options.idleTtl(), clock);
        SessionCommandQueue queue = new SessionCommandQueue(new LocalQueueStore(), new LocalAtomicStore(),
                options.leaseTtl());

        // 构造执行现场：会话 ACTIVE，A/B/C 入队，A 处于 RUNNING 且心跳停留在 T0
        SessionCommand cmdA = new SessionCommand("cmd-A", "s-hb", "tenant-a", "user-1", "report-gen",
                "A", "trace-a", T0, 1);
        SessionCommand cmdB = new SessionCommand("cmd-B", "s-hb", "tenant-a", "user-1", "report-gen",
                "B", "trace-b", T0, 1);
        SessionCommand cmdC = new SessionCommand("cmd-C", "s-hb", "tenant-a", "user-1", "report-gen",
                "C", "trace-c", T0, 1);
        registry.activate(cmdA);
        queue.enqueue(cmdA);
        queue.enqueue(cmdB);
        queue.enqueue(cmdC);
        registry.prepareExecution(cmdA);
        registry.transitionExecution("cmd-A", ExecutionStatus.RUNNING);

        List<String> executed = Collections.synchronizedList(new ArrayList<>());
        SessionCommandHandler handler = (command, history) -> {
            executed.add(command.input());
            return "reply:" + command.input();
        };
        try (SessionScheduler scheduler = new SessionScheduler(registry, queue, new SessionHistoryService(),
                handler, options, clock)) {
            // 心跳尚未超时：不触发恢复
            clock.advance(Duration.ofSeconds(10));
            assertEquals(0, scheduler.detectStaleExecutions().size());
            assertEquals(ExecutionStatus.RUNNING, registry.findExecution("cmd-A").orElseThrow().status());

            // 心跳超过阈值：forceEnd 并记录恢复事件，未完成命令按原序保留
            clock.advance(Duration.ofSeconds(10));
            List<RecoveryEvent> events = scheduler.detectStaleExecutions();
            assertEquals(1, events.size());
            RecoveryEvent event = events.get(0);
            assertEquals(RecoveryEvent.TYPE_HEARTBEAT_LOST_FORCE_END, event.type());
            assertEquals("cmd-A", event.executionId());
            assertEquals("s-hb", event.sessionId());
            assertEquals(List.of("cmd-A", "cmd-B", "cmd-C"), event.requeuedCommandIds(),
                    "未完成命令按原序重入队");
            assertEquals(ExecutionStatus.IDLE, registry.findExecution("cmd-A").orElseThrow().status(),
                    "心跳丢失后执行被强制结束为 IDLE");
            assertEquals(List.of("cmd-A", "cmd-B", "cmd-C"), queue.list("s-hb").stream()
                    .map(item -> item.command().commandId()).toList(), "未完成命令保持原队列顺序");
            assertEquals(1, registry.recoveryEventsForSession("s-hb").size(), "恢复事件应持久记录");

            // 重新调度：未完成命令按原序重试执行，A 尝试次数累加为 2
            scheduler.recover();
            assertTrue(scheduler.awaitAllIdle(Duration.ofSeconds(5)));
            assertEquals(List.of("A", "B", "C"), executed);
            ExecutionState retried = registry.findExecution("cmd-A").orElseThrow();
            assertEquals(2, retried.attempts(), "重入队后再次派发应累加尝试次数");
            assertEquals(ExecutionStatus.IDLE, retried.status());
            assertTrue(queue.list("s-hb").isEmpty());

            // 再次恢复不重复执行已完成命令
            assertEquals(0, scheduler.detectStaleExecutions().size());
            scheduler.recover();
            assertTrue(scheduler.awaitAllIdle(Duration.ofSeconds(2)));
            assertEquals(List.of("A", "B", "C"), executed, "已完成命令不得重复执行");
        }
    }

    @Test
    void heartbeatExtendsLivenessAndNonRunningCannotHeartbeat() {
        MutableClock clock = new MutableClock(T0);
        SessionRegistry registry = new SessionRegistry(new LocalSessionStateStore(), Duration.ofMinutes(30), clock);
        SessionCommand command = new SessionCommand("cmd-1", "s-1", "tenant-a", "user-1", "report-gen",
                "指令", null, T0, 1);
        registry.activate(command);
        registry.prepareExecution(command);
        try {
            registry.heartbeat("cmd-1");
            throw new AssertionError("DISPATCHING 状态不应允许心跳");
        } catch (HarnessException e) {
            assertEquals(ErrorCode.INVALID_STATE_TRANSITION, e.errorCode());
        }
        registry.transitionExecution("cmd-1", ExecutionStatus.RUNNING);

        clock.advance(Duration.ofSeconds(8));
        registry.heartbeat("cmd-1");
        clock.advance(Duration.ofSeconds(8));
        // 距最近一次心跳仅 8 秒（< 15 秒阈值）
        assertTrue(registry.staleRunningExecutions(Duration.ofSeconds(15)).isEmpty(),
                "持续心跳的执行不应被判定为超时");
        clock.advance(Duration.ofSeconds(8));
        // 距最近一次心跳 16 秒（> 15 秒阈值）
        assertEquals(1, registry.staleRunningExecutions(Duration.ofSeconds(15)).size());
    }

    @Test
    void schedulerHeartbeatKeepsLongRunningExecutionAlive() throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        SessionCommandHandler handler = (command, history) -> {
            started.countDown();
            try {
                assertTrue(release.await(5, TimeUnit.SECONDS));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return "done";
        };
        SessionSchedulerOptions options = SessionSchedulerOptions.builder()
                .heartbeatInterval(Duration.ofMillis(30))
                .heartbeatTimeout(Duration.ofSeconds(10))
                .build();
        SessionRegistry registry = new SessionRegistry(new LocalSessionStateStore(), options.idleTtl(),
                Clock.systemUTC());
        SessionCommandQueue queue = new SessionCommandQueue(new LocalQueueStore(), new LocalAtomicStore(),
                options.leaseTtl());
        try (SessionScheduler scheduler = new SessionScheduler(registry, queue, new SessionHistoryService(),
                handler, options, Clock.systemUTC())) {
            scheduler.submit(SessionCommandRequest.builder()
                    .tenantId("tenant-a").sessionId("s-beat").commandId("cmd-beat").input("长任务").build());
            assertTrue(started.await(5, TimeUnit.SECONDS));

            ExecutionState initial = registry.findExecution("cmd-beat").orElseThrow();
            assertEquals(ExecutionStatus.RUNNING, initial.status());
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            boolean beatObserved = false;
            while (System.nanoTime() < deadline) {
                ExecutionState current = registry.findExecution("cmd-beat").orElseThrow();
                if (current.lastHeartbeatAt() != null && !current.lastHeartbeatAt().equals(initial.lastHeartbeatAt())) {
                    beatObserved = true;
                    break;
                }
                Thread.sleep(20);
            }
            assertTrue(beatObserved, "执行期间调度器应周期上报心跳");
            release.countDown();
            assertTrue(scheduler.awaitIdle("s-beat", Duration.ofSeconds(5)));
        }
    }
}
