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
import com.jn.harness.agent.middleware.SkillInjectionMiddleware;
import com.jn.harness.agent.middleware.ToolGovernanceMiddleware;
import com.jn.harness.agent.model.AgentMessage;
import com.jn.harness.agent.model.AgentModel;
import com.jn.harness.agent.model.ModelReply;
import com.jn.harness.agent.model.ModelRequest;
import com.jn.harness.agent.model.ToolCallRequest;
import com.jn.harness.agent.tools.AgentToolRegistry;
import com.jn.harness.common.util.JsonUtils;
import com.jn.harness.governance.facade.GovernanceFacade;
import com.jn.harness.governance.gateway.ExecutionGateway;
import com.jn.harness.governance.model.Guardrails;
import com.jn.harness.governance.model.RiskLevel;
import com.jn.harness.governance.model.ToolDefinition;
import com.jn.harness.infra.local.LocalAtomicStore;
import com.jn.harness.skill.registry.SkillRegistry;
import com.jn.harness.skill.service.SkillAccessService;
import com.jn.harness.skill.service.SkillInjectionService;
import com.jn.harness.skill.snapshot.ExecutionSkillStateRegistry;
import com.jn.harness.skill.snapshot.SkillSnapshot;
import com.jn.harness.skill.snapshot.SkillSnapshotManager;
import com.jn.harness.skill.tools.SkillToolCall;
import com.jn.harness.skill.tools.SkillToolCatalog;
import com.jn.harness.skill.tools.SkillToolDefinition;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 阶段 7（7.3/7.4）技能注入中间件与 Agent Loop 集成测试：
 * 覆盖执行前技能描述注入系统提示词、read_skill/search_skill 工具在循环内可用、
 * 跨域技能读取被拒绝、以及进行中执行钉住旧快照不出现混合版本。
 */
class SkillInjectionMiddlewareTest {

