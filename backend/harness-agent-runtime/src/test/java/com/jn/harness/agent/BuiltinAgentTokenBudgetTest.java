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
import com.jn.harness.agent.middleware.ToolGovernanceMiddleware;
import com.jn.harness.agent.model.AgentModel;
import com.jn.harness.agent.model.ModelReply;
import com.jn.harness.agent.model.ToolCallRequest;
import com.jn.harness.agent.tools.AgentToolRegistry;
import com.jn.harness.common.event.AgentEvent;
import com.jn.harness.common.event.AgentEventType;
import com.jn.harness.governance.facade.GovernanceFacade;
import com.jn.harness.governance.gateway.ExecutionGateway;
import com.jn.harness.governance.model.RiskLevel;
import com.jn.harness.governance.model.ToolDefinition;
import com.jn.harness.governance.registry.ToolRegistry;
import com.jn.harness.infra.local.LocalAtomicStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * F-17 内置 Agent 默认执行约束回归测试：真实模型携带工具声明与多轮观察时，
 * 单轮输入可达数千 token、单次调用约数秒，内置 Agent 默认预算与超时必须覆盖多轮工具调用闭环直至输出结论；
 * 同时请求体显式指定的 tokenBudget 仍优先于内置默认值。
 */
class BuiltinAgentTokenBudgetTest {

    private static final String TENANT = "t-f17";
    private static final String AGENT_ID = AgentCatalog.REPORT_GEN;

    private AgentCatalog catalog;
    private AgentToolRegistry tools;
    private ExecutionEventStream events;

    @BeforeEach
    void setUp() {
        GovernanceFacade facade = GovernanceFacade.createDefault(new LocalAtomicStore());
        tools = new AgentToolRegistry(facade, new ExecutionGateway(facade));
        events = new ExecutionEventStream();
        catalog = AgentCatalog.withBuiltins();
        catalog.enableForTenant(TENANT, AGENT_ID);
        tools.register(toolDef("evidence_search", RiskLevel.L0, "query"), (args, ctx) -> {
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("summary", "命中证据: " + args.get("query"));
            result.put("evidence", List.of("doc-1#p1"));
            return result;
        });
        tools.register(toolDef("report_generate", RiskLevel.L0, "topic"), (args, ctx) -> {
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("reportId", "rpt-1");
            result.put("topic", args.get("topic"));
            return result;
        });
    }

    @Test
    void builtinReportGenCompletesRealModelStyleToolLoopWithoutOverridingBudget() {
        AtomicInteger calls = new AtomicInteger();
        AgentModel model = req -> {
            int n = calls.incrementAndGet();
            if (n == 1) {
                return ModelReply.toolCalls("先检索回款风险证据",
                        List.of(ToolCallRequest.of("evidence_search", Map.of("query", "华东区回款风险"))),
                        2200, 200);
            }
            if (n == 2) {
                assertEquals(3, req.messages().size(), "第二轮回放 assistant.tool_calls 与 tool 观察");
                return ModelReply.toolCalls("再生成季度经营报告",
                        List.of(ToolCallRequest.of("report_generate", Map.of("topic", "季度经营报告"))),
                        2600, 180);
            }
            assertEquals(5, req.messages().size(), "第三轮回放两轮工具往返消息");
            return ModelReply.text("季度经营报告：华东区存在回款风险，建议提前催收并加强回款跟踪。", 2800, 320);
        };

        // 不显式指定 tokenBudget：使用内置 report-gen 默认预算；
        // 两轮工具往返累计 5180 tokens，旧默认 4096 会在第二轮后以 BUDGET_EXHAUSTED 终止
        AgentResult result = loop(model).execute(request(null));

        assertEquals(AgentStatus.COMPLETED, result.status());
        assertTrue(result.succeeded());
        assertEquals(3, result.iterations());
        assertEquals(8300, result.totalTokens());
        assertTrue(result.conclusion().contains("季度经营报告"));
        List<AgentEventType> types = result.events().stream().map(AgentEvent::type).toList();
        assertTrue(types.contains(AgentEventType.TOOL_CALL));
        assertTrue(types.contains(AgentEventType.TOOL_RESULT));
        assertTrue(types.contains(AgentEventType.CONCLUSION));
        assertFalse(types.contains(AgentEventType.ERROR));
        assertEquals(2, types.stream().filter(t -> t == AgentEventType.TOOL_CALL).count());
        assertEquals(2, types.stream().filter(t -> t == AgentEventType.TOOL_RESULT).count());

        AgentDefinition definition = catalog.require(TENANT, AGENT_ID);
        assertTrue(definition.tokenBudget() >= 8300, "内置默认预算应覆盖真实模型多轮工具闭环");
        assertTrue(definition.timeout().getSeconds() >= 120, "内置默认超时应覆盖真实模型多轮工具往返耗时");
    }

    @Test
    void explicitRequestTokenBudgetStillOverridesBuiltinDefault() {
        AtomicInteger calls = new AtomicInteger();
        AgentModel model = req -> {
            int n = calls.incrementAndGet();
            if (n == 1) {
                return ModelReply.toolCalls("先检索回款风险证据",
                        List.of(ToolCallRequest.of("evidence_search", Map.of("query", "华东区回款风险"))),
                        2200, 200);
            }
            return ModelReply.toolCalls("再生成季度经营报告",
                    List.of(ToolCallRequest.of("report_generate", Map.of("topic", "季度经营报告"))),
                    2600, 180);
        };

        AgentResult result = loop(model).execute(request(4096));

        assertEquals(AgentStatus.BUDGET_EXHAUSTED, result.status());
        assertEquals("BUDGET_EXHAUSTED", result.errorCode());
        assertEquals(2, result.iterations());
        assertEquals(5180, result.totalTokens());
        assertTrue(result.terminationReason().contains("4096"));
        List<AgentEventType> types = result.events().stream().map(AgentEvent::type).toList();
        assertFalse(types.contains(AgentEventType.CONCLUSION), "预算耗尽时不得发出 CONCLUSION 事件");
    }

    private AgentLoop loop(AgentModel model) {
        MiddlewareChain chain = new MiddlewareChain()
                .add(new ToolGovernanceMiddleware(tools, RetryPolicy.fixed(1, 0)));
        return new AgentLoop(catalog, model, tools, chain, events, RetryPolicy.fixed(1, 0));
    }

    private static AgentRequest request(Integer tokenBudget) {
        AgentRequest.Builder builder = AgentRequest.builder()
                .tenantId(TENANT).userId("u-f17").agentId(AGENT_ID)
                .executionId("exec-f17-" + (tokenBudget == null ? "default" : tokenBudget))
                .traceId("trace-f17-" + (tokenBudget == null ? "default" : tokenBudget))
                .input("生成季度经营报告并识别华东区回款风险");
        if (tokenBudget != null) {
            builder.tokenBudget(tokenBudget);
        }
        return builder.build();
    }

    private static ToolDefinition toolDef(String id, RiskLevel risk, String... required) {
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");
        if (required.length > 0) {
            schema.put("required", List.of(required));
        }
        return new ToolDefinition(id, id, "测试工具 " + id, schema, risk,
                ToolRegistry.requiredGuardrails("read", "reversible", "single", "internal", false),
                "tenant", true);
    }
}
