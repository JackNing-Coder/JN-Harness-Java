package com.jn.harness.protocol.mcp;

import com.jn.harness.agent.tools.AgentToolRegistry;
import com.jn.harness.common.context.ActorRole;
import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.error.HarnessException;
import com.jn.harness.common.util.JsonUtils;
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
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** MCP Server 测试：工具发现可见性裁剪、调用复用治理鉴权与风险属性、标准错误返回与协议错误隔离。 */
class McpServerTest {

    private GovernanceFacade facade;
    private AgentToolRegistry tools;
    private McpServer server;
    private final AtomicInteger echoCalls = new AtomicInteger();
    private final AtomicInteger refundCalls = new AtomicInteger();

    @BeforeEach
    void setUp() {
        facade = GovernanceFacade.createDefault(new LocalAtomicStore());
        ExecutionGateway gateway = new ExecutionGateway(facade);
        tools = new AgentToolRegistry(facade, gateway);
        tools.register(define("echo", RiskLevel.L0, List.of("payload")), (arguments, context) -> {
            echoCalls.incrementAndGet();
            return Map.of("echo", "echo:" + arguments.get("payload"));
        });
        tools.register(define("search", RiskLevel.L1, List.of("query")), (arguments, context) -> "search-result");
        tools.register(define("refund_order", RiskLevel.L2, List.of("orderId")), (arguments, context) -> {
            refundCalls.incrementAndGet();
            return Map.of("status", "refunded");
        });
        tools.register(define("wipe_cluster", RiskLevel.L3, List.of()), (arguments, context) -> "never");
        tools.register(define("dropped", RiskLevel.L1, List.of()), (arguments, context) -> "never");
        tools.disable("dropped");
        tools.registerForTenant("t-2", define("t2_only", RiskLevel.L1, List.of()), (arguments, context) -> "t2");
        server = new McpServer(tools);
    }

    private static ToolDefinition define(String toolId, RiskLevel risk, List<String> required) {
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");
        if (!required.isEmpty()) {
            schema.put("required", List.copyOf(required));
        }
        return new ToolDefinition(toolId, toolId, "desc " + toolId, schema, risk,
                ToolRegistry.requiredGuardrails(risk == RiskLevel.L0 ? "read" : "write",
                        "reversible", "single", "internal", false),
                "tenant", true);
    }

    private static McpRequestContext userContext() {
        return McpRequestContext.builder()
                .tenantId("t-1").userId("u-1").agentId("mcp-test")
                .traceId("trace-mcp").executionId("exec-mcp-1").build();
    }

    private static McpRequestContext adminContext() {
        return McpRequestContext.builder()
                .tenantId("t-1").userId("admin-1").agentId("mcp-test").role(ActorRole.TENANT_ADMIN)
                .traceId("trace-mcp").executionId("exec-mcp-1").build();
    }

    private static McpRequestContext t2Context() {
        return McpRequestContext.builder()
                .tenantId("t-2").userId("u-2").agentId("mcp-test")
                .traceId("trace-mcp").executionId("exec-mcp-2").build();
    }

    private static Map<String, Object> request(String id, String method, Map<String, Object> params) {
        Map<String, Object> request = new LinkedHashMap<>();
        request.put("jsonrpc", "2.0");
        request.put("id", id);
        request.put("method", method);
        if (params != null) {
            request.put("params", params);
        }
        return request;
    }