    private static final String TENANT = "tenant-a";
    private static final String TEST_AGENT = "skill-sales-agent";
    private static final String SALES_DOMAIN = "sales-followup";
    private static final String PLAYBOOK_ID = "sales-playbook";
    private static final String PLAYBOOK_V1 = "v1 完整内容：先确认预算再推荐方案";
    private static final String PLAYBOOK_V2 = "v2 完整内容：全新跟进流程";
    private static final Instant NOW = Instant.parse("2026-03-10T10:00:00Z");
    private static final Clock FIXED_CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);

    private AgentToolRegistry tools;
    private ExecutionEventStream events;
    private AgentCatalog catalog;
    private SkillRegistry registry;
    private SkillSnapshotManager snapshotManager;
    private ExecutionSkillStateRegistry executionStates;
    private SkillAccessService accessService;
    private SkillInjectionService injectionService;
    private SkillInjectionMiddleware middleware;

    @BeforeEach
    void setUp() {
        GovernanceFacade facade = GovernanceFacade.createDefault(new LocalAtomicStore());
        ExecutionGateway gateway = new ExecutionGateway(facade);
        tools = new AgentToolRegistry(facade, gateway);
        events = new ExecutionEventStream();
        catalog = new AgentCatalog();
        catalog.register(new AgentDefinition(TEST_AGENT, "技能注入测试 Agent", "执行前技能注入验证",
                "sales-followup", "test-model", "你是销售助手", Set.of(SALES_DOMAIN), Set.of("*"),
                4, 8000, Duration.ofSeconds(5)));
        catalog.enableForTenant(TENANT, TEST_AGENT);

        registry = new SkillRegistry();
        registry.publish(PLAYBOOK_ID, "销售跟进手册", "客户跟进策略与话术", SALES_DOMAIN, PLAYBOOK_V1);
        registry.publish("eval-internal", "测评内部手册", "测评域敏感规则", "evaluation", "测评域机密内容不得跨域");
        registry.publish("vip-playbook", "大客户手册", "大客户专属策略", SALES_DOMAIN, "vip 完整内容",
                Set.of("skill:vip"));
        snapshotManager = new SkillSnapshotManager(registry, FIXED_CLOCK);
        executionStates = new ExecutionSkillStateRegistry();
        accessService = new SkillAccessService(snapshotManager, executionStates);
        injectionService = new SkillInjectionService(accessService, 1600, FIXED_CLOCK);
        middleware = new SkillInjectionMiddleware(injectionService, executionStates, snapshotManager);

        SkillToolCatalog skillToolCatalog = new SkillToolCatalog(accessService);
        for (SkillToolDefinition definition : skillToolCatalog.definitions()) {
            ToolDefinition governanceDefinition = new ToolDefinition(
                    definition.toolId(), definition.name(), definition.description(), definition.inputSchema(),
                    RiskLevel.valueOf(definition.riskLevel().name()), Guardrails.of(definition.guardrails()),
                    definition.resourceScope(), true);
            String toolId = definition.toolId();
            tools.register(governanceDefinition, (arguments, context) -> {
                Set<String> allowedDomains = catalog.get(context.agentId())
                        .map(AgentDefinition::skillDomains).orElse(Set.of());
                SkillToolCall call = SkillToolCall.builder()
                        .tenantId(context.tenantId()).userId(context.userId()).agentId(context.agentId())
                        .allowedDomains(allowedDomains).permissions(Set.of()).explicitSkillIds(Set.of())
                        .executionId(context.executionId()).traceId(context.traceId()).build();
                return skillToolCatalog.execute(toolId, arguments, call);
            });
        }
    }

    @Test
    void injectsVisibleSkillDescriptionsAndKeepsOtherDomainsAndPermissionsHidden() {
        List<ModelRequest> seen = new CopyOnWriteArrayList<>();
        AgentModel model = request -> {
            seen.add(request);
            return ModelReply.text("已了解可用技能", 1, 1);
        };

        AgentResult result = loop(model).execute(request(Set.of(), "请帮我安排客户跟进"));

        assertEquals(AgentStatus.COMPLETED, result.status());
        assertEquals(1, seen.size());
        String systemPrompt = seen.get(0).systemPrompt();
        assertTrue(systemPrompt.contains("你是销售助手"));
        assertTrue(systemPrompt.contains(SkillInjectionService.HEADER));
        assertTrue(systemPrompt.contains(SkillInjectionService.USAGE_HINT));
        assertTrue(systemPrompt.contains(
                "- [sales-playbook@v1] 销售跟进手册：客户跟进策略与话术（业务域: sales-followup）"), systemPrompt);
        assertFalse(systemPrompt.contains("eval-internal"));
        assertFalse(systemPrompt.contains("测评域机密内容不得跨域"));
        assertFalse(systemPrompt.contains("vip-playbook"), "权限不足的技能不应注入");
        assertFalse(systemPrompt.contains("大客户手册"));
        assertFalse(systemPrompt.contains(PLAYBOOK_V1), "注入片段只包含描述，不包含完整内容");
        assertEquals(0, executionStates.activeCount(), "执行结束后应释放执行快照绑定");

        // 主体具备 skill:vip 后大客户技能可注入，但跨域技能仍不可见
        List<ModelRequest> privileged = new CopyOnWriteArrayList<>();
        AgentModel privilegedModel = request -> {
            privileged.add(request);
            return ModelReply.text("具备权限", 1, 1);
        };
        AgentResult privilegedResult = loop(privilegedModel).execute(request(Set.of("skill:vip"), "请安排大客户跟进"));
        assertEquals(AgentStatus.COMPLETED, privilegedResult.status());
        String privilegedPrompt = privileged.get(0).systemPrompt();
        assertTrue(privilegedPrompt.contains(
                "- [vip-playbook@v1] 大客户手册：大客户专属策略（业务域: sales-followup）"), privilegedPrompt);
        assertTrue(privilegedPrompt.contains("- [sales-playbook@v1] 销售跟进手册"));
        assertFalse(privilegedPrompt.contains("eval-internal"));
        assertEquals(0, executionStates.activeCount());
    }

    @Test
    void readSkillAndSearchSkillToolsRunInsideLoopAndRejectCrossDomainRead() {
        List<ModelRequest> seen = new CopyOnWriteArrayList<>();
        AtomicInteger calls = new AtomicInteger();
        AgentModel model = request -> {
            seen.add(request);
            if (calls.incrementAndGet() == 1) {
                return ModelReply.toolCalls("先读取并检索技能",
                        List.of(ToolCallRequest.of("read_skill", Map.of("skillId", PLAYBOOK_ID)),
                                ToolCallRequest.of("search_skill", Map.of("keyword", "跟进")),
                                ToolCallRequest.of("read_skill", Map.of("skillId", "eval-internal"))), 1, 1);
            }
            return ModelReply.text("已依据技能完成跟进方案", 1, 1);
        };

        AgentResult result = loop(model).execute(request(Set.of(), "请生成客户跟进方案"));

        assertEquals(AgentStatus.COMPLETED, result.status());
        assertEquals(2, seen.size());
        for (ModelRequest req : seen) {
            assertTrue(req.systemPrompt().contains("- [sales-playbook@v1]"));
            assertFalse(req.systemPrompt().contains("eval-internal"));
        }
        List<AgentMessage> toolMessages = seen.get(1).messages().stream()
                .filter(m -> "tool".equals(m.role())).toList();
        assertEquals(3, toolMessages.size());

        String readMessage = toolMessages.get(0).content();
        assertTrue(readMessage.startsWith("[read_skill] "), readMessage);
        assertTrue(readMessage.contains(PLAYBOOK_V1), "read_skill 应返回技能完整内容");
        assertTrue(readMessage.contains("\"skillId\":\"sales-playbook\""), readMessage);
        assertTrue(readMessage.contains("\"version\":1"), readMessage);

        String searchMessage = toolMessages.get(1).content();
        assertTrue(searchMessage.startsWith("[search_skill] "), searchMessage);
        Map<String, Object> searchPayload = JsonUtils.toMap(searchMessage.substring("[search_skill] ".length()));
        assertEquals(1, searchPayload.get("count"));
        assertEquals(List.of(PLAYBOOK_ID), skillIdsOf(searchPayload));
        assertFalse(skillsOf(searchPayload).get(0).containsKey("content"), "检索工具只返回技能摘要");

        String deniedMessage = toolMessages.get(2).content();
        assertTrue(deniedMessage.startsWith("[read_skill] ERROR[NOT_FOUND] "), deniedMessage);
        assertFalse(deniedMessage.contains("测评域机密内容不得跨域"));
        assertEquals(0, executionStates.activeCount());
    }

    @Test
    void inFlightExecutionStaysOnPinnedSkillVersionWhileNewExecutionUsesRefreshedVersion() {
        List<ModelRequest> seen = new CopyOnWriteArrayList<>();
        AtomicInteger calls = new AtomicInteger();
        AgentModel model = request -> {
            seen.add(request);
            if (calls.incrementAndGet() == 1) {
                // 模拟执行进行中发布新版本并刷新技能快照
                registry.publish(PLAYBOOK_ID, "销售跟进手册", "新版客户跟进策略", SALES_DOMAIN, PLAYBOOK_V2);
                SkillSnapshot refreshed = snapshotManager.refresh();
                assertEquals(2L, refreshed.generation());
                return ModelReply.toolCalls("读取当前技能版本",
                        List.of(ToolCallRequest.of("read_skill", Map.of("skillId", PLAYBOOK_ID))), 1, 1);
            }
            return ModelReply.text("执行完成", 1, 1);
        };

        AgentResult inFlight = loop(model).execute(request(Set.of(), "执行中发布新版本"));

        assertEquals(AgentStatus.COMPLETED, inFlight.status());
        assertEquals(2, seen.size());
        for (ModelRequest req : seen) {
            assertTrue(req.systemPrompt().contains("- [sales-playbook@v1]"));
            assertFalse(req.systemPrompt().contains("@v2"), "进行中的执行不应出现新版本");
        }
        String readMessage = seen.get(1).messages().stream()
                .filter(m -> "tool".equals(m.role())).findFirst().orElseThrow().content();
        assertTrue(readMessage.contains(PLAYBOOK_V1), readMessage);
        assertFalse(readMessage.contains(PLAYBOOK_V2));
        assertEquals(0, executionStates.activeCount(), "执行结束后应释放执行快照绑定");

        // 刷新后的新执行使用新快照与新版本内容
        List<ModelRequest> nextSeen = new CopyOnWriteArrayList<>();
        AtomicInteger nextCalls = new AtomicInteger();
        AgentModel nextModel = request -> {
            nextSeen.add(request);
            if (nextCalls.incrementAndGet() == 1) {
                return ModelReply.toolCalls("读取新版技能",
                        List.of(ToolCallRequest.of("read_skill", Map.of("skillId", PLAYBOOK_ID))), 1, 1);
            }
            return ModelReply.text("新执行完成", 1, 1);
        };
        AgentResult next = loop(nextModel).execute(request(Set.of(), "新执行读取新版技能"));

        assertEquals(AgentStatus.COMPLETED, next.status());
        String nextPrompt = nextSeen.get(0).systemPrompt();
        assertTrue(nextPrompt.contains("- [sales-playbook@v2]"), nextPrompt);
        assertTrue(nextPrompt.contains("新版客户跟进策略"), nextPrompt);
        assertFalse(nextPrompt.contains("@v1"), nextPrompt);
        String nextRead = nextSeen.get(1).messages().stream()
                .filter(m -> "tool".equals(m.role())).findFirst().orElseThrow().content();
        assertTrue(nextRead.contains(PLAYBOOK_V2), nextRead);
        assertTrue(nextRead.contains("\"version\":2"), nextRead);
        assertFalse(nextRead.contains(PLAYBOOK_V1));
    }

    // ------------------------------------------------------------------ helpers

    private AgentLoop loop(AgentModel model) {
        RetryPolicy policy = RetryPolicy.fixed(3, 0);
        MiddlewareChain chain = new MiddlewareChain()
                .add(middleware)
                .add(new ToolGovernanceMiddleware(tools, policy));
        return new AgentLoop(catalog, model, tools, chain, events, policy);
    }

    private static AgentRequest request(Set<String> permissions, String input) {
        return AgentRequest.builder().tenantId(TENANT).userId("u-1").agentId(TEST_AGENT)
                .input(input).sessionId("sess-1").traceId("trace-1").permissions(permissions).build();
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> skillsOf(Map<String, Object> searchPayload) {
        return (List<Map<String, Object>>) searchPayload.get("skills");
    }

    private static List<Object> skillIdsOf(Map<String, Object> searchPayload) {
        return skillsOf(searchPayload).stream().map(item -> item.get("skillId")).toList();
    }
}
