package com.jn.harness.protocol;

import com.jn.harness.agent.tools.AgentToolRegistry;
import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.error.HarnessException;
import com.jn.harness.common.util.JsonUtils;
import com.jn.harness.governance.facade.GovernanceFacade;
import com.jn.harness.governance.gateway.ExecutionGateway;
import com.jn.harness.governance.model.RiskLevel;
import com.jn.harness.governance.model.ToolDefinition;
import com.jn.harness.governance.registry.ToolRegistry;
import com.jn.harness.infra.local.LocalAtomicStore;
import com.jn.harness.protocol.mcp.McpClient;
import com.jn.harness.protocol.mcp.McpClientTransport;
import com.jn.harness.protocol.mcp.McpErrorCodes;
import com.jn.harness.protocol.mcp.McpRemoteToolResult;
import com.jn.harness.protocol.mcp.McpRequestContext;
import com.jn.harness.protocol.mcp.McpServer;
import com.jn.harness.protocol.support.ProtocolCallGuard;
import com.jn.harness.protocol.support.ProtocolTimeoutConfig;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 协议统一超时与错误隔离测试：协议调用守护、超时配置归一化、MCP 服务端/客户端超时与协议错误互不影响后续调用。 */
class ProtocolTimeoutIsolationTest {

    @Test
    void protocolCallGuardEnforcesTimeoutAndIsolatesErrors() throws Exception {
        try (ProtocolCallGuard guard = new ProtocolCallGuard("guard-test")) {
            long startNanos = System.nanoTime();
            assertThatThrownBy(() -> guard.call("MCP", "slow-op", Duration.ofMillis(100), () -> {
                Thread.sleep(500);
                return "late";
            })).isInstanceOf(HarnessException.class).satisfies(ex -> {
                HarnessException harness = (HarnessException) ex;
                assertThat(harness.errorCode()).isEqualTo(ErrorCode.TIMEOUT);
                assertThat(harness.getMessage()).contains("协议调用超时").contains("slow-op");
                assertThat(harness.detail("protocol")).contains("MCP");
                assertThat(harness.detail("operation")).contains("slow-op");
                assertThat(((Number) harness.details().get("timeoutMillis")).longValue()).isEqualTo(100L);
            });
            assertThat(Duration.ofNanos(System.nanoTime() - startNanos)).isLessThan(Duration.ofMillis(450));

            // 超时后守护线程池仍可继续执行后续调用
            assertThat(guard.call("MCP", "fast-op", Duration.ofMillis(500), () -> "ok")).isEqualTo("ok");

            assertThatThrownBy(() -> guard.call("MCP", "noop", Duration.ofMillis(100), null))
                    .isInstanceOf(HarnessException.class)
                    .satisfies(ex -> {
                        HarnessException harness = (HarnessException) ex;
                        assertThat(harness.errorCode()).isEqualTo(ErrorCode.VALIDATION_ERROR);
                        assertThat(harness.getMessage()).isEqualTo("协议调用动作不能为空");
                    });

            // 业务 HarnessException 原样透传
            assertThatThrownBy(() -> guard.call("MCP", "deny-op", Duration.ofMillis(500), () -> {
                throw new HarnessException(ErrorCode.FORBIDDEN, "业务拒绝", Map.of("k", "v"));
            })).isInstanceOf(HarnessException.class).satisfies(ex -> {
                HarnessException harness = (HarnessException) ex;
                assertThat(harness.errorCode()).isEqualTo(ErrorCode.FORBIDDEN);
                assertThat(harness.getMessage()).isEqualTo("业务拒绝");
                assertThat(harness.detail("k")).contains("v");
            });

            // 非业务异常包装为协议错误并保留原因信息
            assertThatThrownBy(() -> guard.call("MCP", "boom-op", Duration.ofMillis(500), () -> {
                throw new IllegalStateException("boom");
            })).isInstanceOf(HarnessException.class).satisfies(ex -> {
                HarnessException harness = (HarnessException) ex;
                assertThat(harness.errorCode()).isEqualTo(ErrorCode.PROTOCOL_ERROR);
                assertThat(harness.getMessage()).contains("协议调用失败").contains("boom-op").contains("boom");
                assertThat(harness.detail("protocol")).contains("MCP");
                assertThat(harness.detail("operation")).contains("boom-op");
                assertThat(harness.detail("cause")).contains("IllegalStateException");
                assertThat(harness.detail("causeMessage")).contains("boom");
            });

            // 协议名与操作名为空时归一化为占位值；超时为 null/零时使用默认值
            assertThatThrownBy(() -> guard.call(null, " ", Duration.ofMillis(80), () -> {
                Thread.sleep(500);
                return "late";
            })).isInstanceOf(HarnessException.class).satisfies(ex -> {
                HarnessException harness = (HarnessException) ex;
                assertThat(harness.errorCode()).isEqualTo(ErrorCode.TIMEOUT);
                assertThat(harness.getMessage()).contains("UNKNOWN 协议调用超时(80ms): unknown");
                assertThat(harness.detail("protocol")).contains("UNKNOWN");
                assertThat(harness.detail("operation")).contains("unknown");
                assertThat(((Number) harness.details().get("timeoutMillis")).longValue()).isEqualTo(80L);
            });
            assertThat(guard.call("MCP", "default-timeout", Duration.ZERO, () -> "zero-ok"))
                    .isEqualTo("zero-ok");
        }
    }

