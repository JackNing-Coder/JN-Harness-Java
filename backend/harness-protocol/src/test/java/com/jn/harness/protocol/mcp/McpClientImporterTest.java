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
import com.jn.harness.common.context.ExecutionContext;
import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.error.HarnessException;
import com.jn.harness.common.event.AgentEvent;
import com.jn.harness.common.event.AgentEventType;
import com.jn.harness.common.util.JsonUtils;
import com.jn.harness.governance.facade.GovernanceFacade;
import com.jn.harness.governance.gateway.ExecutionGateway;
import com.jn.harness.governance.model.RiskLevel;
import com.jn.harness.governance.model.ToolDefinition;
import com.jn.harness.governance.registry.ToolRegistry;
import com.jn.harness.infra.local.LocalAtomicStore;
import com.jn.harness.observability.audit.AuditRecord;
import com.jn.harness.observability.audit.AuditService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** MCP Client 与工具导入器测试：远端发现、显式风险与护栏校验、外部失败/超时包装为观察结果不影响 Agent。 */
class McpClientImporterTest {

    private McpServer innerServer;
    private McpRequestContext innerContext;
    private McpClientTransport realTransport;
    private McpClient client;

    @BeforeEach
    void setUpInnerMcpServer() {
        GovernanceFacade facade = GovernanceFacade.createDefault(new LocalAtomicStore());
        ExecutionGateway gateway = new ExecutionGateway(facade);
        AgentToolRegistry tools = new AgentToolRegistry(facade, gateway);
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");
        schema.put("required", List.of("text"));
        tools.register(new ToolDefinition("remote_echo", "远端回声", "远端 MCP 回声工具", schema,
                RiskLevel.L0, ToolRegistry.requiredGuardrails("read", "reversible", "single", "internal", false),
                "tenant", true), (arguments, context) -> Map.of("echoed", arguments.get("text")));
        innerServer = new McpServer(tools);
        innerContext = McpRequestContext.builder()
                .tenantId("t-1").userId("u-1").agentId("remote-caller")
                .traceId("trace-inner").executionId("exec-inner").build();
        realTransport = new InProcessMcpTransport(innerServer, innerContext);
        client = new McpClient();
    }

    private static final class OuterStack {
        final AgentToolRegistry tools;
        final ExecutionEventStream events;
        final AuditService audit;
        final AgentRuntimeService runtime;
        final McpToolImporter importer;

        OuterStack(AgentModel model, Duration callTimeout) {
            GovernanceFacade facade = GovernanceFacade.createDefault(new LocalAtomicStore());
            ExecutionGateway gateway = new ExecutionGateway(facade);
            tools = new AgentToolRegistry(facade, gateway);
            events = new ExecutionEventStream();
            audit = new AuditService();
            AgentCatalog catalog = new AgentCatalog();
            catalog.register(AgentDefinition.of("mcp-agent", "MCP 测试", "desc", "test",
                    "mcp-model", "提示", Set.of("test"), Set.of("*")));
            catalog.enableForTenant("t-1", "mcp-agent");
            ToolGovernanceMiddleware middleware = new ToolGovernanceMiddleware(tools, RetryPolicy.noRetry());
            AgentLoop loop = new AgentLoop(catalog, model, tools, new MiddlewareChain().add(middleware),
                    events, RetryPolicy.noRetry());
            runtime = new AgentRuntimeService(loop, new ExecutionStore());
            importer = new McpToolImporter(new McpClient(), tools, events, audit, callTimeout);
        }
    }

    private static Map<String, String> validGuardrails() {
        return ToolRegistry.requiredGuardrails("read", "reversible", "single", "internal", false).asMap();
    }

    private static Map<String, Object> schema(String field) {
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");
        if (field != null) {
            schema.put("required", List.of(field));
        }
        return schema;
    }

    private static ImportedToolSpec spec(String remoteTool, String toolId, String name, RiskLevel risk,
                                         Map<String, Object> schema) {
        return ImportedToolSpec.of(remoteTool, toolId, name, "导入工具 " + toolId, schema, risk, validGuardrails());
    }

    private static AgentModel toolThenTextModel(String toolId, Map<String, Object> arguments, String finalText) {
        return request -> {
            boolean hasToolMessage = request.messages().stream()
                    .anyMatch(message -> "tool".equals(message.role()));
            if (!hasToolMessage) {
                return ModelReply.toolCalls("调用工具 " + toolId,
                        List.of(ToolCallRequest.of(toolId, arguments)), 1, 1);
            }
            return ModelReply.text(finalText, 1, 1);
        };
    }

