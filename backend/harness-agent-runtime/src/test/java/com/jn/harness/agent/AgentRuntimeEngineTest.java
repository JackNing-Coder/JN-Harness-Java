package com.jn.harness.agent;

import com.jn.harness.agent.catalog.AgentCatalog;
import com.jn.harness.agent.catalog.AgentDefinition;
import com.jn.harness.agent.events.ExecutionEventStream;
import com.jn.harness.agent.execution.AgentRuntimeService;
import com.jn.harness.agent.execution.ExecutionStore;
import com.jn.harness.agent.loop.AgentLoop;
import com.jn.harness.agent.loop.AgentRequest;
import com.jn.harness.agent.loop.AgentResult;
import com.jn.harness.agent.loop.AgentState;
import com.jn.harness.agent.loop.AgentStatus;
import com.jn.harness.agent.loop.CancelSignal;
import com.jn.harness.agent.loop.RetryPolicy;
import com.jn.harness.agent.middleware.ActingContext;
import com.jn.harness.agent.middleware.AgentMiddleware;
import com.jn.harness.agent.middleware.MiddlewareChain;
import com.jn.harness.agent.middleware.ReasoningContext;
import com.jn.harness.agent.middleware.SystemPromptContext;
import com.jn.harness.agent.middleware.ToolGovernanceMiddleware;
import com.jn.harness.agent.model.AgentModel;
import com.jn.harness.agent.model.ModelReply;
import com.jn.harness.agent.model.ModelRequest;
import com.jn.harness.agent.model.ToolCallRequest;
import com.jn.harness.agent.model.ToolDescriptor;
import com.jn.harness.agent.tools.AgentToolRegistry;
import com.jn.harness.common.event.AgentEvent;
import com.jn.harness.common.event.AgentEventType;
import com.jn.harness.governance.facade.GovernanceFacade;
import com.jn.harness.governance.gateway.DownstreamContext;
import com.jn.harness.governance.gateway.ExecutionGateway;
import com.jn.harness.governance.model.RiskLevel;
import com.jn.harness.governance.model.ToolDefinition;
import com.jn.harness.governance.registry.ToolRegistry;
import com.jn.harness.infra.local.LocalAtomicStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 阶段 4（4.1/4.2）Agent Loop 引擎与 Middleware/事件流测试：
 * 覆盖多轮自主工具调用、四类终止约束、六阶段钩子链、系统提示词与模型请求变换、
 * 结构化事件增量订阅与执行结果持久化租户隔离。
 */
class AgentRuntimeEngineTest {

    private static final String TENANT = "t-1";
    private static final String TEST_AGENT = "test-agent";

    private GovernanceFacade facade;
    private ExecutionGateway gateway;
    private AgentToolRegistry tools;
    private ExecutionEventStream events;
    private AgentCatalog catalog;

    @BeforeEach
    void setUp() {
        facade = GovernanceFacade.createDefault(new LocalAtomicStore());
        gateway = new ExecutionGateway(facade);
        tools = new AgentToolRegistry(facade, gateway);
        events = new ExecutionEventStream();
        catalog = new AgentCatalog();
        catalog.register(new AgentDefinition(TEST_AGENT, "测试 Agent", "自主循环测试", "test", "test-model",
                "你是测试助手", Set.of("test-domain"), Set.of("*"), 4, 4000, Duration.ofSeconds(5)));
        catalog.enableForTenant(TENANT, TEST_AGENT);
        tools.register(toolDef("evidence_search", RiskLevel.L0, "query"), (args, ctx) -> {
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("summary", "证据摘要: " + args.get("query"));
            result.put("evidence", List.of("doc-1#p1", "doc-2#p2"));
            return result;
        });
    }

    // ---------- 4.1 自主迭代循环与四类终止约束 ----------

