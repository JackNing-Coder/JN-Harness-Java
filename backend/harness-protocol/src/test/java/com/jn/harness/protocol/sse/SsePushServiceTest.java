package com.jn.harness.protocol.sse;

import com.jn.harness.agent.catalog.AgentCatalog;
import com.jn.harness.agent.catalog.AgentDefinition;
import com.jn.harness.agent.events.ExecutionEventStream;
import com.jn.harness.agent.execution.AgentRuntimeService;
import com.jn.harness.agent.execution.ExecutionStore;
import com.jn.harness.agent.loop.AgentLoop;
import com.jn.harness.agent.loop.AgentRequest;
import com.jn.harness.agent.loop.AgentResult;
import com.jn.harness.agent.loop.RetryPolicy;
import com.jn.harness.agent.middleware.MiddlewareChain;
import com.jn.harness.agent.model.AgentModel;
import com.jn.harness.agent.model.ModelReply;
import com.jn.harness.agent.model.ModelRequest;
import com.jn.harness.agent.tools.AgentToolRegistry;
import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.error.HarnessException;
import com.jn.harness.common.event.AgentEvent;
import com.jn.harness.common.event.AgentEventType;
import com.jn.harness.governance.facade.GovernanceFacade;
import com.jn.harness.governance.gateway.ExecutionGateway;
import com.jn.harness.infra.local.LocalAtomicStore;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** SSE 推送器测试：事件统一映射、结束事件、Last-Event-ID 断线续传不重不漏与订阅隔离。 */
class SsePushServiceTest {

    private static AgentLoop buildLoop(ExecutionEventStream events) {
        GovernanceFacade facade = GovernanceFacade.createDefault(new LocalAtomicStore());
        ExecutionGateway gateway = new ExecutionGateway(facade);
        AgentToolRegistry tools = new AgentToolRegistry(facade, gateway);
        AgentCatalog catalog = new AgentCatalog();
        catalog.register(AgentDefinition.of("sse-agent", "SSE Agent", "SSE 测试", "test",
                "sse-model", "你是 SSE 测试助手", Set.of("test"), Set.of("*")));
        catalog.enableForTenant("t-1", "sse-agent");
        AgentModel model = (ModelRequest request) -> ModelReply.text("SSE 任务完成", 1, 1);
        return new AgentLoop(catalog, model, tools, new MiddlewareChain(), events, RetryPolicy.noRetry());
    }

    private static AgentRequest sseRequest(String executionId, String input) {
        return AgentRequest.builder()
                .tenantId("t-1")
                .userId("u-1")
                .agentId("sse-agent")
                .executionId(executionId)
                .traceId("trace-sse")
                .input(input)
                .build();
    }

    @Test
    void streamsMappedEventsWithTerminalEvent() throws Exception {
        ExecutionEventStream events = new ExecutionEventStream();
        AgentRuntimeService runtime = new AgentRuntimeService(buildLoop(events), new ExecutionStore());
        List<ProtocolEvent> collected = new CopyOnWriteArrayList<>();
        try (SsePushService push = new SsePushService(events)) {
            AutoCloseable subscription = push.subscribe("sse-exec-1", null, collected::add);
            AgentResult result = runtime.execute(sseRequest("sse-exec-1", "你好"));
            assertThat(result.succeeded()).isTrue();
            subscription.close();

            assertThat(collected).hasSize(5);
            assertThat(collected).extracting(ProtocolEvent::type)
                    .containsExactly("run.started", "step.planning", "model.request", "run.conclusion", "run.finished");
            assertThat(collected.get(4).isTerminal()).isTrue();
            assertThat(collected.subList(0, 4)).allMatch(event -> !event.isTerminal());
            for (int i = 0; i < collected.size(); i++) {
                ProtocolEvent event = collected.get(i);
                long expectedSeq = i + 1L;
                assertThat(event.seq()).isEqualTo(expectedSeq);
                assertThat(event.eventId()).isEqualTo("sse-exec-1:" + expectedSeq);
                assertThat(event.executionId()).isEqualTo("sse-exec-1");
                assertThat(event.tenantId()).isEqualTo("t-1");
                assertThat(event.agentId()).isEqualTo("sse-agent");
                assertThat(event.traceId()).isEqualTo("trace-sse");
                assertThat(event.sessionId()).isEqualTo(result.sessionId());
            }
            assertThat(collected.get(4).data()).containsEntry("status", "COMPLETED");

            List<ProtocolEvent> history = push.history("sse-exec-1");
            assertThat(history).hasSize(5);
            assertThat(history).extracting(ProtocolEvent::eventId)
                    .containsExactly("sse-exec-1:1", "sse-exec-1:2", "sse-exec-1:3", "sse-exec-1:4", "sse-exec-1:5");

            String frame = SsePushService.formatFrame(collected.get(0));
            assertThat(frame).startsWith("id: sse-exec-1:1\nevent: run.started\ndata: ");
            assertThat(frame).endsWith("\n\n");
            assertThat(SsePushService.formatFrame(null)).isEmpty();
            assertThat(SsePushService.formatFrames(null)).isEmpty();
            assertThat(SsePushService.formatFrames(collected)).contains("event: run.finished");
        }
    }