    private static AgentRequest agentRequest(String executionId, String traceId, String input) {
        return AgentRequest.builder()
                .tenantId("t-1").userId("u-1").agentId("mcp-agent")
                .executionId(executionId).traceId(traceId).input(input)
                .build();
    }

    private static Map<String, Object> toolResultData(ExecutionEventStream events, String executionId) {
        return events.history(executionId).stream()
                .filter(event -> event.type() == AgentEventType.TOOL_RESULT)
                .map(AgentEvent::payload)
                .findFirst()
                .orElseThrow();
    }

    @Test
    void discoversRemoteToolsThroughMcpClient() {
        List<McpRemoteTool> remoteTools = client.listTools(realTransport);
        assertThat(remoteTools).hasSize(1);
        McpRemoteTool remote = remoteTools.get(0);
        assertThat(remote.name()).isEqualTo("remote_echo");
        assertThat(remote.title()).isEqualTo("远端回声");
        assertThat(remote.description()).isEqualTo("远端 MCP 回声工具");
        assertThat(remote.inputSchema()).containsEntry("type", "object");
        assertThat(remote.inputSchema().get("required")).isEqualTo(List.of("text"));
    }

    @Test
    void importsExternalToolWithRiskAndGuardrailsAndInvokesIt() {
        OuterStack outer = new OuterStack(toolThenTextModel("imported_echo", Map.of("text", "hi"), "已完成远端工具调用"),
                Duration.ofSeconds(2));
        List<ToolDefinition> registered = outer.importer.importTools(realTransport,
                List.of(spec("remote_echo", "imported_echo", "导入回声", RiskLevel.L1, schema("text"))));
        assertThat(registered).hasSize(1);
        ToolDefinition definition = registered.get(0);
        assertThat(definition.toolId()).isEqualTo("imported_echo");
        assertThat(definition.riskLevel()).isEqualTo(RiskLevel.L1);
        assertThat(definition.enabled()).isTrue();
        assertThat(outer.tools.find("imported_echo")).isPresent();
        assertThat(outer.tools.find("imported_echo").orElseThrow().definition().guardrails()
                .missingRequiredFields()).isEmpty();

        AgentResult result = outer.runtime.execute(agentRequest("exec-import-1", "trace-import", "调用远端回声"));
        assertThat(result.succeeded()).isTrue();
        assertThat(result.conclusion()).isEqualTo("已完成远端工具调用");

        Map<String, Object> toolResult = toolResultData(outer.events, "exec-import-1");
        assertThat(toolResult.get("success")).isEqualTo(true);
        String content = (String) toolResult.get("content");
        assertThat(content).contains("\"success\":true")
                .contains("\"source\":\"MCP_CLIENT\"")
                .contains("\"echoed\":\"hi\"");
        @SuppressWarnings("unchecked")
        Map<String, Object> metadata = (Map<String, Object>) toolResult.get("metadata");
        assertThat(metadata.get("effect")).isEqualTo("ALLOW");
        assertThat(metadata.get("riskLevel")).isEqualTo("L1");
        assertThat((String) metadata.get("credentialJti")).isNotBlank();
    }