    @Test
    void agentLoopAutonomouslyPlansCallsToolsAndConcludes() {
        AtomicInteger calls = new AtomicInteger();
        List<ModelRequest> seen = new CopyOnWriteArrayList<>();
        AtomicReference<DownstreamContext> downstreamRef = new AtomicReference<>();
        tools.register(toolDef("evidence_search", RiskLevel.L0, "query"), (args, ctx) -> {
            downstreamRef.set(ctx);
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("summary", "证据摘要: " + args.get("query"));
            result.put("evidence", List.of("doc-1#p1", "doc-2#p2"));
            return result;
        });
        AgentModel model = req -> {
            seen.add(req);
            int n = calls.incrementAndGet();
            if (n == 1) {
                assertEquals("test-model", req.logicalModel());
                assertTrue(req.tools().stream().anyMatch(t -> t.toolId().equals("evidence_search")));
                return ModelReply.toolCalls("先检索收入证据",
                        List.of(ToolCallRequest.of("evidence_search", Map.of("query", "2026Q1 收入"))), 5, 10);
            }
            if (n == 2) {
                assertEquals(3, req.messages().size());
                assertEquals("assistant", req.messages().get(1).role());
                assertEquals("evidence_search", req.messages().get(1).toolCalls().get(0).toolId());
                assertEquals("tool", req.messages().get(2).role());
                assertTrue(req.messages().get(2).content().contains("证据摘要"));
                return ModelReply.toolCalls("再查利润证据",
                        List.of(ToolCallRequest.of("evidence_search", Map.of("query", "2026Q1 利润"))), 6, 12);
            }
            return ModelReply.text("报告结论：收入增长，证据充分", 7, 13);
        };

        AgentResult result = loop(model, governanceChain(), RetryPolicy.fixed(3, 0)).execute(request());

        assertEquals(AgentStatus.COMPLETED, result.status());
        assertTrue(result.succeeded());
        assertEquals(3, calls.get());
        assertEquals(3, result.iterations());
        assertEquals(18, result.inputTokens());
        assertEquals(35, result.outputTokens());
        assertEquals(53, result.totalTokens());
        assertEquals("报告结论：收入增长，证据充分", result.conclusion());
        assertEquals("模型自主得出结论", result.terminationReason());
        assertNotNull(result.executionId());
        assertEquals("sess-1", result.sessionId());
        assertEquals("trace-1", result.traceId());
        assertNotNull(downstreamRef.get());
        assertEquals("u-1", downstreamRef.get().userId());
        assertEquals(TEST_AGENT, downstreamRef.get().agentId());
        assertEquals(TENANT, downstreamRef.get().tenantId());
        assertNotNull(result.startedAt());
        assertNotNull(result.finishedAt());
        assertTrue(result.elapsedMillis() >= 0);
        assertEquals(3, seen.size());

        List<String> eventTypes = result.events().stream().map(e -> e.type().name()).toList();
        assertEquals("EXECUTION_STARTED", eventTypes.get(0));
        assertEquals("EXECUTION_FINISHED", eventTypes.get(eventTypes.size() - 1));
        assertTrue(eventTypes.contains("PLANNING"));
        assertTrue(eventTypes.contains("MODEL_REQUEST"));
        assertTrue(eventTypes.contains("TOOL_CALL"));
        assertTrue(eventTypes.contains("TOOL_RESULT"));
        assertTrue(eventTypes.contains("EVIDENCE_REFERENCE"));
        assertTrue(eventTypes.contains("CONCLUSION"));
        assertEquals(4, result.events().stream()
                .filter(e -> e.type() == AgentEventType.EVIDENCE_REFERENCE).count());

        long expectedSeq = 1;
        for (AgentEvent event : result.events()) {
            assertEquals(expectedSeq++, event.seq());
            assertEquals(result.executionId(), event.executionId());
            assertEquals("sess-1", event.sessionId());
            assertEquals(TENANT, event.tenantId());
            assertEquals(TEST_AGENT, event.agentId());
            assertEquals("trace-1", event.traceId());
        }

        AgentEvent toolResult = firstEvent(result, AgentEventType.TOOL_RESULT);
        assertEquals(true, toolResult.payload().get("success"));
        Map<String, Object> metadata = metadata(toolResult);
        assertEquals("ALLOW", metadata.get("effect"));
        assertNotNull(metadata.get("credentialJti"));
        assertNotNull(metadata.get("attempts"));

        assertTrue(result.trace().stream().anyMatch(s -> s.phase().equals("PLANNING")));
        assertTrue(result.trace().stream().anyMatch(s -> s.phase().equals("MODEL_REQUEST")));
        assertTrue(result.trace().stream().anyMatch(s -> s.phase().equals("TOOL_CALL")));
        assertTrue(result.trace().stream().anyMatch(s -> s.phase().equals("TOOL_RESULT")));
        assertTrue(result.trace().stream().anyMatch(s -> s.phase().equals("CONCLUSION")));
    }

