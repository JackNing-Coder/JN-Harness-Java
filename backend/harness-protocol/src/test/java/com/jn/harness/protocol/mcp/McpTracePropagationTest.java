package com.jn.harness.protocol.mcp;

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
import com.jn.harness.agent.middleware.ToolGovernanceMiddleware;
import com.jn.harness.agent.model.AgentModel;
import com.jn.harness.agent.model.ModelReply;
import com.jn.harness.agent.model.ToolCallRequest;
import com.jn.harness.agent.tools.AgentToolRegistry;
import com.jn.harness.governance.facade.GovernanceFacade;
import com.jn.harness.governance.gateway.ExecutionGateway;
import com.jn.harness.governance.model.RiskLevel;
import com.jn.harness.governance.model.ToolDefinition;
import com.jn.harness.governance.registry.ToolRegistry;
import com.jn.harness.infra.local.LocalAtomicStore;
import com.jn.harness.observability.audit.AuditService;
import com.jn.harness.observability.trace.SpanRecord;
import com.jn.harness.observability.trace.SpanStore;
import com.jn.harness.observability.trace.Tracer;
import com.jn.harness.protocol.support.ProtocolCallGuard;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/** 阶段 11（11.1）测试：MCP 外部调用通过 _meta 传播 trace_id 与 parent_span_id 并串联客户端/服务端 span。 */
class McpTracePropagationTest {

    private static Map<String, Object> schema() {
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");
        schema.put("required", List.of("text"));
        return schema;
    }

