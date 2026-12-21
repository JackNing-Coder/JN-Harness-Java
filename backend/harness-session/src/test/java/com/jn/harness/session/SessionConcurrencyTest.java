package com.jn.harness.session;

import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.error.HarnessException;
import com.jn.harness.infra.local.LocalAtomicStore;
import com.jn.harness.infra.local.LocalQueueStore;
import com.jn.harness.session.model.CommandExecutionResult;
import com.jn.harness.session.model.CommandStatus;
import com.jn.harness.session.model.SessionCommandRequest;
import com.jn.harness.session.model.SessionSchedulerOptions;
import com.jn.harness.session.queue.SessionCommandQueue;
import com.jn.harness.session.service.SessionCommandHandler;
import com.jn.harness.session.service.SessionHistoryService;
import com.jn.harness.session.service.SessionRegistry;
import com.jn.harness.session.service.SessionScheduler;
import com.jn.harness.session.state.LocalSessionStateStore;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiConsumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 8.5 验证：不同会话并行、同会话串行、全局/租户/队列容量过载明确拒绝。 */
class SessionConcurrencyTest {

    private static SessionScheduler scheduler(SessionCommandHandler handler, SessionSchedulerOptions options) {
        SessionRegistry registry = new SessionRegistry(new LocalSessionStateStore(), options.idleTtl(),
                Clock.systemUTC());
        SessionCommandQueue queue = new SessionCommandQueue(new LocalQueueStore(), new LocalAtomicStore(),
                options.leaseTtl());
        return new SessionScheduler(registry, queue, new SessionHistoryService(), handler, options, Clock.systemUTC());
    }

    private static SessionSchedulerOptions baseOptions(BiConsumer<SessionSchedulerOptions.Builder, Void> customizer) {
        SessionSchedulerOptions.Builder builder = SessionSchedulerOptions.builder()
                .heartbeatInterval(Duration.ofMillis(50))
                .heartbeatTimeout(Duration.ofSeconds(10));
        customizer.accept(builder, null);
        return builder.build();
    }