    @Test
    void rejectsImportSpecsMissingRiskOrGuardrails() {
        OuterStack outer = new OuterStack(request -> ModelReply.text("ok", 1, 1), Duration.ofSeconds(2));

        ImportedToolSpec noRisk = new ImportedToolSpec("remote_echo", "bad_no_risk", "n", "d",
                schema(null), null, validGuardrails(), "tenant");
        assertThatThrownBy(() -> outer.importer.importTools(realTransport, List.of(noRisk)))
                .isInstanceOf(HarnessException.class)
                .satisfies(ex -> {
                    HarnessException harness = (HarnessException) ex;
                    assertThat(harness.errorCode()).isEqualTo(ErrorCode.VALIDATION_ERROR);
                    assertThat(harness.detail("toolId")).contains("bad_no_risk");
                });
        assertThat(outer.tools.isRegistered("bad_no_risk")).isFalse();

        ImportedToolSpec partialGuardrails = new ImportedToolSpec("remote_echo", "bad_guard", "n", "d",
                schema(null), RiskLevel.L1, Map.of("side_effect", "read"), "tenant");
        assertThatThrownBy(() -> outer.importer.importTools(realTransport, List.of(partialGuardrails)))
                .isInstanceOf(HarnessException.class)
                .satisfies(ex -> {
                    HarnessException harness = (HarnessException) ex;
                    assertThat(harness.errorCode()).isEqualTo(ErrorCode.VALIDATION_ERROR);
                    assertThat(harness.detail("toolId")).contains("bad_guard");
                    assertThat(harness.details().get("missingFields")).isInstanceOf(List.class);
                    assertThat((List<?>) harness.details().get("missingFields")).isNotEmpty();
                });
        assertThat(outer.tools.isRegistered("bad_guard")).isFalse();

        ImportedToolSpec noRemote = new ImportedToolSpec(" ", "no_remote", "n", "d",
                schema(null), RiskLevel.L1, validGuardrails(), "tenant");
        assertThatThrownBy(() -> outer.importer.importTools(realTransport, List.of(noRemote)))
                .isInstanceOf(HarnessException.class)
                .satisfies(ex -> {
                    HarnessException harness = (HarnessException) ex;
                    assertThat(harness.errorCode()).isEqualTo(ErrorCode.VALIDATION_ERROR);
                    assertThat(harness.detail("toolId")).contains("no_remote");
                });

        ImportedToolSpec valid = spec("remote_echo", "imported_valid", "导入回声", RiskLevel.L1, schema(null));
        assertValidation(() -> outer.importer.importTools(null, List.of(valid)));
        assertValidation(() -> outer.importer.importTools(realTransport, List.of()));
        assertValidation(() -> outer.importer.importTools(realTransport, null));
        assertValidation(() -> outer.importer.importTools(realTransport,
                Arrays.asList((ImportedToolSpec) null)));
        assertValidation(() -> outer.importer.importToolsForTenant(" ", realTransport, List.of(valid)));
        assertValidation(() -> new McpToolImporter(null, outer.tools));
        assertValidation(() -> new McpToolImporter(client, null));
    }

    @Test
    void registersL3AsPlanOnlyAndSupportsTenantScope() {
        OuterStack outer = new OuterStack(request -> ModelReply.text("ok", 1, 1), Duration.ofSeconds(2));
        outer.importer.importTools(realTransport,
                List.of(spec("remote_echo", "imported_l3", "高危导入工具", RiskLevel.L3, schema(null))));
        assertThat(outer.tools.isPlanOnly("imported_l3")).isTrue();
        assertThat(outer.tools.currentDefinition("imported_l3")).isEmpty();
        ExecutionContext tenant1 = ExecutionContext.builder()
                .tenantId("t-1").userId("u-1").agentId("mcp-agent").build();
        assertThat(outer.tools.visibleDescriptors(tenant1, Set.of("*")))
                .extracting(descriptor -> descriptor.toolId())
                .doesNotContain("imported_l3");

        outer.importer.importToolsForTenant("t-2", realTransport,
                List.of(spec("remote_echo", "imported_t2", "租户工具", RiskLevel.L1, schema(null))));
        assertThat(outer.tools.find("imported_t2")).isPresent();
        assertThat(outer.tools.find("imported_t2").orElseThrow().tenantId()).isEqualTo("t-2");
        assertThat(outer.tools.visibleDescriptors(tenant1, Set.of("*")))
                .extracting(descriptor -> descriptor.toolId())
                .doesNotContain("imported_t2");
    }

