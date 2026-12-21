package com.jn.harness.agent;

import com.jn.harness.agent.catalog.AgentCatalog;
import com.jn.harness.agent.catalog.AgentDefinition;
import com.jn.harness.agent.events.ExecutionEventStream;
import com.jn.harness.agent.loop.AgentLoop;
import com.jn.harness.agent.loop.AgentRequest;
import com.jn.harness.agent.loop.AgentResult;
import com.jn.harness.agent.loop.AgentStatus;
import com.jn.harness.agent.loop.RetryPolicy;
import com.jn.harness.agent.middleware.MiddlewareChain;
import com.jn.harness.agent.model.AgentModel;
import com.jn.harness.agent.model.ModelReply;
import com.jn.harness.agent.tools.AgentToolRegistry;
import com.jn.harness.common.event.AgentEvent;
import com.jn.harness.common.event.AgentEventType;
import com.jn.harness.governance.facade.GovernanceFacade;
import com.jn.harness.governance.gateway.ExecutionGateway;
import com.jn.harness.infra.local.LocalAtomicStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * F-16 结论判定回归测试：模型回复被截断（finishReason=length）或结论为空时，
 * AgentLoop 不得误判 COMPLETED，应发出 ERROR 事件并以 FAILED + MODEL_UPSTREAM_ERROR 收尾。
 */
class AgentConclusionGuardTest {

    private static final String TENANT = "t-f16";
    private static final String AGENT_ID = "f16-agent";

    private AgentCatalog catalog;
    private AgentToolRegistry tools;
    private ExecutionEventStream events;

    @BeforeEach
    void setUp() {
        GovernanceFacade facade = GovernanceFacade.createDefault(new LocalAtomicStore());
        tools = new AgentToolRegistry(facade, new ExecutionGateway(facade));
        events = new ExecutionEventStream();
        catalog = new AgentCatalog();
        catalog.register(new AgentDefinition(AGENT_ID, "F16 测试 Agent", "截断与空结论判定测试", "test",
                "test-model", "你是测试助手", Set.of("test-domain"), Set.of("*"), 4, 8000,
                Duration.ofSeconds(5)));
        catalog.enableForTenant(TENANT, AGENT_ID);
    }

    @Test
    void truncatedReplyFailsInsteadOfCompleting() {
        AgentModel model = req -> new ModelReply("被截断的部分内容", List.of(), 12, 4096, "length");

        AgentResult result = loop(model).execute(request("exec-f16-truncated"));

        assertEquals(AgentStatus.FAILED, result.status());
        assertFalse(result.succeeded());
        assertEquals("MODEL_UPSTREAM_ERROR", result.errorCode());
        assertEquals("被截断的部分内容", result.conclusion(), "截断时保留已产出的部分内容用于诊断");
        assertTrue(result.terminationReason().contains("截断"));

        List<AgentEventType> types = result.events().stream().map(AgentEvent::type).toList();
        assertFalse(types.contains(AgentEventType.CONCLUSION), "截断回复不得发出 CONCLUSION 事件");
        assertTrue(types.contains(AgentEventType.ERROR));
        AgentEvent error = result.events().stream().filter(e -> e.type() == AgentEventType.ERROR)
                .findFirst().orElseThrow();
        assertEquals("CONCLUSION", error.payload().get("stage"));
        assertEquals("length", error.payload().get("finishReason"));
        assertEquals("MODEL_UPSTREAM_ERROR", error.payload().get("errorCode"));
        assertEquals("test-model", error.payload().get("logicalModel"));
        assertEquals(false, error.payload().get("willRetry"));

        AgentEvent finished = result.events().stream()
                .filter(e -> e.type() == AgentEventType.EXECUTION_FINISHED).findFirst().orElseThrow();
        assertEquals("FAILED", finished.payload().get("status"));
        assertEquals("MODEL_UPSTREAM_ERROR", finished.payload().get("errorCode"));
    }

    @Test
    void blankConclusionFailsForEmptyOrWhitespaceContent() {
        int index = 0;
        for (String content : List.of("", "   ")) {
            index++;
            AgentModel model = req -> ModelReply.text(content);

            AgentResult result = loop(model).execute(request("exec-f16-blank-" + index));

            assertEquals(AgentStatus.FAILED, result.status());
            assertFalse(result.succeeded());
            assertEquals("MODEL_UPSTREAM_ERROR", result.errorCode());
            assertEquals("", result.conclusion());
            assertTrue(result.terminationReason().contains("未返回结论内容"));
            List<AgentEventType> types = result.events().stream().map(AgentEvent::type).toList();
            assertFalse(types.contains(AgentEventType.CONCLUSION), "空结论不得发出 CONCLUSION 事件");
            assertTrue(types.contains(AgentEventType.ERROR));
            AgentEvent error = result.events().stream().filter(e -> e.type() == AgentEventType.ERROR)
                    .findFirst().orElseThrow();
            assertEquals("CONCLUSION", error.payload().get("stage"));
            assertEquals("stop", error.payload().get("finishReason"));
        }
    }

    @Test
    void normalNonBlankConclusionStillCompletes() {
        AgentModel model = req -> ModelReply.text("正常完整结论", 5, 6);

        AgentResult result = loop(model).execute(request("exec-f16-normal"));

        assertEquals(AgentStatus.COMPLETED, result.status());
        assertTrue(result.succeeded());
        assertEquals("正常完整结论", result.conclusion());
        assertEquals("模型自主得出结论", result.terminationReason());
        List<AgentEventType> types = result.events().stream().map(AgentEvent::type).toList();
        assertTrue(types.contains(AgentEventType.CONCLUSION));
        assertFalse(types.contains(AgentEventType.ERROR));
    }

    private AgentLoop loop(AgentModel model) {
        return new AgentLoop(catalog, model, tools, new MiddlewareChain(), events, RetryPolicy.fixed(1, 0));
    }

    private static AgentRequest request(String executionId) {
        return AgentRequest.builder().tenantId(TENANT).userId("u-f16").agentId(AGENT_ID)
                .executionId(executionId).traceId("trace-" + executionId)
                .input("生成完整报告").build();
    }
}