    @Test
    void differentSessionsRunInParallel() throws Exception {
        CountDownLatch bothStarted = new CountDownLatch(2);
        SessionCommandHandler handler = (command, history) -> {
            bothStarted.countDown();
            try {
                // 两个不同会话必须能同时进入处理，否则此处超时失败
                assertTrue(bothStarted.await(5, TimeUnit.SECONDS), "不同会话应并行执行");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return "ok:" + command.sessionId();
        };
        try (SessionScheduler scheduler = scheduler(handler, SessionSchedulerOptions.defaults())) {
            CompletableFuture<CommandExecutionResult> f1 = scheduler.submit(SessionCommandRequest.builder()
                    .tenantId("tenant-a").sessionId("s-parallel-1").input("指令一").build());
            CompletableFuture<CommandExecutionResult> f2 = scheduler.submit(SessionCommandRequest.builder()
                    .tenantId("tenant-b").sessionId("s-parallel-2").input("指令二").build());
            CommandExecutionResult r1 = f1.get(5, TimeUnit.SECONDS);
            CommandExecutionResult r2 = f2.get(5, TimeUnit.SECONDS);
            assertEquals(CommandStatus.COMPLETED, r1.status());
            assertEquals(CommandStatus.COMPLETED, r2.status());
            assertEquals("ok:s-parallel-1", r1.output());
            assertEquals("ok:s-parallel-2", r2.output());
        }
    }

    @Test
    void sameSessionIsSerializedAndOrdered() throws Exception {
        AtomicInteger concurrent = new AtomicInteger();
        AtomicInteger maxConcurrent = new AtomicInteger();
        List<String> order = new CopyOnWriteArrayList<>();
        SessionCommandHandler handler = (command, history) -> {
            int now = concurrent.incrementAndGet();
            maxConcurrent.accumulateAndGet(now, Math::max);
            order.add(command.input());
            try {
                Thread.sleep(30);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                concurrent.decrementAndGet();
            }
            return "reply:" + command.input();
        };
        try (SessionScheduler scheduler = scheduler(handler, SessionSchedulerOptions.defaults())) {
            List<CompletableFuture<CommandExecutionResult>> futures = new ArrayList<>();
            for (String input : List.of("一", "二", "三")) {
                futures.add(scheduler.submit(SessionCommandRequest.builder()
                        .tenantId("tenant-a").sessionId("s-serial").input(input).build()));
            }
            for (CompletableFuture<CommandExecutionResult> future : futures) {
                assertEquals(CommandStatus.COMPLETED, future.get(5, TimeUnit.SECONDS).status());
            }
            assertEquals(1, maxConcurrent.get(), "同一会话内命令必须串行执行");
            assertEquals(List.of("一", "二", "三"), order, "同一会话内命令必须按提交顺序执行");
        }
    }

    @Test
    void globalConcurrencyOverloadRejectsExplicitly() throws Exception {
        CountDownLatch firstStarted = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        SessionCommandHandler handler = (command, history) -> {
            firstStarted.countDown();
            try {
                release.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return "done:" + command.sessionId();
        };
        SessionSchedulerOptions options = baseOptions((b, v) -> {
            b.maxConcurrentSessions(1);
            b.maxRunningPerTenant(4);
        });
        try (SessionScheduler scheduler = scheduler(handler, options)) {
            CompletableFuture<CommandExecutionResult> f1 = scheduler.submit(SessionCommandRequest.builder()
                    .tenantId("tenant-a").sessionId("s-1").input("占用唯一并发额度").build());
            assertTrue(firstStarted.await(5, TimeUnit.SECONDS));

            HarnessException rejected = assertThrows(HarnessException.class,
                    () -> scheduler.submit(SessionCommandRequest.builder()
                            .tenantId("tenant-b").sessionId("s-2").input("超限指令").build()));
            assertEquals(ErrorCode.OVERLOADED, rejected.errorCode());
            assertEquals("max_concurrent_sessions", rejected.detail("reason").orElse(""));

            // 已占用会话内排队仍允许（不新增并发会话额度）
            CompletableFuture<CommandExecutionResult> queued = scheduler.submit(SessionCommandRequest.builder()
                    .tenantId("tenant-a").sessionId("s-1").input("同会话排队").build());
            release.countDown();
            assertEquals(CommandStatus.COMPLETED, f1.get(5, TimeUnit.SECONDS).status());
            assertEquals(CommandStatus.COMPLETED, queued.get(5, TimeUnit.SECONDS).status());
            assertTrue(scheduler.awaitAllIdle(Duration.ofSeconds(5)));

            // 额度释放后新会话可再次提交
            CompletableFuture<CommandExecutionResult> f3 = scheduler.submit(SessionCommandRequest.builder()
                    .tenantId("tenant-b").sessionId("s-2").input("恢复后可提交").build());
            assertEquals(CommandStatus.COMPLETED, f3.get(5, TimeUnit.SECONDS).status());
        }
    }

    @Test
    void tenantQuotaRejectsOnlyOversubscribedTenant() throws Exception {
        CountDownLatch firstStarted = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        SessionCommandHandler handler = (command, history) -> {
            if ("s-a-1".equals(command.sessionId())) {
                firstStarted.countDown();
                try {
                    release.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            return "done:" + command.sessionId();
        };
        SessionSchedulerOptions options = baseOptions((b, v) -> {
            b.maxConcurrentSessions(5);
            b.maxRunningPerTenant(1);
        });
        try (SessionScheduler scheduler = scheduler(handler, options)) {
            CompletableFuture<CommandExecutionResult> f1 = scheduler.submit(SessionCommandRequest.builder()
                    .tenantId("tenant-a").sessionId("s-a-1").input("租户 A 会话一").build());
            assertTrue(firstStarted.await(5, TimeUnit.SECONDS));

            HarnessException rejected = assertThrows(HarnessException.class,
                    () -> scheduler.submit(SessionCommandRequest.builder()
                            .tenantId("tenant-a").sessionId("s-a-2").input("租户 A 会话二").build()));
            assertEquals(ErrorCode.OVERLOADED, rejected.errorCode());
            assertEquals("tenant_quota", rejected.detail("reason").orElse(""));

            // 其他租户不受影响
            CompletableFuture<CommandExecutionResult> otherTenant = scheduler.submit(SessionCommandRequest.builder()
                    .tenantId("tenant-b").sessionId("s-b-1").input("租户 B 会话").build());
            assertEquals(CommandStatus.COMPLETED, otherTenant.get(5, TimeUnit.SECONDS).status());

            release.countDown();
            assertEquals(CommandStatus.COMPLETED, f1.get(5, TimeUnit.SECONDS).status());
        }
    }

    @Test
    void perSessionQueueCapacityRejectsWhenFull() throws Exception {
        CountDownLatch firstStarted = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        SessionCommandHandler handler = (command, history) -> {
            firstStarted.countDown();
            try {
                release.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return "done";
        };
        SessionSchedulerOptions options = baseOptions((b, v) -> b.maxQueuedCommandsPerSession(2));
        try (SessionScheduler scheduler = scheduler(handler, options)) {
            CompletableFuture<CommandExecutionResult> f1 = scheduler.submit(SessionCommandRequest.builder()
                    .tenantId("tenant-a").sessionId("s-full").input("一").build());
            assertTrue(firstStarted.await(5, TimeUnit.SECONDS));
            CompletableFuture<CommandExecutionResult> f2 = scheduler.submit(SessionCommandRequest.builder()
                    .tenantId("tenant-a").sessionId("s-full").input("二").build());

            HarnessException rejected = assertThrows(HarnessException.class,
                    () -> scheduler.submit(SessionCommandRequest.builder()
                            .tenantId("tenant-a").sessionId("s-full").input("三").build()));
            assertEquals(ErrorCode.OVERLOADED, rejected.errorCode());
            assertEquals("queue_full", rejected.detail("reason").orElse(""));

            release.countDown();
            assertEquals(CommandStatus.COMPLETED, f1.get(5, TimeUnit.SECONDS).status());
            assertEquals(CommandStatus.COMPLETED, f2.get(5, TimeUnit.SECONDS).status());
        }
    }

    @Test
    void crossTenantSessionAccessIsForbidden() {
        SessionCommandHandler handler = (command, history) -> "ok";
        try (SessionScheduler scheduler = scheduler(handler, SessionSchedulerOptions.defaults())) {
            CompletableFuture<CommandExecutionResult> first = scheduler.submit(SessionCommandRequest.builder()
                    .tenantId("tenant-a").sessionId("s-owned").input("初始指令").build());
            assertEquals(CommandStatus.COMPLETED, first.join().status());

            HarnessException forbidden = assertThrows(HarnessException.class,
                    () -> scheduler.submit(SessionCommandRequest.builder()
                            .tenantId("tenant-b").sessionId("s-owned").input("跨租户指令").build()));
            assertEquals(ErrorCode.FORBIDDEN, forbidden.errorCode());
        }
    }
}