    @Test
    void protocolTimeoutConfigNormalizesDefaultsAndOverrides() {
        ProtocolTimeoutConfig defaults = ProtocolTimeoutConfig.defaults();
        assertThat(defaults.mcpTimeout()).isEqualTo(Duration.ofSeconds(5));
        assertThat(defaults.a2aTimeout()).isEqualTo(Duration.ofSeconds(240));
        assertThat(defaults.aguiTimeout()).isEqualTo(Duration.ofSeconds(5));
        assertThat(defaults.approvalWaitTimeout()).isEqualTo(Duration.ofSeconds(30));

        ProtocolTimeoutConfig custom = ProtocolTimeoutConfig.of(100, 200, 300, 400);
        assertThat(custom.mcpTimeout()).isEqualTo(Duration.ofMillis(100));
        assertThat(custom.a2aTimeout()).isEqualTo(Duration.ofMillis(200));
        assertThat(custom.aguiTimeout()).isEqualTo(Duration.ofMillis(300));
        assertThat(custom.approvalWaitTimeout()).isEqualTo(Duration.ofMillis(400));

        ProtocolTimeoutConfig mcpOverridden = defaults.withMcpTimeout(Duration.ofMillis(111));
        assertThat(mcpOverridden.mcpTimeout()).isEqualTo(Duration.ofMillis(111));
        assertThat(mcpOverridden.a2aTimeout()).isEqualTo(defaults.a2aTimeout());
        assertThat(mcpOverridden.approvalWaitTimeout()).isEqualTo(defaults.approvalWaitTimeout());

        ProtocolTimeoutConfig a2aOverridden = defaults.withA2aTimeout(Duration.ofMillis(222));
        assertThat(a2aOverridden.a2aTimeout()).isEqualTo(Duration.ofMillis(222));
        assertThat(a2aOverridden.mcpTimeout()).isEqualTo(defaults.mcpTimeout());

        ProtocolTimeoutConfig aguiOverridden = defaults.withAguiTimeout(Duration.ofMillis(333));
        assertThat(aguiOverridden.aguiTimeout()).isEqualTo(Duration.ofMillis(333));
        assertThat(aguiOverridden.a2aTimeout()).isEqualTo(defaults.a2aTimeout());

        ProtocolTimeoutConfig approvalOverridden = defaults.withApprovalWaitTimeout(Duration.ofMillis(444));
        assertThat(approvalOverridden.approvalWaitTimeout()).isEqualTo(Duration.ofMillis(444));
        assertThat(approvalOverridden.aguiTimeout()).isEqualTo(defaults.aguiTimeout());

        // null / 零 / 负值均回退到默认值
        ProtocolTimeoutConfig normalized = new ProtocolTimeoutConfig(null, Duration.ZERO,
                Duration.ofMillis(-1), null);
        assertThat(normalized).isEqualTo(ProtocolTimeoutConfig.defaults());
    }