    @Test
    void replaysMissingEventsByLastEventIdWithoutDuplicates() throws Exception {
        ExecutionEventStream events = new ExecutionEventStream();
        AgentRuntimeService runtime = new AgentRuntimeService(buildLoop(events), new ExecutionStore());
        try (SsePushService push = new SsePushService(events)) {
            runtime.execute(sseRequest("sse-exec-2", "续传测试"));
            assertThat(push.history("sse-exec-2")).hasSize(5);

            List<ProtocolEvent> fromFullId = new CopyOnWriteArrayList<>();
            AutoCloseable sub1 = push.subscribe("sse-exec-2", "sse-exec-2:3", fromFullId::add);
            sub1.close();
            assertThat(fromFullId).extracting(ProtocolEvent::seq).containsExactly(4L, 5L);

            List<ProtocolEvent> fromSeq = new CopyOnWriteArrayList<>();
            AutoCloseable sub2 = push.subscribe("sse-exec-2", "3", fromSeq::add);
            sub2.close();
            assertThat(fromSeq).extracting(ProtocolEvent::seq).containsExactly(4L, 5L);

            List<ProtocolEvent> fromHistoryId = new CopyOnWriteArrayList<>();
            String lastEventId = push.history("sse-exec-2").get(1).eventId();
            AutoCloseable sub3 = push.subscribe("sse-exec-2", lastEventId, fromHistoryId::add);
            sub3.close();
            assertThat(fromHistoryId).extracting(ProtocolEvent::seq).containsExactly(3L, 4L, 5L);

            List<ProtocolEvent> live = new CopyOnWriteArrayList<>();
            AutoCloseable liveSub = push.subscribe("sse-exec-2", "sse-exec-2:5", live::add);
            assertThat(live).isEmpty();
            events.publish(AgentEvent.builder()
                    .executionId("sse-exec-2")
                    .type(AgentEventType.MODEL_DELTA)
                    .payload("delta", "hi")
                    .build());
            assertThat(live).hasSize(1);
            assertThat(live.get(0).seq()).isEqualTo(6L);
            assertThat(live.get(0).type()).isEqualTo("text.delta");
            liveSub.close();
            assertThat(push.history("sse-exec-2")).hasSize(6);
            assertThat(push.history("sse-exec-2").get(5).type()).isEqualTo("text.delta");
        }
    }

    @Test
    void validatesSubscriptionAndParsesLastEventId() throws Exception {
        ExecutionEventStream events = new ExecutionEventStream();
        try (SsePushService push = new SsePushService(events)) {
            assertValidation(() -> push.subscribe(null, null, event -> { }));
            assertValidation(() -> push.subscribe("  ", null, event -> { }));
            assertValidation(() -> push.subscribe("sse-exec-x", null, null));
            assertProtocol(() -> push.subscribe("sse-exec-x", "other-exec:2", event -> { }));
            assertProtocol(() -> push.subscribe("sse-exec-x", "abc", event -> { }));
            assertProtocol(() -> push.subscribe("sse-exec-x", "sse-exec-x:-1", event -> { }));

            assertThat(ProtocolEvent.parseSeq(null, "e")).isZero();
            assertThat(ProtocolEvent.parseSeq(" 5 ", "e")).isEqualTo(5L);
            assertThat(ProtocolEvent.parseSeq("e:7", "e")).isEqualTo(7L);
            assertThat(push.history(null)).isEmpty();
            assertThat(push.history("  ")).isEmpty();
        }
        assertValidation(() -> new SsePushService(null));
    }

    @Test
    void isolatesFailingListenerAndTracksActiveSubscribers() throws Exception {
        ExecutionEventStream events = new ExecutionEventStream();
        AgentRuntimeService runtime = new AgentRuntimeService(buildLoop(events), new ExecutionStore());
        AtomicInteger failingCalls = new AtomicInteger();
        List<ProtocolEvent> collected = new CopyOnWriteArrayList<>();
        try (SsePushService push = new SsePushService(events)) {
            AutoCloseable bad = push.subscribe("sse-exec-3", null, event -> {
                failingCalls.incrementAndGet();
                throw new IllegalStateException("listener failed");
            });
            AutoCloseable good = push.subscribe("sse-exec-3", null, collected::add);
            assertThat(push.activeSubscriberCount()).isEqualTo(2);
            runtime.execute(sseRequest("sse-exec-3", "隔离测试"));
            bad.close();
            good.close();
            assertThat(failingCalls.get()).isEqualTo(5);
            assertThat(collected).hasSize(5);
            assertThat(collected.get(4).type()).isEqualTo("run.finished");
            assertThat(push.activeSubscriberCount()).isZero();
        }
    }

    private static void assertValidation(ThrowingRunnable action) {
        assertThatThrownBy(action::run)
                .isInstanceOf(HarnessException.class)
                .satisfies(ex -> assertThat(((HarnessException) ex).errorCode()).isEqualTo(ErrorCode.VALIDATION_ERROR));
    }

    private static void assertProtocol(ThrowingRunnable action) {
        assertThatThrownBy(action::run)
                .isInstanceOf(HarnessException.class)
                .satisfies(ex -> assertThat(((HarnessException) ex).errorCode()).isEqualTo(ErrorCode.PROTOCOL_ERROR));
    }

    @FunctionalInterface
    private interface ThrowingRunnable {
        void run() throws Exception;
    }
}