    @Test
    void maxIterationsTerminatesLoop() {
        AtomicInteger toolCalls = new AtomicInteger();
        tools.register(toolDef("evidence_search", RiskLevel.L0, "query"), (args, ctx) -> {
            toolCalls.incrementAndGet();
            return "ok";
        });
        AgentModel model = req -> ModelReply.toolCalls("",
                List.of(ToolCallRequest.of("evidence_search", Map.of("query", "x"))), 1, 1);
        AgentRequest req = AgentRequest.builder().tenantId(TENANT).userId("u-1").agentId(TEST_AGENT)
                .input("无限循环任务").maxIterations(2).build();

        AgentResult result = loop(model, governanceChain(), RetryPolicy.fixed(3, 0)).execute(req);

        assertEquals(AgentStatus.MAX_ITERATIONS, result.status());
        assertEquals("HIT_MAX_ITERATIONS", result.errorCode());
        assertTrue(result.terminationReason().contains("最大迭代"));
        assertTrue(result.terminationReason().contains("2"));
        assertEquals(2, result.iterations());
        assertEquals(2, toolCalls.get());
        assertTrue(result.conclusion().contains("未得出结论"));
        assertFalse(result.trace().isEmpty());
        assertEquals(AgentEventType.EXECUTION_FINISHED,
                result.events().get(result.events().size() - 1).type());
    }

    @Test
    void tokenBudgetTerminatesBeforeAndAfterExhaustion() {
        AtomicInteger handlerCalls = new AtomicInteger();
        tools.register(toolDef("evidence_search", RiskLevel.L0, "query"), (args, ctx) -> {
            handlerCalls.incrementAndGet();
            return "ok";
        });

        // 单轮消耗 20 超出预算 15：在工具执行前终止
        AgentModel over = req -> ModelReply.toolCalls("检索",
                List.of(ToolCallRequest.of("evidence_search", Map.of("query", "x"))), 10, 10);
        AgentRequest overReq = AgentRequest.builder().tenantId(TENANT).userId("u-1").agentId(TEST_AGENT)
                .input("预算不足").tokenBudget(15).build();
        AgentResult overResult = loop(over, governanceChain(), RetryPolicy.fixed(3, 0)).execute(overReq);
        assertEquals(AgentStatus.BUDGET_EXHAUSTED, overResult.status());
        assertEquals("BUDGET_EXHAUSTED", overResult.errorCode());
        assertTrue(overResult.terminationReason().contains("token 预算已耗尽"));
        assertEquals(1, overResult.iterations());
        assertEquals(20, overResult.totalTokens());
        assertEquals(0, handlerCalls.get());

        // 恰好达到预算：本轮工具执行后，下一轮顶部检查终止
        AtomicInteger modelCalls = new AtomicInteger();
        AgentModel exact = req -> {
            if (modelCalls.incrementAndGet() == 1) {
                return ModelReply.toolCalls("检索",
                        List.of(ToolCallRequest.of("evidence_search", Map.of("query", "y"))), 10, 10);
            }
            return ModelReply.text("不应到达", 1, 1);
        };
        AgentRequest exactReq = AgentRequest.builder().tenantId(TENANT).userId("u-1").agentId(TEST_AGENT)
                .input("预算刚好").tokenBudget(20).build();
        AgentResult exactResult = loop(exact, governanceChain(), RetryPolicy.fixed(3, 0)).execute(exactReq);
        assertEquals(AgentStatus.BUDGET_EXHAUSTED, exactResult.status());
        assertEquals("BUDGET_EXHAUSTED", exactResult.errorCode());
        assertEquals(1, modelCalls.get());
        assertEquals(1, handlerCalls.get());
        assertTrue(exactResult.terminationReason().contains("20/20"));
    }