    @Test
    @SuppressWarnings("unchecked")
    void mcpServerTimeoutIsolatedAndSubsequentRequestsSucceed() {
        GovernanceFacade facade = GovernanceFacade.createDefault(new LocalAtomicStore());
        ExecutionGateway gateway = new ExecutionGateway(facade);
        AgentToolRegistry tools = new AgentToolRegistry(facade, gateway);
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");
        tools.register(new ToolDefinition("slow_tool", "慢工具", "慢工具", schema, RiskLevel.L0,
                ToolRegistry.requiredGuardrails("read", "reversible", "single", "internal", false),
                "tenant", true), (arguments, context) -> {
            try {
                Thread.sleep(600);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                throw new RuntimeException("slow interrupted");
            }
            return "late";
        });
        tools.register(new ToolDefinition("fast_tool", "快工具", "快工具", schema, RiskLevel.L0,
                ToolRegistry.requiredGuardrails("read", "reversible", "single", "internal", false),
                "tenant", true), (arguments, context) -> "fast");

        McpRequestContext ctx = McpRequestContext.builder()
                .tenantId("t-1").userId("u-1").agentId("mcp-test")
                .traceId("trace-t").executionId("exec-t").build();
        try (ProtocolCallGuard guard = new ProtocolCallGuard("mcp-timeout")) {
            McpServer server = new McpServer(tools, guard, Duration.ofMillis(120));

            Map<String, Object> slowResponse = server.handleJson(callJson("mcp-1", "slow_tool", Map.of()), ctx);
            Map<String, Object> error = (Map<String, Object>) slowResponse.get("error");
            assertThat(((Number) error.get("code")).intValue()).isEqualTo(McpErrorCodes.TIMEOUT);
            assertThat((String) error.get("message")).contains("协议调用超时").contains("tools/call:slow_tool");
            Map<String, Object> data = (Map<String, Object>) error.get("data");
            assertThat(data.get("harnessErrorCode")).isEqualTo("TIMEOUT");
            assertThat(data.get("harnessCode")).isEqualTo(ErrorCode.TIMEOUT.code());
            assertThat(data.get("toolId")).isEqualTo("slow_tool");
            assertThat(data.get("operation")).isEqualTo("tools/call:slow_tool");
            assertThat(((Number) data.get("timeoutMillis")).longValue()).isEqualTo(120L);

            // 超时错误隔离：同一服务后续 ping 与快速工具调用正常
            Map<String, Object> ping = server.handleJson(pingJson("mcp-2"), ctx);
            assertThat(ping).doesNotContainKey("error");
            assertThat(ping.get("result")).isInstanceOf(Map.class);

            Map<String, Object> fastResponse = server.handleJson(callJson("mcp-3", "fast_tool", Map.of()), ctx);
            assertThat(fastResponse).doesNotContainKey("error");
            Map<String, Object> result = (Map<String, Object>) fastResponse.get("result");
            assertThat(result.get("isError")).isEqualTo(false);
            assertThat(result.get("riskLevel")).isEqualTo("L0");
            assertThat(result).doesNotContainKey("structuredContent");
            List<Map<String, Object>> content = (List<Map<String, Object>>) result.get("content");
            assertThat(content).hasSize(1);
            assertThat(content.get(0).get("type")).isEqualTo("text");
            assertThat(content.get(0).get("text")).isEqualTo("fast");

            Map<String, Object> parseError = server.handleJson("not-json", ctx);
            Map<String, Object> parseErrorBody = (Map<String, Object>) parseError.get("error");
            assertThat(((Number) parseErrorBody.get("code")).intValue()).isEqualTo(McpErrorCodes.PARSE_ERROR);
            assertThat(server.handleJson(pingJson("mcp-4"), ctx)).doesNotContainKey("error");
        }
    }