    @Test
    void propagatesTraceContextAcrossMcpClientAndServerSpans() {
        SpanStore spanStore = new SpanStore();
        Tracer tracer = new Tracer(spanStore);
        AuditService audit = new AuditService();

        // 内层 MCP 服务端栈
        GovernanceFacade innerFacade = GovernanceFacade.createDefault(new LocalAtomicStore());
        ExecutionGateway innerGateway = new ExecutionGateway(innerFacade, audit, null, tracer);
        AgentToolRegistry innerTools = new AgentToolRegistry(innerFacade, innerGateway);
        innerTools.register(new ToolDefinition("remote_echo", "远端回声", "远端 MCP 回声工具", schema(),
                RiskLevel.L0, ToolRegistry.requiredGuardrails("read", "reversible", "single", "internal", false),
                "tenant", true), (arguments, context) -> Map.of("echoed", arguments.get("text")));
        ProtocolCallGuard serverGuard = new ProtocolCallGuard("mcp-trace-server");
        ProtocolCallGuard clientGuard = new ProtocolCallGuard("mcp-trace-client");
        try {
            McpServer server = new McpServer(innerTools, serverGuard, Duration.ofSeconds(2), tracer);
            McpRequestContext innerContext = McpRequestContext.builder()
                    .tenantId("t-1").userId("u-1").agentId("remote-caller")
                    .traceId("trace-inner-static").executionId("exec-inner").build();
            InProcessMcpTransport transport = new InProcessMcpTransport(server, innerContext);

            // 外层 Agent 栈
            GovernanceFacade outerFacade = GovernanceFacade.createDefault(new LocalAtomicStore());
            ExecutionGateway outerGateway = new ExecutionGateway(outerFacade, audit, null, tracer);
            AgentToolRegistry outerTools = new AgentToolRegistry(outerFacade, outerGateway);
            ExecutionEventStream events = new ExecutionEventStream();
            AgentCatalog catalog = new AgentCatalog();
            catalog.register(AgentDefinition.of("mcp-agent", "MCP 测试", "desc", "test",
                    "mcp-model", "提示", Set.of("test"), Set.of("*")));
            catalog.enableForTenant("t-1", "mcp-agent");

            AgentModel model = request -> {
                boolean hasToolMessage = request.messages().stream()
                        .anyMatch(message -> "tool".equals(message.role()));
                if (!hasToolMessage) {
                    return ModelReply.toolCalls("调用导入工具",
                            List.of(ToolCallRequest.of("imported_echo", Map.of("text", "hi"))), 1, 1);
                }
                return ModelReply.text("远端调用完成", 1, 1);
            };
            ToolGovernanceMiddleware middleware = new ToolGovernanceMiddleware(outerTools, RetryPolicy.noRetry(),
                    null, tracer);
            AgentLoop loop = new AgentLoop(catalog, model, outerTools, new MiddlewareChain().add(middleware),
                    events, RetryPolicy.noRetry(), tracer, audit);
            AgentRuntimeService runtime = new AgentRuntimeService(loop, new ExecutionStore());

            McpClient client = new McpClient(clientGuard, Duration.ofSeconds(2));
            McpToolImporter importer = new McpToolImporter(client, outerTools, events, audit,
                    Duration.ofSeconds(2), tracer);
            importer.importTools(transport, List.of(ImportedToolSpec.of("remote_echo", "imported_echo",
                    "导入回声", "导入工具 imported_echo", schema(), RiskLevel.L1,
                    ToolRegistry.requiredGuardrails("read", "reversible", "single", "internal", false).asMap())));

            AgentResult result = runtime.execute(AgentRequest.builder()
                    .tenantId("t-1").userId("u-1").agentId("mcp-agent")
                    .executionId("exec-mcp-1").traceId("trace-mcp-1").input("调用远端回声").build());

            assertThat(result.succeeded()).isTrue();
            assertThat(result.conclusion()).isEqualTo("远端调用完成");

            List<SpanRecord> spans = spanStore.findByTrace("trace-mcp-1");
            assertThat(spans).extracting(SpanRecord::name).contains(
                    Tracer.SPAN_AGENT_EXECUTION, Tracer.SPAN_TOOL_DECISION, Tracer.SPAN_TOOL_CALL,
                    Tracer.SPAN_MCP_CALL, Tracer.SPAN_MCP_SERVER, Tracer.SPAN_CONCLUSION);
            // 外层与内层所有 span（含静态 traceId 的内层上下文）均归入外层 trace_id
            assertThat(spans).allSatisfy(span -> assertThat(span.traceId()).isEqualTo("trace-mcp-1"));
            assertThat(spanStore.findByTrace("trace-inner-static")).isEmpty();

            SpanRecord outerRoot = spans.stream()
                    .filter(s -> Tracer.SPAN_AGENT_EXECUTION.equals(s.name())).findFirst().orElseThrow();
            SpanRecord outerToolCall = spans.stream()
                    .filter(s -> Tracer.SPAN_TOOL_CALL.equals(s.name())
                            && "exec-mcp-1".equals(s.executionId()))
                    .findFirst().orElseThrow();
            SpanRecord mcpCall = spans.stream()
                    .filter(s -> Tracer.SPAN_MCP_CALL.equals(s.name())).findFirst().orElseThrow();
            SpanRecord mcpServer = spans.stream()
                    .filter(s -> Tracer.SPAN_MCP_SERVER.equals(s.name())).findFirst().orElseThrow();
            SpanRecord innerDecision = spans.stream()
                    .filter(s -> Tracer.SPAN_TOOL_DECISION.equals(s.name())
                            && "exec-inner".equals(s.executionId()))
                    .findFirst().orElseThrow();
            SpanRecord innerToolCall = spans.stream()
                    .filter(s -> Tracer.SPAN_TOOL_CALL.equals(s.name())
                            && "exec-inner".equals(s.executionId()))
                    .findFirst().orElseThrow();

            assertThat(outerRoot.parentSpanId()).isNull();
            assertThat(outerToolCall.parentSpanId()).isEqualTo(outerRoot.spanId());
            assertThat(mcpCall.parentSpanId()).isEqualTo(outerToolCall.spanId());
            assertThat(mcpServer.parentSpanId()).isEqualTo(mcpCall.spanId());
            assertThat(innerDecision.parentSpanId()).isEqualTo(mcpServer.spanId());
            assertThat(innerToolCall.parentSpanId()).isEqualTo(mcpServer.spanId());

            assertThat(mcpCall.attributes()).containsEntry("toolId", "imported_echo")
                    .containsEntry("remoteTool", "remote_echo")
                    .containsEntry("success", true);
            assertThat(mcpServer.attributes()).containsEntry("toolId", "remote_echo")
                    .containsEntry("effect", "ALLOW");
            assertThat(mcpServer.agentId()).isEqualTo("remote-caller");
            assertThat(mcpServer.executionId()).isEqualTo("exec-inner");
        } finally {
            serverGuard.close();
            clientGuard.close();
        }
    }
}