    @Test
    void cancellationStopsBeforeToolExecution() {
        AtomicInteger handlerCalls = new AtomicInteger();
        tools.register(toolDef("evidence_search", RiskLevel.L0, "query"), (args, ctx) -> {
            handlerCalls.incrementAndGet();
            return "ok";
        });
        CancelSignal signal = new CancelSignal();
        AgentModel model = req -> {
            signal.cancel();
            return ModelReply.toolCalls("检索",
                    List.of(ToolCallRequest.of("evidence_search", Map.of("query", "x"))), 1, 1);
        };
        AgentRequest req = AgentRequest.builder().tenantId(TENANT).userId("u-1").agentId(TEST_AGENT)
                .input("取消任务").cancelSignal(signal).build();

        AgentResult result = loop(model, governanceChain(), RetryPolicy.fixed(3, 0)).execute(req);

        assertEquals(AgentStatus.CANCELLED, result.status());
        assertEquals("CANCELLED", result.errorCode());
        assertEquals("执行已取消", result.terminationReason());
        assertEquals(0, handlerCalls.get());
        assertEquals(AgentEventType.EXECUTION_FINISHED,
                result.events().get(result.events().size() - 1).type());
    }

    @Test
    void timeoutTerminatesExecution() {
        tools.register(toolDef("evidence_search", RiskLevel.L0, "query"), (args, ctx) -> "ok");
        AgentModel slow = req -> {
            try {
                Thread.sleep(60);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
            return ModelReply.toolCalls("慢调用",
                    List.of(ToolCallRequest.of("evidence_search", Map.of("query", "x"))), 1, 1);
        };
        AgentRequest req = AgentRequest.builder().tenantId(TENANT).userId("u-1").agentId(TEST_AGENT)
                .input("超时任务").timeout(Duration.ofMillis(20)).build();

        AgentResult result = loop(slow, governanceChain(), RetryPolicy.fixed(3, 0)).execute(req);

        assertEquals(AgentStatus.TIMEOUT, result.status());
        assertEquals("TIMEOUT", result.errorCode());
        assertTrue(result.terminationReason().contains("执行超时"));
        assertTrue(result.terminationReason().contains("20ms"));
        assertEquals(AgentEventType.EXECUTION_FINISHED,
                result.events().get(result.events().size() - 1).type());
    }

    // ---------- 4.2 Middleware 钩子链与事件流 ----------

    @Test
    void middlewareHooksRunInSixPhaseOrderAndTransformPromptAndModelRequest() {
        tools.register(toolDef("evidence_search", RiskLevel.L0, "query"), (args, ctx) -> "ok");
        List<String> hooks = new CopyOnWriteArrayList<>();
        Set<String> toolsSeenByMiddleware = ConcurrentHashMap.newKeySet();
        AgentMiddleware recording = new AgentMiddleware() {
            @Override
            public void onAgentStateReady(AgentState state) {
                hooks.add("stateReady");
                state.availableTools().forEach(t -> toolsSeenByMiddleware.add(t.toolId()));
            }

            @Override
            public void onSystemPrompt(SystemPromptContext context) {
                hooks.add("prompt");
                context.append("\n[SKILL] 注入测试技能说明");
            }

            @Override
            public void onReasoning(ReasoningContext context) {
                hooks.add("reasoning:" + context.iteration());
            }

            @Override
            public ModelRequest onModelCall(ModelRequest request) {
                hooks.add("modelCall:" + request.messages().size());
                return request;
            }

            @Override
            public void onActing(ActingContext context) {
                hooks.add("acting:" + context.requests().size());
            }

            @Override
            public void onAgent(AgentResult result) {
                hooks.add("agent:" + result.status());
            }
        };
        AgentMiddleware transform = new AgentMiddleware() {
            @Override
            public ModelRequest onModelCall(ModelRequest request) {
                hooks.add("transform");
                return request.withSystemPrompt(request.systemPrompt() + " [M2]");
            }
        };
        AtomicInteger calls = new AtomicInteger();
        List<String> seenSystemPrompts = new CopyOnWriteArrayList<>();
        AgentModel model = req -> {
            seenSystemPrompts.add(req.systemPrompt());
            if (calls.incrementAndGet() == 1) {
                return ModelReply.toolCalls("",
                        List.of(ToolCallRequest.of("evidence_search", Map.of("query", "x"))), 1, 1);
            }
            return ModelReply.text("完成", 1, 1);
        };
        MiddlewareChain chain = new MiddlewareChain()
                .add(recording)
                .add(transform)
                .add(new ToolGovernanceMiddleware(tools, RetryPolicy.fixed(3, 0)));

        AgentResult result = loop(model, chain, RetryPolicy.fixed(3, 0)).execute(request());

        assertEquals(AgentStatus.COMPLETED, result.status());
        assertTrue(toolsSeenByMiddleware.contains("evidence_search"));
        assertEquals(2, seenSystemPrompts.size());
        for (String prompt : seenSystemPrompts) {
            assertTrue(prompt.contains("你是测试助手"));
            assertTrue(prompt.contains("[SKILL] 注入测试技能说明"));
            assertTrue(prompt.contains("[M2]"));
            assertTrue(prompt.indexOf("[SKILL]") < prompt.indexOf("[M2]"));
        }
        assertEquals(List.of("stateReady", "prompt", "reasoning:1", "modelCall:1", "transform",
                "acting:1", "reasoning:2", "modelCall:3", "transform", "agent:COMPLETED"), hooks);
    }

    @Test
    void subscribersReceiveIncrementalEventsInRegistrationOrderBeforeExecution() throws Exception {
        tools.register(toolDef("evidence_search", RiskLevel.L0, "query"), (args, ctx) -> {
            Map<String, Object> map = new LinkedHashMap<>();
            map.put("evidence", List.of("doc-1#p1"));
            return map;
        });
        String executionId = "exec-subscribe-1";
        List<AgentEvent> first = new CopyOnWriteArrayList<>();
        List<AgentEvent> second = new CopyOnWriteArrayList<>();
        AutoCloseable faulty = events.subscribe(executionId, event -> {
            throw new IllegalStateException("订阅者异常不应影响执行");
        });
        AutoCloseable sub1 = events.subscribe(executionId, first::add);
        AutoCloseable sub2 = events.subscribe(executionId, second::add);

        AtomicInteger calls = new AtomicInteger();
        AgentModel model = req -> calls.incrementAndGet() == 1
                ? ModelReply.toolCalls("检索",
                List.of(ToolCallRequest.of("evidence_search", Map.of("query", "x"))), 1, 1)
                : ModelReply.text("订阅测试结论", 1, 1);
        AgentRequest req = AgentRequest.builder().tenantId(TENANT).userId("u-7").agentId(TEST_AGENT)
                .sessionId("sess-sub").traceId("trace-sub").executionId(executionId).input("订阅事件").build();

        AgentResult result = loop(model, governanceChain(), RetryPolicy.fixed(3, 0)).execute(req);

        assertEquals(AgentStatus.COMPLETED, result.status());
        assertEquals(executionId, result.executionId());
        assertEquals(first.size(), second.size());
        assertTrue(first.size() >= 8);
        assertEquals(first.size(), result.events().size());
        for (int i = 0; i < first.size(); i++) {
            assertEquals(first.get(i).seq(), second.get(i).seq());
            assertEquals(first.get(i).type(), second.get(i).type());
        }
        long seq = 1;
        for (AgentEvent event : first) {
            assertEquals(seq++, event.seq());
            assertEquals(executionId, event.executionId());
            assertEquals("sess-sub", event.sessionId());
            assertEquals(TENANT, event.tenantId());
            assertEquals(TEST_AGENT, event.agentId());
            assertEquals("trace-sub", event.traceId());
            assertNotNull(event.timestamp());
        }
        // 执行前订阅即可收到从 EXECUTION_STARTED 开始的全部增量事件
        assertEquals(AgentEventType.EXECUTION_STARTED, first.get(0).type());
        assertEquals(AgentEventType.EXECUTION_FINISHED, first.get(first.size() - 1).type());
        List<AgentEventType> types = first.stream().map(AgentEvent::type).toList();
        assertTrue(types.contains(AgentEventType.PLANNING));
        assertTrue(types.contains(AgentEventType.MODEL_REQUEST));
        assertTrue(types.contains(AgentEventType.TOOL_CALL));
        assertTrue(types.contains(AgentEventType.TOOL_RESULT));
        assertTrue(types.contains(AgentEventType.EVIDENCE_REFERENCE));
        assertTrue(types.contains(AgentEventType.CONCLUSION));

        // 关闭订阅后不再接收增量事件
        int sizeBefore = first.size();
        sub2.close();
        sub1.close();
        faulty.close();
        events.publish(AgentEvent.builder().executionId(executionId).tenantId(TENANT).agentId(TEST_AGENT)
                .sessionId("sess-sub").traceId("trace-sub").type(AgentEventType.MODEL_DELTA).build());
        assertEquals(sizeBefore, first.size());
        assertEquals(sizeBefore, second.size());
    }

    @Test
    void runtimeServicePersistsExecutionsWithTenantIsolation() throws Exception {
        tools.register(toolDef("evidence_search", RiskLevel.L0, "query"), (args, ctx) -> "ok");
        AgentRuntimeService service = new AgentRuntimeService(
                loop(req -> ModelReply.text("已存储", 1, 1), governanceChain(), RetryPolicy.fixed(3, 0)),
                new ExecutionStore());
        AgentRequest firstReq = AgentRequest.builder().tenantId(TENANT).userId("u-1").agentId(TEST_AGENT)
                .executionId("exec-store-1").input("持久化测试").build();

        AgentResult first = service.execute(firstReq);

        assertEquals("exec-store-1", first.executionId());
        assertTrue(service.findExecution(TENANT, "exec-store-1").isPresent());
        assertTrue(service.findExecution("t-2", "exec-store-1").isEmpty());
        assertTrue(service.findExecution("exec-store-1").isPresent());
        assertTrue(service.eventsForTenant(TENANT, "exec-store-1").isPresent());
        assertFalse(service.eventsForTenant("t-2", "exec-store-1").isPresent());

        List<AgentEvent> received = new CopyOnWriteArrayList<>();
        AutoCloseable handle = service.subscribe("exec-store-2", received::add);
        AgentRequest secondReq = AgentRequest.builder().tenantId(TENANT).userId("u-1").agentId(TEST_AGENT)
                .executionId("exec-store-2").input("订阅服务").build();
        AgentResult second = service.execute(secondReq);
        handle.close();

        assertFalse(received.isEmpty());
        assertEquals(second.events().size(), received.size());
        assertEquals(2, service.store().listForTenant(TENANT).size());
        assertTrue(service.store().listForTenant("t-2").isEmpty());
        assertEquals(2, service.store().size());
    }

    @Test
    void requestLogicalModelOverrideIsUsedForModelCallAndStartedEvent() {
        tools.register(toolDef("evidence_search", RiskLevel.L0, "query"), (args, ctx) -> "ok");
        List<ModelRequest> seen = new CopyOnWriteArrayList<>();
        AgentModel model = req -> {
            seen.add(req);
            return ModelReply.text("覆盖模型结论", 1, 1);
        };

        AgentRequest override = AgentRequest.builder().tenantId(TENANT).userId("u-1").agentId(TEST_AGENT)
                .input("指定模型执行").sessionId("sess-override").traceId("trace-override")
                .logicalModel("custom:t-1:cfg-1").build();
        assertEquals("custom:t-1:cfg-1", override.logicalModel());
        AgentResult result = loop(model, governanceChain(), RetryPolicy.fixed(3, 0)).execute(override);

        assertEquals(AgentStatus.COMPLETED, result.status());
        assertEquals(1, seen.size());
        assertEquals("custom:t-1:cfg-1", seen.get(0).logicalModel());
        AgentEvent started = firstEvent(result, AgentEventType.EXECUTION_STARTED);
        assertEquals("custom:t-1:cfg-1", started.payload().get("logicalModel"));
        AgentEvent modelRequestEvent = firstEvent(result, AgentEventType.MODEL_REQUEST);
        assertEquals("custom:t-1:cfg-1", modelRequestEvent.payload().get("logicalModel"));

        // 未指定覆盖（含空白）时保持 Agent 定义默认逻辑模型
        seen.clear();
        AgentRequest blankOverride = AgentRequest.builder().tenantId(TENANT).userId("u-1").agentId(TEST_AGENT)
                .input("默认模型执行").logicalModel("  ").build();
        assertNull(blankOverride.logicalModel());
        AgentResult defaultResult = loop(model, governanceChain(), RetryPolicy.fixed(3, 0)).execute(blankOverride);
        assertEquals(AgentStatus.COMPLETED, defaultResult.status());
        assertEquals("test-model", seen.get(0).logicalModel());
        AgentEvent defaultStarted = firstEvent(defaultResult, AgentEventType.EXECUTION_STARTED);
        assertEquals("test-model", defaultStarted.payload().get("logicalModel"));
    }

    // ---------- helpers ----------

    private AgentLoop loop(AgentModel model, MiddlewareChain chain, RetryPolicy retryPolicy) {
        return new AgentLoop(catalog, model, tools, chain, events, retryPolicy);
    }

    private MiddlewareChain governanceChain() {
        return new MiddlewareChain().add(new ToolGovernanceMiddleware(tools, RetryPolicy.fixed(3, 0)));
    }

    private AgentRequest request() {
        return AgentRequest.builder().tenantId(TENANT).userId("u-1").agentId(TEST_AGENT)
                .input("生成 2026Q1 收入分析报告").sessionId("sess-1").traceId("trace-1").build();
    }

    private static ToolDefinition toolDef(String id, RiskLevel risk, String... required) {
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");
        if (required.length > 0) {
            schema.put("required", List.of(required));
        }
        String sideEffect = risk == RiskLevel.L0 ? "read" : "write";
        return new ToolDefinition(id, id, "测试工具 " + id, schema, risk,
                ToolRegistry.requiredGuardrails(sideEffect, "reversible", "single", "internal", false),
                "tenant", true);
    }

    private static AgentEvent firstEvent(AgentResult result, AgentEventType type) {
        return result.events().stream().filter(e -> e.type() == type).findFirst().orElseThrow();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> metadata(AgentEvent event) {
        return (Map<String, Object>) event.payload().get("metadata");
    }
}