    @Test
    void mcpClientTimeoutThrowsAndRemoteErrorsReturnFailedResults() throws Exception {
        try (ProtocolCallGuard guard = new ProtocolCallGuard("client-test")) {
            McpClient client = new McpClient(guard, Duration.ofMillis(100));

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
            long startNanos = System.nanoTime();
            assertThatThrownBy(() -> client.callTool(slowTransport, "remote_tool", Map.of()))
                    .isInstanceOf(HarnessException.class)
                    .satisfies(ex -> {
                        HarnessException harness = (HarnessException) ex;
                        assertThat(harness.errorCode()).isEqualTo(ErrorCode.TIMEOUT);
                        assertThat(harness.getMessage()).contains("tools/call:remote_tool");
                    });
            assertThat(Duration.ofNanos(System.nanoTime() - startNanos)).isLessThan(Duration.ofMillis(450));

            McpClientTransport fastTransport = json -> JsonUtils.toJson(Map.of("jsonrpc", "2.0", "id", "mcp-1",
                    "result", Map.of("content", List.of(Map.of("type", "text", "text", "ok")), "isError", false)));
            McpRemoteToolResult ok = client.callTool(fastTransport, "remote_tool", Map.of());
            assertThat(ok.success()).isTrue();
            assertThat(ok.text()).isEqualTo("ok");
            assertThat(ok.errorCode()).isNull();

            McpClientTransport invalidTransport = json -> "not-json";
            McpRemoteToolResult invalid = client.callTool(invalidTransport, "remote_tool", Map.of());
            assertThat(invalid.success()).isFalse();
            assertThat(invalid.errorCode()).isEqualTo("PROTOCOL_ERROR");
            assertThat(invalid.message()).contains("MCP 响应解析失败");

            McpClientTransport errorTransport = json -> JsonUtils.toJson(Map.of("jsonrpc", "2.0", "id", "mcp-1",
                    "error", Map.of("code", -32001, "message", "拒绝")));
            McpRemoteToolResult remoteError = client.callTool(errorTransport, "remote_tool", Map.of());
            assertThat(remoteError.success()).isFalse();
            assertThat(remoteError.errorCode()).isEqualTo("MCP_ERROR_-32001");
            assertThat(remoteError.message()).isEqualTo("拒绝");
            assertThat(remoteError.text()).isNull();

            assertThatThrownBy(() -> client.listTools(errorTransport))
                    .isInstanceOf(HarnessException.class)
                    .satisfies(ex -> {
                        HarnessException harness = (HarnessException) ex;
                        assertThat(harness.errorCode()).isEqualTo(ErrorCode.PROTOCOL_ERROR);
                        assertThat(harness.detail("operation")).contains("tools/list");
                        assertThat(((Number) harness.details().get("remoteCode")).intValue()).isEqualTo(-32001);
                    });
        }
    }

    private static String callJson(String id, String name, Map<String, Object> arguments) {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("name", name);
        params.put("arguments", arguments);
        Map<String, Object> request = new LinkedHashMap<>();
        request.put("jsonrpc", "2.0");
        request.put("id", id);
        request.put("method", "tools/call");
        request.put("params", params);
        return JsonUtils.toJson(request);
    }

    private static String pingJson(String id) {
        Map<String, Object> request = new LinkedHashMap<>();
        request.put("jsonrpc", "2.0");
        request.put("id", id);
        request.put("method", "ping");
        return JsonUtils.toJson(request);
    }
}