    private static Map<String, Object> callRequest(String id, String name, Map<String, Object> arguments) {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("name", name);
        params.put("arguments", arguments);
        return request(id, "tools/call", params);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> resultOf(Map<String, Object> response) {
        return (Map<String, Object>) response.get("result");
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> errorOf(Map<String, Object> response) {
        return (Map<String, Object>) response.get("error");
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> errorData(Map<String, Object> response) {
        return (Map<String, Object>) errorOf(response).get("data");
    }

    private static int errorCode(Map<String, Object> response) {
        return ((Number) errorOf(response).get("code")).intValue();
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> toolEntries(Map<String, Object> response) {
        return (List<Map<String, Object>>) resultOf(response).get("tools");
    }

    private static List<String> toolNames(Map<String, Object> response) {
        return toolEntries(response).stream().map(entry -> (String) entry.get("name")).toList();
    }

    @Test
    void handlesInitializePingAndNotifications() {
        Map<String, Object> init = server.handle(request("req-1", "initialize", null), userContext());
        assertThat(init.get("jsonrpc")).isEqualTo("2.0");
        assertThat(init.get("id")).isEqualTo("req-1");
        Map<String, Object> result = resultOf(init);
        assertThat(result.get("protocolVersion")).isEqualTo(McpServer.PROTOCOL_VERSION);
        assertThat(result.get("capabilities")).isEqualTo(Map.of("tools", Map.of("listChanged", false)));
        assertThat(result.get("serverInfo")).isEqualTo(Map.of("name", "jn-harness-mcp", "version", "1.0.0"));

        assertThat(resultOf(server.handle(request("req-ping", "ping", null), userContext()))).isEmpty();
        assertThat(resultOf(server.handle(request("req-notify", "notifications/initialized", null), userContext())))
                .isEmpty();
    }

    @Test
    void listsVisibleToolsFilteredByGovernanceTenantAndAllowedTools() {
        assertThat(toolNames(server.handle(request("req-2", "tools/list", null), userContext())))
                .containsExactly("echo", "search");
        // 管理员可见 L2 工具（需审批但可见），L3 与停用工具不暴露
        assertThat(toolNames(server.handle(request("req-3", "tools/list", null), adminContext())))
                .containsExactly("echo", "refund_order", "search");

        McpRequestContext restricted = McpRequestContext.builder()
                .tenantId("t-1").userId("u-1").agentId("mcp-test")
                .traceId("trace-mcp").executionId("exec-mcp-3")
                .allowedTools(Set.of("search")).build();
        assertThat(toolNames(server.handle(request("req-4", "tools/list", null), restricted)))
                .containsExactly("search");

        assertThat(toolNames(server.handle(request("req-5", "tools/list", null), t2Context())))
                .containsExactly("echo", "search", "t2_only");

        List<Map<String, Object>> entries = toolEntries(server.handle(request("req-6", "tools/list", null), userContext()));
        assertThat(entries).hasSize(2);
        Map<String, Object> echo = entries.get(0);
        assertThat(echo).containsKeys("name", "title", "description", "inputSchema", "riskLevel", "resourceScope");
        assertThat(echo.get("name")).isEqualTo("echo");
        assertThat(echo.get("title")).isEqualTo("echo");
        assertThat(echo.get("description")).isEqualTo("desc echo");
        assertThat(echo.get("riskLevel")).isEqualTo("L0");
        assertThat(echo.get("resourceScope")).isEqualTo("tenant");
        assertThat(toolNames(server.handle(request("req-7", "tools/list", null), userContext())))
                .doesNotContain("wipe_cluster", "dropped", "t2_only");
    }

    @Test
    void callsAllowedToolAndReturnsStructuredResult() {
        Map<String, Object> response = server.handle(
                callRequest("req-10", "echo", Map.of("payload", "hello")), userContext());
        assertThat(response).doesNotContainKey("error");
        assertThat(response.get("id")).isEqualTo("req-10");
        Map<String, Object> result = resultOf(response);
        assertThat(result.get("isError")).isEqualTo(false);
        assertThat(result.get("riskLevel")).isEqualTo("L0");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> content = (List<Map<String, Object>>) result.get("content");
        assertThat(content).hasSize(1);
        assertThat(content.get(0).get("type")).isEqualTo("text");
        assertThat((String) content.get(0).get("text")).contains("echo:hello");
        @SuppressWarnings("unchecked")
        Map<String, Object> structured = (Map<String, Object>) result.get("structuredContent");
        assertThat(structured).containsEntry("echo", "echo:hello");
        assertThat(echoCalls.get()).isEqualTo(1);
    }

    @Test
    void rejectsCallsByGovernanceRiskAndLifecycle() {
        // 普通用户调用 L2 被拒绝且不执行
        Map<String, Object> denied = server.handle(
                callRequest("req-11", "refund_order", Map.of("orderId", "O-1")), userContext());
        assertThat(errorCode(denied)).isEqualTo(McpErrorCodes.FORBIDDEN);
        Map<String, Object> deniedData = errorData(denied);
        assertThat(deniedData.get("toolId")).isEqualTo("refund_order");
        assertThat(deniedData.get("harnessErrorCode")).isEqualTo("FORBIDDEN");
        assertThat(deniedData.get("harnessCode")).isEqualTo(ErrorCode.FORBIDDEN.code());
        assertThat(deniedData.get("hitRuleId")).isEqualTo("deny-user-l2");
        assertThat(refundCalls.get()).isZero();

        // 管理员调用 L2 需人工审批，返回审批任务标识且不执行
        Map<String, Object> approval = server.handle(
                callRequest("req-12", "refund_order", Map.of("orderId", "O-2")), adminContext());
        assertThat(errorCode(approval)).isEqualTo(McpErrorCodes.APPROVAL_REQUIRED);
        assertThat(errorOf(approval).get("message")).isEqualTo("工具调用需要人工审批");
        Map<String, Object> approvalData = errorData(approval);
        assertThat(approvalData.get("harnessErrorCode")).isEqualTo("APPROVAL_REQUIRED");
        assertThat(approvalData.get("harnessCode")).isEqualTo(ErrorCode.APPROVAL_REQUIRED.code());
        assertThat(approvalData.get("riskLevel")).isEqualTo("L2");
        String taskId = (String) approvalData.get("approvalTaskId");
        assertThat(taskId).isNotBlank();
        assertThat(facade.approvals().get(taskId)).isNotNull();
        assertThat(refundCalls.get()).isZero();

        // 缺少必填参数
        Map<String, Object> missing = server.handle(callRequest("req-13", "echo", Map.of()), userContext());
        assertThat(errorCode(missing)).isEqualTo(McpErrorCodes.INVALID_PARAMS);
        Map<String, Object> missingData = errorData(missing);
        assertThat(missingData.get("harnessErrorCode")).isEqualTo("VALIDATION_ERROR");
        assertThat(missingData.get("harnessCode")).isEqualTo(ErrorCode.VALIDATION_ERROR.code());
        assertThat(missingData.get("hitRuleId")).isEqualTo("param-required:payload");
        assertThat(echoCalls.get()).isZero();

        // 不在当前执行允许的工具集合内
        McpRequestContext restricted = McpRequestContext.builder()
                .tenantId("t-1").userId("u-1").agentId("mcp-test")
                .traceId("trace-mcp").executionId("exec-mcp-4")
                .allowedTools(Set.of("search")).build();
        Map<String, Object> notAllowed = server.handle(
                callRequest("req-14", "echo", Map.of("payload", "x")), restricted);
        assertThat(errorCode(notAllowed)).isEqualTo(McpErrorCodes.FORBIDDEN);
        assertThat(errorData(notAllowed).get("harnessErrorCode")).isEqualTo("FORBIDDEN");
        assertThat(errorData(notAllowed).get("harnessCode")).isEqualTo(ErrorCode.FORBIDDEN.code());
        assertThat(echoCalls.get()).isZero();

        // L3 高危工具禁止执行
        Map<String, Object> l3 = server.handle(callRequest("req-15", "wipe_cluster", Map.of()), userContext());
        assertThat(errorCode(l3)).isEqualTo(McpErrorCodes.TOOL_L3_FORBIDDEN);
        assertThat(errorData(l3).get("harnessErrorCode")).isEqualTo("TOOL_L3_FORBIDDEN");
        assertThat(errorData(l3).get("harnessCode")).isEqualTo(ErrorCode.TOOL_L3_FORBIDDEN.code());

        // 停用工具禁止调用
        Map<String, Object> disabled = server.handle(callRequest("req-16", "dropped", Map.of()), userContext());
        assertThat(errorCode(disabled)).isEqualTo(McpErrorCodes.TOOL_DISABLED);
        assertThat(errorData(disabled).get("harnessErrorCode")).isEqualTo("TOOL_DISABLED");
        assertThat(errorData(disabled).get("harnessCode")).isEqualTo(ErrorCode.TOOL_DISABLED.code());

        // 跨租户工具与未注册工具不可用
        Map<String, Object> crossTenant = server.handle(callRequest("req-17", "t2_only", Map.of()), userContext());
        assertThat(errorCode(crossTenant)).isEqualTo(McpErrorCodes.TOOL_NOT_REGISTERED);
        assertThat(errorData(crossTenant).get("harnessErrorCode")).isEqualTo("TOOL_NOT_REGISTERED");
        assertThat(errorData(crossTenant).get("harnessCode")).isEqualTo(ErrorCode.TOOL_NOT_REGISTERED.code());
        Map<String, Object> ghost = server.handle(callRequest("req-18", "ghost_tool", Map.of()), userContext());
        assertThat(errorCode(ghost)).isEqualTo(McpErrorCodes.TOOL_NOT_REGISTERED);

        // 缺少工具名称与 arguments 非对象
        Map<String, Object> noName = server.handle(request("req-19", "tools/call", Map.of()), userContext());
        assertThat(errorCode(noName)).isEqualTo(McpErrorCodes.INVALID_PARAMS);
        assertThat(errorOf(noName).get("message")).isEqualTo("tools/call 缺少工具名称");
        assertThat(errorOf(noName)).doesNotContainKey("data");

        Map<String, Object> badArgsParams = new LinkedHashMap<>();
        badArgsParams.put("name", "echo");
        badArgsParams.put("arguments", "not-object");
        Map<String, Object> badArgs = server.handle(request("req-20", "tools/call", badArgsParams), userContext());
        assertThat(errorCode(badArgs)).isEqualTo(McpErrorCodes.INVALID_PARAMS);
        assertThat(errorOf(badArgs).get("message")).isEqualTo("arguments 必须为对象");
        assertThat(errorData(badArgs).get("toolId")).isEqualTo("echo");
        assertThat(echoCalls.get()).isZero();
    }

    @Test
    void isolatesProtocolErrorsAndReportsInvalidRequests() {
        Map<String, Object> unknownMethod = server.handle(request("req-30", "resources/list", null), userContext());
        assertThat(errorCode(unknownMethod)).isEqualTo(McpErrorCodes.METHOD_NOT_FOUND);
        assertThat((String) errorOf(unknownMethod).get("message")).contains("未知的 MCP 方法");
        assertThat(errorData(unknownMethod).get("method")).isEqualTo("resources/list");

        Map<String, Object> badParamsRequest = request("req-31", "tools/list", null);
        badParamsRequest.put("params", "bad");
        Map<String, Object> badParams = server.handle(badParamsRequest, userContext());
        assertThat(errorCode(badParams)).isEqualTo(McpErrorCodes.INVALID_PARAMS);

        Map<String, Object> badVersionRequest = request("req-32", "ping", null);
        badVersionRequest.put("jsonrpc", "1.0");
        Map<String, Object> badVersion = server.handle(badVersionRequest, userContext());
        assertThat(errorCode(badVersion)).isEqualTo(McpErrorCodes.INVALID_REQUEST);
        assertThat((String) errorOf(badVersion).get("message")).contains("不支持的 JSON-RPC 版本");

        Map<String, Object> noMethod = new LinkedHashMap<>();
        noMethod.put("jsonrpc", "2.0");
        noMethod.put("id", "req-33");
        Map<String, Object> noMethodResponse = server.handle(noMethod, userContext());
        assertThat(errorCode(noMethodResponse)).isEqualTo(McpErrorCodes.INVALID_REQUEST);
        assertThat(errorOf(noMethodResponse).get("message")).isEqualTo("缺少方法名");

        Map<String, Object> nullRequest = server.handle((Map<String, Object>) null, userContext());
        assertThat(errorCode(nullRequest)).isEqualTo(McpErrorCodes.INVALID_REQUEST);
        assertThat(errorOf(nullRequest).get("message")).isEqualTo("请求不能为空");

        Map<String, Object> nullContext = server.handle(request("req-34", "ping", null), null);
        assertThat(errorCode(nullContext)).isEqualTo(McpErrorCodes.INVALID_REQUEST);
        assertThat(errorOf(nullContext).get("message")).isEqualTo("缺少 MCP 请求上下文");

        Map<String, Object> notJson = server.handleJson("not-json", userContext());
        assertThat(errorCode(notJson)).isEqualTo(McpErrorCodes.PARSE_ERROR);
        assertThat(notJson.get("id")).isNull();
        assertThat((String) errorOf(notJson).get("message")).contains("JSON 解析失败");

        Map<String, Object> empty = server.handleJson("", userContext());
        assertThat(errorCode(empty)).isEqualTo(McpErrorCodes.INVALID_REQUEST);
        assertThat(errorOf(empty).get("message")).isEqualTo("空请求");
        assertThat(errorOf(empty)).doesNotContainKey("data");

        // 协议错误隔离：异常请求之后其他请求仍正常处理
        assertThat(resultOf(server.handleJson(JsonUtils.toJson(request("req-35", "ping", null)), userContext())))
                .isEmpty();
        assertThat(toolNames(server.handleJson(JsonUtils.toJson(request("req-36", "tools/list", null)), userContext())))
                .containsExactly("echo", "search");
    }

    @Test
    void validatesServerAndContextDependencies() {
        assertThatThrownBy(() -> new McpServer(null))
                .isInstanceOf(HarnessException.class)
                .satisfies(ex -> assertThat(((HarnessException) ex).errorCode()).isEqualTo(ErrorCode.VALIDATION_ERROR));
        assertThatThrownBy(() -> McpRequestContext.builder().build())
                .isInstanceOf(HarnessException.class)
                .satisfies(ex -> {
                    HarnessException harness = (HarnessException) ex;
                    assertThat(harness.errorCode()).isEqualTo(ErrorCode.VALIDATION_ERROR);
                    assertThat(harness.detail("field")).contains("tenantId");
                });
    }
}
