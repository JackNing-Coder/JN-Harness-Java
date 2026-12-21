package com.jn.harness.agent;

import com.jn.harness.agent.catalog.AgentCatalog;
import com.jn.harness.agent.catalog.AgentDefinition;
import com.jn.harness.agent.events.ExecutionEventStream;
import com.jn.harness.agent.loop.AgentLoop;
import com.jn.harness.agent.loop.AgentRequest;
import com.jn.harness.agent.loop.AgentResult;
import com.jn.harness.agent.loop.AgentStatus;
import com.jn.harness.agent.loop.RetryPolicy;
import com.jn.harness.agent.middleware.MemoryInjectionMiddleware;
import com.jn.harness.agent.middleware.MiddlewareChain;
import com.jn.harness.agent.middleware.ToolGovernanceMiddleware;
import com.jn.harness.agent.model.AgentMessage;
import com.jn.harness.agent.model.AgentModel;
import com.jn.harness.agent.model.ModelReply;
import com.jn.harness.agent.model.ModelRequest;
import com.jn.harness.agent.model.ToolCallRequest;
import com.jn.harness.agent.tools.AgentToolRegistry;
import com.jn.harness.governance.facade.GovernanceFacade;
import com.jn.harness.governance.gateway.ExecutionGateway;
import com.jn.harness.governance.model.RiskLevel;
import com.jn.harness.governance.model.ToolDefinition;
import com.jn.harness.governance.registry.ToolRegistry;
import com.jn.harness.infra.local.LocalAtomicStore;
import com.jn.harness.memory.local.LocalMemoryStore;
import com.jn.harness.memory.model.MemoryClassification;
import com.jn.harness.memory.model.MemoryType;
import com.jn.harness.memory.model.MemoryWriteRequest;
import com.jn.harness.memory.service.MemoryRetrievalService;
import com.jn.harness.memory.service.MemoryService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 阶段 6（6.4）执行前记忆注入中间件测试：
 * 覆盖 L3 画像注入系统提示词、L2 记忆经 BM25+KNN 混合检索后按租户与密级过滤追加上下文、
 * 多轮工具调用不重复累积注入，以及跨租户与高密级记忆不可注入。
 */
class MemoryInjectionMiddlewareTest {