    @Test
    void wrapsRemoteFailureAsObservationAndRecordsEventsAndAudit() {
        McpClientTransport failureTransport = json -> JsonUtils.toJson(Map.of(
                "jsonrpc", "2.0",
                "id", "mcp-1",
                "error", Map.of("code", -32001, "message", "远端拒绝",
                        "data", Map.of("harnessErrorCode", "FORBIDDEN"))));
        OuterStack outer = new OuterStack(
                toolThenTextModel("imported_fail", Map.of(), "已完成失败处理"), Duration.ofSeconds(2));
        outer.importer.importTools(failureTransport,
                List.of(spec("remote_echo", "imported_fail", "失败导入工具", RiskLevel.L1, schema(null))));

        AgentResult result = outer.runtime.execute(agentRequest("exec-mcp-fail", "trace-fail", "触发失败"));
        assertThat(result.succeeded()).isTrue();
        assertThat(result.conclusion()).isEqualTo("已完成失败处理");

        Map<String, Object> toolResult = toolResultData(outer.events, "exec-mcp-fail");
        assertThat(toolResult.get("success")).isEqualTo(true);
        String content = (String) toolResult.get("content");
        assertThat(content).contains("\"success\":false")
                .contains("\"source\":\"MCP_CLIENT\"")
                .contains("\"errorCode\":\"FORBIDDEN\"")
                .contains("\"message\":\"远端拒绝\"");

        List<AgentEvent> errorEvents = outer.events.history("exec-mcp-fail").stream()
                .filter(event -> event.type() == AgentEventType.ERROR)
                .toList();
        assertThat(errorEvents).hasSize(1);
        Map<String, Object> payload = errorEvents.get(0).payload();
        assertThat(payload.get("stage")).isEqualTo("MCP_CLIENT");
        assertThat(payload.get("toolId")).isEqualTo("imported_fail");
        assertThat(payload.get("remoteTool")).isEqualTo("remote_echo");
        assertThat(payload.get("errorCode")).isEqualTo("FORBIDDEN");
        assertThat(payload.get("message")).isEqualTo("远端拒绝");

        List<AuditRecord> records = outer.audit.findByCategory(McpToolImporter.CATEGORY_MCP_CLIENT_FAILURE);
        assertThat(records).isNotEmpty();
        AuditRecord record = records.get(records.size() - 1);
        assertThat(record.executionId()).isEqualTo("exec-mcp-fail");
        assertThat(record.detail()).containsEntry("toolId", "imported_fail")
                .containsEntry("remoteTool", "remote_echo")
                .containsEntry("errorCode", "FORBIDDEN")
                .containsEntry("executionId", "exec-mcp-fail");
    }

    @Test
    void wrapsRemoteTimeoutAsObservationWithoutBlockingAgent() {
        McpClientTransport slowTransport = json -> {
            try {
                Thread.sleep(500);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                throw new RuntimeException("slow interrupted");
            }
            return JsonUtils.toJson(Map.of("jsonrpc", "2.0", "id", "mcp-1",
                    "result", Map.of("content", List.of(Map.of("type", "text", "text", "late")),
                            "isError", false)));
        };
        OuterStack outer = new OuterStack(
                toolThenTextModel("imported_slow", Map.of(), "已完成超时处理"), Duration.ofMillis(100));
        outer.importer.importTools(slowTransport,
                List.of(spec("remote_echo", "imported_slow", "超时导入工具", RiskLevel.L1, schema(null))));

        AgentResult result = outer.runtime.execute(agentRequest("exec-mcp-timeout", "trace-timeout", "触发超时"));
        assertThat(result.succeeded()).isTrue();
        assertThat(result.conclusion()).isEqualTo("已完成超时处理");

        Map<String, Object> toolResult = toolResultData(outer.events, "exec-mcp-timeout");
        assertThat(toolResult.get("success")).isEqualTo(true);
        String content = (String) toolResult.get("content");
        assertThat(content).contains("\"success\":false")
                .contains("\"source\":\"MCP_CLIENT\"")
                .contains("\"errorCode\":\"TIMEOUT\"");

        List<AgentEvent> errorEvents = outer.events.history("exec-mcp-timeout").stream()
                .filter(event -> event.type() == AgentEventType.ERROR)
                .toList();
        assertThat(errorEvents).hasSize(1);
        assertThat(errorEvents.get(0).payload().get("stage")).isEqualTo("MCP_CLIENT");
        assertThat(errorEvents.get(0).payload().get("errorCode")).isEqualTo("TIMEOUT");

        List<AuditRecord> records = outer.audit.findByCategory(McpToolImporter.CATEGORY_MCP_CLIENT_FAILURE);
        assertThat(records).anySatisfy(record -> {
            assertThat(record.executionId()).isEqualTo("exec-mcp-timeout");
            assertThat(record.detail()).containsEntry("errorCode", "TIMEOUT");
        });
    }

    private static void assertValidation(ThrowingRunnable action) {
        assertThatThrownBy(action::run)
                .isInstanceOf(HarnessException.class)
                .satisfies(ex -> assertThat(((HarnessException) ex).errorCode()).isEqualTo(ErrorCode.VALIDATION_ERROR));
    }

    @FunctionalInterface
    private interface ThrowingRunnable {
        void run() throws Exception;
    }
}
