package com.jn.harness.app.runtime;

import com.fasterxml.jackson.databind.JsonNode;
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
import com.jn.harness.agent.model.AgentMessage;
import com.jn.harness.agent.model.ModelReply;
import com.jn.harness.agent.model.ModelRequest;
import com.jn.harness.agent.model.ToolCallRequest;
import com.jn.harness.agent.model.ToolDescriptor;
import com.jn.harness.agent.tools.AgentToolRegistry;
import com.jn.harness.common.event.AgentEvent;
import com.jn.harness.common.event.AgentEventType;
import com.jn.harness.common.util.JsonUtils;
import com.jn.harness.governance.facade.GovernanceFacade;
import com.jn.harness.governance.gateway.ExecutionGateway;
import com.jn.harness.governance.model.RiskLevel;
import com.jn.harness.governance.model.ToolDefinition;
import com.jn.harness.governance.registry.ToolRegistry;
import com.jn.harness.infra.local.LocalAtomicStore;
import com.jn.harness.llm.LlmGatewayService;
import com.jn.harness.llm.auth.VirtualKeyService;
import com.jn.harness.llm.cache.SemanticCache;
import com.jn.harness.llm.client.OpenAiCompatibleConfig;
import com.jn.harness.llm.client.OpenAiCompatibleModelClient;
import com.jn.harness.llm.metering.MeteringService;
import com.jn.harness.llm.quota.QuotaPolicy;
import com.jn.harness.llm.quota.QuotaService;
import com.jn.harness.llm.resilience.ResiliencePolicy;
import com.jn.harness.llm.resilience.ResilientModelInvoker;
import com.jn.harness.llm.routing.BackendEndpoint;
import com.jn.harness.llm.routing.LogicalModelDefinition;
import com.jn.harness.llm.routing.ModelProvider;
import com.jn.harness.llm.routing.ModelRegistry;
import com.jn.harness.llm.routing.ModelRouter;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * F-07 真实模型工具调用闭环回归测试：使用本地 mock 上游验证 OpenAI function calling 协议透传、
 * Agent 层工具声明与历史消息映射、上游 tool_calls 解析与名称兜底，以及 AgentLoop 经治理执行工具并回填观察的端到端流程。
 */
class GatewayAgentToolLoopTest {

    private static final String BACKEND_ID = "console-user-f07";
    private static final String LOGICAL_MODEL = "report-gen";
    private static final String TENANT = "tenant-f07";