    private static final String TENANT_A = "tenant-a";
    private static final String TENANT_B = "tenant-b";
    private static final String TEST_AGENT = "memory-agent";
    private static final Instant NOW = Instant.parse("2026-03-10T10:00:00Z");
    private static final Clock FIXED_CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);

    private MemoryService memoryService;
    private MemoryRetrievalService retrievalService;
    private AgentToolRegistry tools;
    private ExecutionEventStream events;
    private AgentCatalog catalog;

    @BeforeEach
    void setUp() {
        LocalMemoryStore store = new LocalMemoryStore();
        memoryService = new MemoryService(store, FIXED_CLOCK);
        retrievalService = new MemoryRetrievalService(memoryService);
        GovernanceFacade facade = GovernanceFacade.createDefault(new LocalAtomicStore());
        ExecutionGateway gateway = new ExecutionGateway(facade);
        tools = new AgentToolRegistry(facade, gateway);
        events = new ExecutionEventStream();
        catalog = new AgentCatalog();
        catalog.register(new AgentDefinition(TEST_AGENT, "记忆注入测试 Agent", "执行前记忆注入验证",
                "sales", "test-model", "你是测试助手", Set.of("sales"), Set.of("*"),
                4, 8000, Duration.ofSeconds(5)));
        catalog.enableForTenant(TENANT_A, TEST_AGENT);
        catalog.enableForTenant(TENANT_B, TEST_AGENT);
        tools.register(toolDef("evidence_search", RiskLevel.L0, "query"), (args, ctx) -> "ok");

        memoryService.saveProfile(TENANT_A, null, "sales", "租户A画像：客户偏好稳健型产品与季度复盘",
                MemoryClassification.INTERNAL, MemoryType.PROFILE, Map.of());
        memoryService.saveProfile(TENANT_B, null, "sales", "租户B画像：专属场景文档不得泄露给其他租户",
                MemoryClassification.INTERNAL, MemoryType.PROFILE, Map.of());
        atomic(TENANT_A, "sales", "PREFERENCE", "INTERNAL", "租户A专属客户偏好季度汇总报告");
        atomic(TENANT_A, "sales", "BUDGET", "CONFIDENTIAL", "租户A机密成本底线一百万元");
        atomic(TENANT_B, "sales", "PREFERENCE", "INTERNAL", "租户B专属客户偏好季度汇总报告");
        atomic(TENANT_B, "sales", "BUDGET", "CONFIDENTIAL", "租户B机密成本底线二百万元");
    }

    @Test
    void agentExecutionAutomaticallyInjectsProfileAndRelevantMemoriesWithinTenantAndClassification() {
        List<ModelRequest> seen = new CopyOnWriteArrayList<>();
        AtomicInteger calls = new AtomicInteger();
        AgentModel model = request -> {
            seen.add(request);
            if (calls.incrementAndGet() == 1) {
                return ModelReply.toolCalls("先检索证据",
                        List.of(ToolCallRequest.of("evidence_search", Map.of("query", "客户偏好"))), 1, 1);
            }
            return ModelReply.text("已结合画像与记忆完成分析", 1, 1);
        };
        AgentLoop loop = loop(model, new MemoryInjectionMiddleware(memoryService, retrievalService));

        AgentResult result = loop.execute(AgentRequest.builder().tenantId(TENANT_A).userId("u-1")
                .agentId(TEST_AGENT).input("请分析客户偏好季度汇总报告").sessionId("sess-1")
                .traceId("trace-1").build());

        assertEquals(AgentStatus.COMPLETED, result.status());
        assertEquals(2, seen.size());
        for (ModelRequest request : seen) {
            assertTrue(request.systemPrompt().contains("你是测试助手"));
            assertTrue(request.systemPrompt().contains(MemoryInjectionMiddleware.PROFILE_HEADER));
            assertTrue(request.systemPrompt().contains("租户A画像：客户偏好稳健型产品与季度复盘"));
            assertFalse(request.systemPrompt().contains("租户B画像"));

            List<AgentMessage> memoryMessages = request.messages().stream()
                    .filter(m -> "system".equals(m.role())
                            && m.content().startsWith(MemoryInjectionMiddleware.MEMORY_HEADER))
                    .toList();
            assertEquals(1, memoryMessages.size(), "每轮模型请求只应注入一条记忆上下文");
            assertEquals("system", request.messages().get(0).role());
            assertTrue(request.messages().get(0).content().startsWith(MemoryInjectionMiddleware.MEMORY_HEADER));
            String injected = memoryMessages.get(0).content();
            assertTrue(injected.contains("租户A专属客户偏好季度汇总报告"));
            assertFalse(injected.contains("租户A机密成本底线"), "超出默认 INTERNAL 密级的记忆不可注入");
            assertFalse(injected.contains("租户B专属客户偏好"), "其他租户记忆不可注入");
            assertFalse(injected.contains("租户B机密成本底线"));
        }
        ModelRequest second = seen.get(1);
        assertTrue(second.messages().stream()
                .anyMatch(m -> "user".equals(m.role()) && m.content().contains("请分析客户偏好季度汇总报告")));
        assertTrue(second.messages().stream()
                .anyMatch(m -> "tool".equals(m.role()) && m.content().contains("evidence_search")));
    }

    @Test
    void memoriesFromOtherTenantAndAboveClassificationAreNotInjected() {
        // 租户 B 执行：只注入租户 B 的画像与 INTERNAL 记忆
        List<ModelRequest> seenB = new CopyOnWriteArrayList<>();
        AgentModel modelB = request -> {
            seenB.add(request);
            return ModelReply.text("租户B完成", 1, 1);
        };
        AgentResult resultB = loop(modelB, new MemoryInjectionMiddleware(memoryService, retrievalService))
                .execute(AgentRequest.builder().tenantId(TENANT_B).userId("u-2").agentId(TEST_AGENT)
                        .input("请分析客户偏好季度汇总报告").sessionId("sess-2").traceId("trace-2").build());

        assertEquals(AgentStatus.COMPLETED, resultB.status());
        assertEquals(1, seenB.size());
        ModelRequest requestB = seenB.get(0);
        assertTrue(requestB.systemPrompt().contains("租户B画像"));
        assertFalse(requestB.systemPrompt().contains("租户A画像"));
        String injectedB = firstMemoryContext(requestB);
        assertTrue(injectedB.contains("租户B专属客户偏好季度汇总报告"));
        assertFalse(injectedB.contains("租户B机密成本底线"));
        assertFalse(injectedB.contains("租户A专属客户偏好"));
        assertFalse(injectedB.contains("租户A机密成本底线"));

        // 显式放宽密级上限后 CONFIDENTIAL 可注入，但仍不跨租户
        List<ModelRequest> seenConfidential = new CopyOnWriteArrayList<>();
        AgentModel confidentialModel = request -> {
            seenConfidential.add(request);
            return ModelReply.text("完成", 1, 1);
        };
        MemoryInjectionMiddleware confidentialMiddleware = new MemoryInjectionMiddleware(
                memoryService, retrievalService, MemoryClassification.CONFIDENTIAL, 5);
        AgentResult confidentialResult = loop(confidentialModel, confidentialMiddleware)
                .execute(AgentRequest.builder().tenantId(TENANT_A).userId("u-1").agentId(TEST_AGENT)
                        .input("租户A机密成本底线一百万元").sessionId("sess-3").traceId("trace-3").build());

        assertEquals(AgentStatus.COMPLETED, confidentialResult.status());
        String injectedA = firstMemoryContext(seenConfidential.get(0));
        assertTrue(injectedA.contains("租户A机密成本底线一百万元"));
        assertFalse(injectedA.contains("租户B机密成本底线"));
    }

    @Test
    void middlewareSkipsInjectionWhenNoMemoriesOrContextAlreadyInjected() {
        MemoryInjectionMiddleware middleware = new MemoryInjectionMiddleware(memoryService, retrievalService);

        // 无记忆租户不追加上下文消息
        ModelRequest emptyTenantRequest = new ModelRequest("test-model", "你是测试助手",
                List.of(AgentMessage.user("任何查询")), List.of(), "trace", "exec", TEST_AGENT,
                "tenant-empty", "u-9", "sales");
        ModelRequest unchanged = middleware.onModelCall(emptyTenantRequest);
        assertEquals(1, unchanged.messages().size());
        assertEquals("user", unchanged.messages().get(0).role());

        // 已注入过记忆上下文的请求不会重复注入
        ModelRequest request = new ModelRequest("test-model", "你是测试助手",
                List.of(AgentMessage.user("客户偏好季度汇总报告")), List.of(), "trace", "exec", TEST_AGENT,
                TENANT_A, "u-1", "sales");
        ModelRequest first = middleware.onModelCall(request);
        assertEquals(2, first.messages().size());
        assertTrue(first.messages().get(0).content().startsWith(MemoryInjectionMiddleware.MEMORY_HEADER));
        ModelRequest second = middleware.onModelCall(first);
        assertEquals(2, second.messages().size());
    }

    // ------------------------------------------------------------------ helpers

    private AgentLoop loop(AgentModel model, MemoryInjectionMiddleware memoryInjectionMiddleware) {
        RetryPolicy policy = RetryPolicy.fixed(3, 0);
        MiddlewareChain chain = new MiddlewareChain()
                .add(memoryInjectionMiddleware)
                .add(new ToolGovernanceMiddleware(tools, policy));
        return new AgentLoop(catalog, model, tools, chain, events, policy);
    }

    private void atomic(String tenant, String domain, String type, String classification, String content) {
        memoryService.saveAtomic(MemoryWriteRequest.builder()
                .tenantId(tenant).domain(domain).type(type).classification(classification)
                .content(content).confidence(0.9d).source("test").build());
    }

    private static String firstMemoryContext(ModelRequest request) {
        return request.messages().stream()
                .filter(m -> "system".equals(m.role())
                        && m.content().startsWith(MemoryInjectionMiddleware.MEMORY_HEADER))
                .findFirst().orElseThrow().content();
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
}