    @Test
    void gatewayAgentModelForwardsToolsAndParsesUpstreamToolCalls() throws IOException {
        List<String> bodies = Collections.synchronizedList(new ArrayList<>());
        Map<String, Object> message = messageNode(null);
        message.put("reasoning_content", "先检索知识库中的证据");
        message.put("tool_calls", List.of(toolCallNode("call-upstream-1", "evidence_search",
                "{\"query\":\"华东区回款风险\"}")));
        HttpServer server = startServer(bodies, node -> response(node.path("model").asText("qwen4-max"),
                message, "tool_calls", 21, 9));
        try {
            GatewayAgentModel model = gatewayModel(baseUrl(server));
            List<ToolDescriptor> tools = List.of(
                    new ToolDescriptor("evidence_search", "证据检索", "检索知识库证据", querySchema(), RiskLevel.L0),
                    new ToolDescriptor("read_skill", "技能读取", "读取技能说明", Map.of(), RiskLevel.L0));
            List<AgentMessage> messages = List.of(
                    AgentMessage.user("生成季度经营报告并识别回款风险"),
                    AgentMessage.assistant("", List.of(new ToolCallRequest("call-prev-1", "evidence_search",
                            Map.of("query", "历史数据")))),
                    AgentMessage.toolResult("call-prev-1", "evidence_search", "命中 2 条历史证据"));
            ModelRequest request = new ModelRequest(LOGICAL_MODEL, "你是报告助手", messages, tools,
                    "trace-f07-1", "exec-f07-1", "report-gen", TENANT, "user-f07", "report");

            ModelReply reply = model.call(request);

            assertEquals(1, bodies.size());
            JsonNode payload = JsonUtils.mapper().readTree(bodies.get(0));
            JsonNode toolsNode = payload.path("tools");
            assertEquals(2, toolsNode.size(), "应向下游下发全部可见工具声明");
            assertEquals("function", toolsNode.get(0).path("type").asText());
            assertEquals("evidence_search", toolsNode.get(0).path("function").path("name").asText());
            assertEquals("检索知识库证据", toolsNode.get(0).path("function").path("description").asText());
            assertEquals("object", toolsNode.get(0).path("function").path("parameters").path("type").asText());
            assertEquals("query",
                    toolsNode.get(0).path("function").path("parameters").path("required").get(0).asText());
            assertEquals("read_skill", toolsNode.get(1).path("function").path("name").asText());

            JsonNode sent = payload.path("messages");
            assertEquals(4, sent.size());
            assertEquals("system", sent.get(0).path("role").asText());
            JsonNode assistant = sent.get(2);
            assertEquals("assistant", assistant.path("role").asText());
            assertEquals("call-prev-1", assistant.path("tool_calls").get(0).path("id").asText());
            assertEquals("function", assistant.path("tool_calls").get(0).path("type").asText());
            assertEquals("evidence_search",
                    assistant.path("tool_calls").get(0).path("function").path("name").asText());
            JsonNode priorArgs = JsonUtils.mapper().readTree(
                    assistant.path("tool_calls").get(0).path("function").path("arguments").asText());
            assertEquals("历史数据", priorArgs.path("query").asText());
            JsonNode toolMessage = sent.get(3);
            assertEquals("tool", toolMessage.path("role").asText());
            assertEquals("call-prev-1", toolMessage.path("tool_call_id").asText());
            assertTrue(toolMessage.path("content").asText().contains("命中 2 条历史证据"));

            assertEquals("", reply.content(), "上游 content 为 null 时应归一化为空字符串");
            assertTrue(reply.hasToolCalls());
            assertEquals("tool_calls", reply.finishReason());
            assertEquals(21, reply.inputTokens());
            assertEquals(9, reply.outputTokens());
            assertEquals(1, reply.toolCalls().size());
            ToolCallRequest toolCall = reply.toolCalls().get(0);
            assertEquals("call-upstream-1", toolCall.callId());
            assertEquals("evidence_search", toolCall.toolId());
            assertEquals("华东区回款风险", toolCall.arguments().get("query"));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void gatewayAgentModelResolvesUpstreamFunctionNameByToolName() throws IOException {
        List<String> bodies = Collections.synchronizedList(new ArrayList<>());
        Map<String, Object> message = messageNode(null);
        message.put("tool_calls", List.of(toolCallNode("call-name-1", "证据检索",
                "{\"query\":\"华东区回款风险\"}")));
        HttpServer server = startServer(bodies, node -> response(node.path("model").asText("qwen4-max"),
                message, "tool_calls", 8, 4));
        try {
            GatewayAgentModel model = gatewayModel(baseUrl(server));
            List<ToolDescriptor> tools = List.of(
                    new ToolDescriptor("evidence_search", "证据检索", "检索知识库证据", querySchema(), RiskLevel.L0));
            ModelRequest request = new ModelRequest(LOGICAL_MODEL, "", List.of(AgentMessage.user("检索")), tools,
                    "trace-f07-2", "exec-f07-2", "report-gen", TENANT, "user-f07", "report");

            ModelReply reply = model.call(request);

            assertEquals(1, reply.toolCalls().size());
            assertEquals("evidence_search", reply.toolCalls().get(0).toolId(),
                    "上游返回中文工具名时应按工具名称兜底映射回工具标识");
            assertEquals("call-name-1", reply.toolCalls().get(0).callId());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void agentLoopCompletesRealModelToolCallRoundTrip() throws IOException {
        List<String> bodies = Collections.synchronizedList(new ArrayList<>());
        HttpServer server = startServer(bodies, node -> {
            if (containsToolMessage(node)) {
                return response(node.path("model").asText("qwen4-max"),
                        messageNode("结论：华东区存在回款风险，建议提前催收。"), "stop", 15, 8);
            }
            Map<String, Object> toolMessage = messageNode(null);
            toolMessage.put("tool_calls", List.of(toolCallNode("call-loop-1", "evidence_search",
                    "{\"query\":\"华东区回款风险\"}")));
            return response(node.path("model").asText("qwen4-max"), toolMessage, "tool_calls", 11, 6);
        });
        try {
            GovernanceFacade facade = GovernanceFacade.createDefault(new LocalAtomicStore());
            ExecutionGateway executionGateway = new ExecutionGateway(facade);
            AgentToolRegistry toolRegistry = new AgentToolRegistry(facade, executionGateway);
            toolRegistry.register(toolDef("evidence_search", "证据检索", "检索知识库证据", RiskLevel.L0,
                    querySchema(), "read", "reversible", "single", "internal", false), (args, ctx) -> {
                Map<String, Object> result = new LinkedHashMap<>();
                result.put("summary", "命中证据: " + args.get("query"));
                result.put("evidence", List.of("doc-1#p1"));
                return result;
            });
            toolRegistry.register(toolDef("console_l3_wipe", "高危清库工具", "仅计划输出的 L3 工具",
                    RiskLevel.L3, querySchema(), "write", "irreversible", "cluster", "confidential", true),
                    (args, ctx) -> "不应执行");

            AgentCatalog catalog = new AgentCatalog();
            catalog.register(new AgentDefinition("f07-agent", "工具闭环测试 Agent", "真实协议工具调用闭环",
                    "test", LOGICAL_MODEL, "你是报告助手", Set.of("report"),
                    Set.of("evidence_search", "read_skill", "console_l3_wipe"), 4, 4096, Duration.ofSeconds(10)));
            catalog.enableForTenant(TENANT, "f07-agent");

            GatewayAgentModel model = gatewayModel(baseUrl(server));
            AgentLoop loop = new AgentLoop(catalog, model, toolRegistry,
                    new MiddlewareChain().add(new ToolGovernanceMiddleware(toolRegistry, RetryPolicy.fixed(3, 0))),
                    new ExecutionEventStream(), RetryPolicy.fixed(3, 0));
            AgentRequest request = AgentRequest.builder()
                    .tenantId(TENANT).userId("user-f07").agentId("f07-agent")
                    .executionId("exec-f07-loop").traceId("trace-f07-loop")
                    .input("生成季度经营报告并识别回款风险").build();

            AgentResult result = loop.execute(request);

            assertEquals(AgentStatus.COMPLETED, result.status());
            assertEquals(2, result.iterations());
            assertEquals("结论：华东区存在回款风险，建议提前催收。", result.conclusion());
            assertEquals(2, bodies.size(), "工具回合与结论回合各调用一次上游");

            JsonNode firstPayload = JsonUtils.mapper().readTree(bodies.get(0));
            JsonNode firstTools = firstPayload.path("tools");
            assertEquals(1, firstTools.size(), "仅应下发 VISIBILITY 裁剪后的可执行工具（不含 L3 与未注册工具）");
            assertEquals("evidence_search", firstTools.get(0).path("function").path("name").asText());

            JsonNode secondPayload = JsonUtils.mapper().readTree(bodies.get(1));
            JsonNode assistantMessage = null;
            JsonNode toolMessage = null;
            for (JsonNode item : secondPayload.path("messages")) {
                if ("assistant".equals(item.path("role").asText()) && item.has("tool_calls")) {
                    assistantMessage = item;
                }
                if ("tool".equals(item.path("role").asText())) {
                    toolMessage = item;
                }
            }
            assertNotNull(assistantMessage, "第二回合请求应携带 assistant.tool_calls");
            assertEquals("call-loop-1", assistantMessage.path("tool_calls").get(0).path("id").asText());
            assertEquals("evidence_search",
                    assistantMessage.path("tool_calls").get(0).path("function").path("name").asText());
            JsonNode argsNode = JsonUtils.mapper().readTree(
                    assistantMessage.path("tool_calls").get(0).path("function").path("arguments").asText());
            assertEquals("华东区回款风险", argsNode.path("query").asText());
            assertNotNull(toolMessage, "第二回合请求应携带 tool 角色观察消息");
            assertEquals("call-loop-1", toolMessage.path("tool_call_id").asText());
            assertTrue(toolMessage.path("content").asText().contains("华东区回款风险"));
            assertTrue(toolMessage.path("content").asText().contains("evidence_search"));

            List<AgentEventType> types = result.events().stream().map(AgentEvent::type).toList();
            assertTrue(types.contains(AgentEventType.PLANNING));
            assertTrue(types.contains(AgentEventType.MODEL_REQUEST));
            assertTrue(types.contains(AgentEventType.TOOL_CALL));
            assertTrue(types.contains(AgentEventType.TOOL_RESULT));
            assertTrue(types.contains(AgentEventType.EVIDENCE_REFERENCE));
            assertTrue(types.contains(AgentEventType.CONCLUSION));
            AgentEvent toolResult = result.events().stream()
                    .filter(e -> e.type() == AgentEventType.TOOL_RESULT).findFirst().orElseThrow();
            assertEquals(true, toolResult.payload().get("success"));
            assertEquals("call-loop-1", toolResult.payload().get("callId"));
            assertEquals("evidence_search", toolResult.payload().get("toolId"));
        } finally {
            server.stop(0);
        }
    }

    // ---------- F-16 输出预算与截断重试 ----------

    @Test
    void gatewayAgentModelUsesDefaultBudgetInsteadOfHardcoded1024() throws IOException {
        List<String> bodies = Collections.synchronizedList(new ArrayList<>());
        HttpServer server = startServer(bodies, node -> response(node.path("model").asText("qwen4-max"),
                messageNode("默认预算结论"), "stop", 9, 7));
        try {
            GatewayAgentModel model = gatewayModel(baseUrl(server));
            ModelRequest request = reportRequest("trace-f16-default", "exec-f16-default");

            ModelReply reply = model.call(request);

            assertEquals(1, bodies.size());
            JsonNode payload = JsonUtils.mapper().readTree(bodies.get(0));
            assertEquals(4096, payload.path("max_tokens").asInt(), "默认输出预算应去除硬编码 1024");
            assertEquals(0.7d, payload.path("temperature").asDouble(), 1e-9);
            assertEquals("默认预算结论", reply.content());
            assertEquals("stop", reply.finishReason());
            assertEquals(GatewayAgentModel.DEFAULT_MAX_TOKENS, model.maxTokens());
            assertEquals(GatewayAgentModel.DEFAULT_TEMPERATURE, model.temperature(), 1e-9);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void gatewayAgentModelEscalatesBudgetOnTruncatedReplyAndAccumulatesUsage() throws IOException {
        List<String> bodies = Collections.synchronizedList(new ArrayList<>());
        HttpServer server = startServer(bodies, node -> {
            if (bodies.size() == 1) {
                return response(node.path("model").asText("qwen4-max"), messageNode("被截断的部分内容"),
                        "length", 20, 1024);
            }
            return response(node.path("model").asText("qwen4-max"),
                    messageNode("完整结论：华东区回款风险可控"), "stop", 22, 512);
        });
        try {
            GatewayAgentModel model = gatewayModel(baseUrl(server), 4096, 0.4d, true);
            ModelRequest request = reportRequest("trace-f16-retry", "exec-f16-retry");

            ModelReply reply = model.call(request);

            assertEquals(2, bodies.size(), "上游截断时应翻倍输出预算重试一次（且截断响应不进入语义缓存）");
            JsonNode first = JsonUtils.mapper().readTree(bodies.get(0));
            assertEquals(4096, first.path("max_tokens").asInt());
            assertEquals(0.4d, first.path("temperature").asDouble(), 1e-9);
            JsonNode second = JsonUtils.mapper().readTree(bodies.get(1));
            assertEquals(8192, second.path("max_tokens").asInt(), "重试预算应翻倍");
            assertEquals("完整结论：华东区回款风险可控", reply.content());
            assertEquals("stop", reply.finishReason());
            assertEquals(42, reply.inputTokens(), "两次调用 token 用量应累计");
            assertEquals(1536, reply.outputTokens(), "两次调用 token 用量应累计");
            assertFalse(reply.hasToolCalls());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void gatewayAgentModelStopsEscalationAtCapWhenStillTruncated() throws IOException {
        List<String> bodies = Collections.synchronizedList(new ArrayList<>());
        HttpServer server = startServer(bodies, node -> response(node.path("model").asText("qwen4-max"),
                messageNode(""), "length", 10, 100));
        try {
            GatewayAgentModel model = gatewayModel(baseUrl(server), 12000, 0.7d, false);
            ModelRequest request = reportRequest("trace-f16-cap", "exec-f16-cap");

            ModelReply reply = model.call(request);

            assertEquals(2, bodies.size(), "截断重试最多一次");
            JsonNode first = JsonUtils.mapper().readTree(bodies.get(0));
            assertEquals(12000, first.path("max_tokens").asInt());
            JsonNode second = JsonUtils.mapper().readTree(bodies.get(1));
            assertEquals(GatewayAgentModel.MAX_RETRY_MAX_TOKENS, second.path("max_tokens").asInt(),
                    "重试预算不得超过上限");
            assertEquals("", reply.content());
            assertEquals("length", reply.finishReason(), "仍被截断时应如实透出 length 交由 AgentLoop 判定");
            assertEquals(20, reply.inputTokens());
            assertEquals(200, reply.outputTokens());
        } finally {
            server.stop(0);
        }
    }

    // ---------- helpers ----------

    private record GatewaySetup(VirtualKeyService keys, LlmGatewayService gateway) {
    }

    private static GatewayAgentModel gatewayModel(String baseUrl) {
        GatewaySetup setup = gatewaySetup(baseUrl, false);
        return new GatewayAgentModel(setup.gateway(), setup.keys());
    }

    private static GatewayAgentModel gatewayModel(String baseUrl, int maxTokens, double temperature,
                                                  boolean semanticCacheEnabled) {
        GatewaySetup setup = gatewaySetup(baseUrl, semanticCacheEnabled);
        return new GatewayAgentModel(setup.gateway(), setup.keys(), maxTokens, temperature);
    }

    private static GatewaySetup gatewaySetup(String baseUrl, boolean semanticCacheEnabled) {
        Clock clock = Clock.systemUTC();
        ModelRegistry registry = new ModelRegistry();
        registry.registerBackend(new BackendEndpoint(BACKEND_ID, ModelProvider.DEEPSEEK, baseUrl,
                "qwen4-max", "sk-test-f07", 0.0d, 0.0d));
        registry.registerLogicalModel(LogicalModelDefinition.of(LOGICAL_MODEL, BACKEND_ID)
                .withSemanticCacheEnabled(semanticCacheEnabled));
        ResilientModelInvoker invoker = new ResilientModelInvoker(ResiliencePolicy.defaults(), clock);
        invoker.registerClient(BACKEND_ID, new OpenAiCompatibleModelClient(
                new OpenAiCompatibleConfig(ModelProvider.DEEPSEEK, baseUrl, "sk-test-f07", "qwen4-max",
                        Duration.ofSeconds(5))));
        VirtualKeyService keys = new VirtualKeyService(clock);
        LlmGatewayService gateway = new LlmGatewayService(keys, registry, new ModelRouter(registry),
                new QuotaService(QuotaPolicy.DEFAULT, clock), new SemanticCache(), new MeteringService(clock),
                invoker);
        return new GatewaySetup(keys, gateway);
    }

    private static ModelRequest reportRequest(String traceId, String executionId) {
        return new ModelRequest(LOGICAL_MODEL, "你是报告助手", List.of(AgentMessage.user("生成季度经营报告")),
                List.of(), traceId, executionId, "report-gen", TENANT, "user-f16", "report");
    }

    private static HttpServer startServer(List<String> bodies, Function<JsonNode, Map<String, Object>> responder)
            throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(Executors.newCachedThreadPool(r -> {
            Thread thread = new Thread(r);
            thread.setDaemon(true);
            return thread;
        }));
        server.createContext("/v1/chat/completions", exchange -> {
            try {
                String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                JsonNode node = JsonUtils.mapper().readTree(body);
                bodies.add(body);
                byte[] bytes = JsonUtils.toJson(responder.apply(node)).getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, bytes.length);
                exchange.getResponseBody().write(bytes);
            } catch (IOException ignored) {
                // 客户端提前断开无需处理
            } finally {
                exchange.close();
            }
        });
        server.start();
        return server;
    }

    private static String baseUrl(HttpServer server) {
        return "http://127.0.0.1:" + server.getAddress().getPort() + "/v1";
    }

    private static Map<String, Object> response(String model, Map<String, Object> message,
                                                String finishReason, int promptTokens, int completionTokens) {
        Map<String, Object> choice = new LinkedHashMap<>();
        choice.put("index", 0);
        choice.put("message", message);
        choice.put("finish_reason", finishReason);
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("id", "chatcmpl-f07-loop");
        response.put("model", model);
        response.put("choices", List.of(choice));
        response.put("usage", Map.of("prompt_tokens", promptTokens, "completion_tokens", completionTokens,
                "total_tokens", promptTokens + completionTokens));
        return response;
    }

    private static Map<String, Object> messageNode(String content) {
        Map<String, Object> message = new LinkedHashMap<>();
        message.put("role", "assistant");
        message.put("content", content);
        return message;
    }

    private static boolean containsToolMessage(JsonNode payload) {
        for (JsonNode item : payload.path("messages")) {
            if ("tool".equals(item.path("role").asText())) {
                return true;
            }
        }
        return false;
    }

    private static Map<String, Object> toolCallNode(String id, String name, String arguments) {
        Map<String, Object> function = new LinkedHashMap<>();
        function.put("name", name);
        function.put("arguments", arguments);
        Map<String, Object> toolCall = new LinkedHashMap<>();
        toolCall.put("id", id);
        toolCall.put("type", "function");
        toolCall.put("function", function);
        return toolCall;
    }

    private static Map<String, Object> querySchema() {
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");
        schema.put("properties", Map.of("query", Map.of("type", "string")));
        schema.put("required", List.of("query"));
        return schema;
    }

    private static ToolDefinition toolDef(String toolId, String name, String description, RiskLevel risk,
                                          Map<String, Object> schema, String sideEffect, String reversibility,
                                          String blastRadius, String dataClass, boolean requiresTicket) {
        return new ToolDefinition(toolId, name, description, schema, risk,
                ToolRegistry.requiredGuardrails(sideEffect, reversibility, blastRadius, dataClass, requiresTicket),
                "tenant", true);
    }
}
