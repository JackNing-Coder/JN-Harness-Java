package com.jn.harness.app.console;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.jn.harness.agent.catalog.AgentCatalog;
import com.jn.harness.agent.catalog.AgentDefinition;
import com.jn.harness.agent.tools.AgentToolRegistry;
import com.jn.harness.app.console.service.ConsoleDemoRuntime;
import com.jn.harness.app.console.service.ConsoleProtocolService;
import com.jn.harness.app.web.TraceFilter;
import com.jn.harness.governance.model.RiskLevel;
import com.jn.harness.governance.model.ToolDefinition;
import com.jn.harness.governance.registry.ToolRegistry;
import com.jn.harness.observability.metrics.MetricsService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;

/**
 * 协议适配控制台测试：覆盖协议总览字段、A2A 任务与链查询及链式协同演示、
 * AG-UI 审批演示经既有命令端点完成 confirm 与 reject、SSE 连接统计与租户隔离，
 * 以及既有 MCP 工具列表/调用与 SSE 事件流续传端点联调。
 */
@SpringBootTest(properties = {
        "harness.storage.queue-dir=${java.io.tmpdir}/jn-harness-console-protocol-${random.uuid}/queues"
})
@AutoConfigureMockMvc
@ActiveProfiles("local")
class ConsoleProtocolTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private AgentCatalog agentCatalog;

    @Autowired
    private AgentToolRegistry agentToolRegistry;

    @Autowired
    private MetricsService metricsService;

    // ------------------------------------------------------------------ 10.1 总览、A2A 链与连接统计

    @Test
    void protocolOverviewA2AChainAndSseConnections() throws Exception {
        String suffix = uniqueSuffix();
        String tenant = "console-protocol-a2a-" + suffix;
        String otherTenant = "console-protocol-other-" + suffix;

        // 协议总览：初始租户无 A2A 任务/链与 AG-UI 运行
        MvcResult overviewResult = getCall("/api/console/protocol/overview", tenant);
        assertEquals(200, overviewResult.getResponse().getStatus());
        JsonNode overview = json(overviewResult);
        assertEquals(tenant, overview.path("tenantId").asText());
        List<String> protocols = new ArrayList<>();
        overview.path("enabledProtocols").forEach(node -> protocols.add(node.asText()));
        assertEquals(List.of("MCP", "A2A", "AG-UI", "SSE"), protocols);
        assertEquals(ConsoleProtocolService.MCP_ENDPOINT, overview.path("mcpEndpoint").asText());
        assertEquals("2024-11-05", overview.path("mcpProtocolVersion").asText());
        assertTrue(overview.path("mcpToolCount").asInt() >= 0);
        assertEquals(0, overview.path("a2aAgentCount").asInt());
        assertEquals(0, overview.path("a2aTaskCount").asInt());
        assertEquals(0, overview.path("a2aChainCount").asInt());
        assertEquals(0, overview.path("aguiRunCount").asInt());
        assertEquals(0, overview.path("aguiPendingApprovalCount").asInt());
        assertTrue(overview.path("sseActiveSubscribers").asInt() >= 0);
        assertEquals(0, overview.path("sseTenantConnections").asInt());

        // SSE 连接统计：指标计数按租户隔离并同步反映到总览
        metricsService.recordSseConnection(tenant, 2);
        try {
            MvcResult sseResult = getCall("/api/console/protocol/sse/connections", tenant);
            assertEquals(200, sseResult.getResponse().getStatus());
            JsonNode sse = json(sseResult);
            assertEquals(tenant, sse.path("tenantId").asText());
            assertEquals(ConsoleProtocolService.SSE_ENDPOINT, sse.path("endpoint").asText());
            assertEquals(2, sse.path("tenantConnections").asInt());
            assertTrue(sse.path("activeSubscribers").asInt() >= 0);

            MvcResult overviewWithSse = getCall("/api/console/protocol/overview", tenant);
            assertEquals(2, json(overviewWithSse).path("sseTenantConnections").asInt());

            MvcResult otherSse = getCall("/api/console/protocol/sse/connections", otherTenant);
            assertEquals(200, otherSse.getResponse().getStatus());
            assertEquals(0, json(otherSse).path("tenantConnections").asInt(),
                    "其他租户 SSE 连接计数不应受当前租户影响");
        } finally {
            metricsService.recordSseConnection(tenant, -2);
        }

        // 触发 A2A 链式协同演示：四步子任务均完成并串联父任务
        MvcResult triggerResult = postJson("/api/console/protocol/demo/a2a-chain", tenant,
                Map.of("input", "A2A 链式协同演示：解析测评材料并输出综合评分结论", "budget", 100));
        assertEquals(200, triggerResult.getResponse().getStatus());
        JsonNode chain = json(triggerResult);
        String chainId = chain.path("chainId").asText();
        assertTrue(chainId.startsWith("chain-"), "链标识应以 chain- 开头: " + chainId);
        assertEquals(tenant, chain.path("tenantId").asText());
        assertFalse(chain.path("traceId").asText().isBlank());
        assertEquals("COMPLETED", chain.path("status").asText());
        assertTrue(chain.path("failedNode").isNull() || chain.path("failedNode").isMissingNode());
        assertTrue(chain.path("failureReason").isNull() || chain.path("failureReason").isMissingNode());
        assertEquals(4, chain.path("taskCount").asInt());
        assertFalse(chain.path("finalResult").asText().isBlank());

        JsonNode tasks = chain.path("tasks");
        assertEquals(4, tasks.size());
        List<String> agentPairs = new ArrayList<>();
        String previousTaskId = null;
        for (JsonNode task : tasks) {
            assertEquals("COMPLETED", task.path("status").asText());
            assertEquals(chainId, task.path("chainId").asText());
            assertEquals(tenant, task.path("tenantId").asText());
            assertFalse(task.path("traceId").asText().isBlank());
            assertTrue(task.path("budget").asLong() > 0);
            assertEquals(previousTaskId, textOrNull(task.path("parentTaskId")),
                    "子任务应串联前一任务标识");
            previousTaskId = task.path("taskId").asText();
            agentPairs.add(task.path("sourceAgentId").asText() + "->" + task.path("targetAgentId").asText());
        }
        assertEquals(List.of(
                "chain-orchestrator->parse-agent",
                "parse-agent->assessment-agent",
                "assessment-agent->consistency-agent",
                "consistency-agent->scoring-agent"), agentPairs,
                "链式子任务应按顺序串联来源与目标 Agent");

        // 链详情：含全部子任务与来源/目标 Agent，字段与触发响应一致
        MvcResult detailResult = getCall("/api/console/protocol/a2a/chains/" + chainId, tenant);
        assertEquals(200, detailResult.getResponse().getStatus());
        JsonNode detail = json(detailResult);
        assertEquals(chainId, detail.path("chainId").asText());
        assertEquals(tenant, detail.path("tenantId").asText());
        assertEquals("COMPLETED", detail.path("status").asText());
        assertEquals(4, detail.path("taskCount").asInt());
        assertEquals(chain.path("traceId").asText(), detail.path("traceId").asText());
        assertEquals(chain.path("finalResult").asText(), detail.path("finalResult").asText());
        JsonNode detailTasks = detail.path("tasks");
        assertEquals(4, detailTasks.size());
        for (int i = 0; i < tasks.size(); i++) {
            assertEquals(tasks.get(i).path("taskId").asText(), detailTasks.get(i).path("taskId").asText());
            assertEquals(tasks.get(i).path("sourceAgentId").asText(),
                    detailTasks.get(i).path("sourceAgentId").asText());
            assertEquals(tasks.get(i).path("targetAgentId").asText(),
                    detailTasks.get(i).path("targetAgentId").asText());
            assertEquals("COMPLETED", detailTasks.get(i).path("status").asText());
        }

        // 链列表与任务列表：包含新触发链路与四个子任务
        MvcResult chainsResult = getCall("/api/console/protocol/a2a/chains", tenant);
        assertEquals(200, chainsResult.getResponse().getStatus());
        JsonNode chains = json(chainsResult);
        assertTrue(chains.path("total").asInt() >= 1);
        JsonNode chainItem = findByField(chains.path("items"), "chainId", chainId);
        assertNotNull(chainItem, "链列表应包含新触发链路");
        assertEquals("COMPLETED", chainItem.path("status").asText());
        assertEquals(4, chainItem.path("taskCount").asInt());
        assertEquals(4, chainItem.path("tasks").size());

        MvcResult tasksResult = getCall("/api/console/protocol/a2a/tasks", tenant);
        assertEquals(200, tasksResult.getResponse().getStatus());
        JsonNode taskList = json(tasksResult);
        assertTrue(taskList.path("total").asInt() >= 4);
        int chainTaskCount = 0;
        for (JsonNode item : taskList.path("items")) {
            if (chainId.equals(item.path("chainId").asText())) {
                chainTaskCount++;
                assertFalse(item.path("sourceAgentId").asText().isBlank());
                assertFalse(item.path("targetAgentId").asText().isBlank());
                assertEquals("COMPLETED", item.path("status").asText());
            }
        }
        assertEquals(4, chainTaskCount, "任务列表应包含该链全部四个子任务");

        // 租户隔离：其他租户不可见该链，单资源统一 404
        MvcResult crossDetail = getCall("/api/console/protocol/a2a/chains/" + chainId, otherTenant);
        assertEquals(404, crossDetail.getResponse().getStatus());
        assertError(crossDetail, 40400, "NOT_FOUND");

        MvcResult otherChains = getCall("/api/console/protocol/a2a/chains", otherTenant);
        assertEquals(200, otherChains.getResponse().getStatus());
        assertEquals(0, json(otherChains).path("total").asInt(), "其他租户链列表不应包含该链");
        MvcResult otherTasks = getCall("/api/console/protocol/a2a/tasks", otherTenant);
        assertEquals(200, otherTasks.getResponse().getStatus());
        assertEquals(0, json(otherTasks).path("total").asInt(), "其他租户任务列表不应包含该链任务");

        // 不存在的链与非法预算返回统一错误
        MvcResult missingChain = getCall("/api/console/protocol/a2a/chains/chain-missing-" + suffix, tenant);
        assertEquals(404, missingChain.getResponse().getStatus());
        assertError(missingChain, 40400, "NOT_FOUND");

        MvcResult invalidBudget = postJson("/api/console/protocol/demo/a2a-chain", tenant, Map.of("budget", 0));
        assertEquals(400, invalidBudget.getResponse().getStatus());
        assertError(invalidBudget, 40001, "VALIDATION_ERROR");

        // 缺少租户头返回统一校验错误
        MvcResult missingTenant = mockMvc.perform(
                MockMvcRequestBuilders.get("/api/console/protocol/overview")).andReturn();
        assertEquals(400, missingTenant.getResponse().getStatus());
        assertError(missingTenant, 40001, "VALIDATION_ERROR");

        // 触发后总览：链式 Agent 已启用，任务与链计数增长
        MvcResult afterOverviewResult = getCall("/api/console/protocol/overview", tenant);
        assertEquals(200, afterOverviewResult.getResponse().getStatus());
        JsonNode afterOverview = json(afterOverviewResult);
        assertEquals(4, afterOverview.path("a2aAgentCount").asInt());
        assertTrue(afterOverview.path("a2aTaskCount").asInt() >= 4);
        assertTrue(afterOverview.path("a2aChainCount").asInt() >= 1);
    }

    // ------------------------------------------------------------------ 10.1 AG-UI 审批演示

    @Test
    void aguiApprovalDemoCompletesConfirmAndRejectThroughCommands() throws Exception {
        String suffix = uniqueSuffix();
        String tenant = "console-protocol-agui-" + suffix;
        String otherTenant = "console-protocol-agui-other-" + suffix;
        String approvalAgent = ConsoleProtocolService.DEMO_APPROVAL_AGENT;

        // 注册并启用审批演示 Agent 与 L2 退款工具
        if (!agentCatalog.isRegistered(approvalAgent)) {
            agentCatalog.register(AgentDefinition.of(approvalAgent, "控制台审批演示 Agent",
                    "触发 L2 退款审批并等待人工命令", "console-demo", "rag-chat",
                    "你是控制台审批演示助手", Set.of(),
                    Set.of(ConsoleDemoRuntime.TOOL_CONSOLE_REFUND)));
        }
        agentCatalog.enableForTenant(tenant, approvalAgent);
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");
        schema.put("required", List.of("orderId"));
        agentToolRegistry.registerForTenant(tenant, new ToolDefinition(ConsoleDemoRuntime.TOOL_CONSOLE_REFUND,
                        "控制台演示退款工具", "L2 退款审批演示工具", schema, RiskLevel.L2,
                        ToolRegistry.requiredGuardrails("write", "reversible", "single", "internal", false),
                        "tenant", true),
                (arguments, context) -> Map.of("status", "refunded"));

        // 启动审批演示运行并等待人工审批事件
        String confirmExecutionId = "exec-console-approval-confirm-" + suffix;
        MvcResult startResult = postJson("/api/console/protocol/demo/agui-approval", tenant,
                Map.of("executionId", confirmExecutionId));
        assertEquals(200, startResult.getResponse().getStatus());
        JsonNode started = json(startResult);
        assertEquals(confirmExecutionId, started.path("executionId").asText());
        assertEquals(approvalAgent, started.path("agentId").asText());
        assertEquals(tenant, started.path("tenantId").asText());
        assertFalse(started.path("sessionId").asText().isBlank());
        assertFalse(started.path("traceId").asText().isBlank());
        assertEquals("RUNNING", started.path("status").asText());

        JsonNode waiting = awaitAgUiEvent(tenant, confirmExecutionId, "approval.waiting", 5000);
        JsonNode waitingData = waiting.path("data");
        assertEquals(ConsoleDemoRuntime.TOOL_CONSOLE_REFUND, waitingData.path("toolId").asText());
        assertEquals("WAITING_APPROVAL", waitingData.path("status").asText());
        assertEquals("L2", waitingData.path("riskLevel").asText());
        String confirmTaskId = waitingData.path("approvalTaskId").asText();
        assertFalse(confirmTaskId.isBlank(), "approval.waiting 应包含审批任务标识");

        // 运行列表与总览：待审批状态可见，其他租户不可见
        MvcResult runsResult = getCall("/api/console/protocol/agui/runs", tenant);
        assertEquals(200, runsResult.getResponse().getStatus());
        JsonNode pendingRun = findByField(json(runsResult).path("items"), "executionId", confirmExecutionId);
        assertNotNull(pendingRun, "AG-UI 运行列表应包含审批演示运行");
        assertTrue(pendingRun.path("pendingApproval").asBoolean());
        assertTrue(pendingRun.path("active").asBoolean());
        assertFalse(pendingRun.path("terminal").asBoolean());
        assertEquals("WAITING_APPROVAL", pendingRun.path("status").asText());
        assertEquals(approvalAgent, pendingRun.path("agentId").asText());
        assertEquals(tenant, pendingRun.path("tenantId").asText());
        assertEquals(started.path("traceId").asText(), pendingRun.path("traceId").asText());
        assertTrue(pendingRun.path("eventCount").asInt() >= 1);
        assertTrue(pendingRun.path("lastSeq").asLong() >= 1);
        assertFalse(pendingRun.path("lastEventType").asText().isBlank());

        JsonNode pendingOverview = json(getCall("/api/console/protocol/overview", tenant));
        assertTrue(pendingOverview.path("aguiRunCount").asInt() >= 1);
        assertTrue(pendingOverview.path("aguiPendingApprovalCount").asInt() >= 1);

        MvcResult otherRunsResult = getCall("/api/console/protocol/agui/runs", otherTenant);
        assertEquals(200, otherRunsResult.getResponse().getStatus());
        assertNull(findByField(json(otherRunsResult).path("items"), "executionId", confirmExecutionId),
                "其他租户运行列表不应包含该运行");

        // confirm：经既有命令端点审批通过后恢复执行并真实调用工具
        String confirmCommand = objectMapper.writeValueAsString(Map.of(
                "type", "confirm-approval",
                "executionId", confirmExecutionId,
                "approvalTaskId", confirmTaskId,
                "approver", "console-admin",
                "reason", "同意"));
        MvcResult confirmResult = postRawJson(
                "/api/protocol/agui/runs/" + confirmExecutionId + "/commands", tenant, confirmCommand);
        assertEquals(200, confirmResult.getResponse().getStatus());
        JsonNode confirmed = json(confirmResult);
        assertTrue(confirmed.path("accepted").asBoolean());
        assertEquals("CONFIRM_APPROVAL", confirmed.path("type").asText());
        assertEquals(confirmExecutionId, confirmed.path("executionId").asText());
        assertEquals(confirmTaskId, confirmed.path("approvalTaskId").asText());
        assertEquals("APPROVED", confirmed.path("status").asText());
        assertEquals("审批确认已生效，流程恢复执行", confirmed.path("message").asText());

        JsonNode confirmFinished = awaitAgUiEvent(tenant, confirmExecutionId, "run.finished", 5000);
        assertEquals("COMPLETED", confirmFinished.path("data").path("status").asText());

        JsonNode confirmHistory = agUiEvents(tenant, confirmExecutionId);
        JsonNode confirmResolved = findByField(confirmHistory, "type", "approval.resolved");
        assertNotNull(confirmResolved, "审批通过后应产生 approval.resolved 事件");
        assertEquals("APPROVED", confirmResolved.path("data").path("status").asText());
        assertEquals("console-admin", confirmResolved.path("data").path("approver").asText());
        assertEquals("同意", confirmResolved.path("data").path("reason").asText());
        assertEquals(ConsoleDemoRuntime.TOOL_CONSOLE_REFUND,
                confirmResolved.path("data").path("toolId").asText());
        assertEquals(confirmTaskId, confirmResolved.path("data").path("approvalTaskId").asText());

        JsonNode confirmToolResult = findByField(confirmHistory, "type", "tool.result");
        assertNotNull(confirmToolResult, "审批通过后应产生工具结果事件");
        assertTrue(confirmToolResult.path("data").path("success").asBoolean());
        assertTrue(confirmToolResult.path("data").path("content").asText().contains("refunded"));
        JsonNode confirmMetadata = confirmToolResult.path("data").path("metadata");
        assertEquals("ALLOW", confirmMetadata.path("effect").asText());
        assertEquals("L2", confirmMetadata.path("riskLevel").asText());
        assertEquals(confirmTaskId, confirmMetadata.path("hitRuleId").asText());
        assertEquals("console-admin", confirmMetadata.path("approver").asText());
        assertEquals("APPROVED", confirmMetadata.path("approvalDecision").asText());
        assertFalse(confirmMetadata.path("credentialJti").asText().isBlank());

        JsonNode confirmConclusion = findByField(confirmHistory, "type", "run.conclusion");
        assertNotNull(confirmConclusion, "审批通过后应产生结论事件");
        assertTrue(confirmConclusion.path("data").path("conclusion").asText().contains("退款审批已通过"),
                "审批通过结论应说明退款操作已完成: " + confirmConclusion.path("data").path("conclusion").asText());

        JsonNode finishedRun = findByField(json(getCall("/api/console/protocol/agui/runs", tenant)).path("items"),
                "executionId", confirmExecutionId);
        assertNotNull(finishedRun);
        assertEquals("FINISHED", finishedRun.path("status").asText());
        assertTrue(finishedRun.path("terminal").asBoolean());
        assertFalse(finishedRun.path("active").asBoolean());
        assertFalse(finishedRun.path("pendingApproval").asBoolean());

        // reject：再次启动演示运行并经命令端点拒绝，工具不执行
        String rejectExecutionId = "exec-console-approval-reject-" + suffix;
        MvcResult startReject = postJson("/api/console/protocol/demo/agui-approval", tenant,
                Map.of("executionId", rejectExecutionId));
        assertEquals(200, startReject.getResponse().getStatus());
        JsonNode waitingReject = awaitAgUiEvent(tenant, rejectExecutionId, "approval.waiting", 5000);
        String rejectTaskId = waitingReject.path("data").path("approvalTaskId").asText();
        assertFalse(rejectTaskId.isBlank(), "approval.waiting 应包含审批任务标识");

        String rejectCommand = objectMapper.writeValueAsString(Map.of(
                "type", "reject-approval",
                "executionId", rejectExecutionId,
                "approvalTaskId", rejectTaskId,
                "approver", "console-admin",
                "reason", "风险过高"));
        MvcResult rejectResult = postRawJson(
                "/api/protocol/agui/runs/" + rejectExecutionId + "/commands", tenant, rejectCommand);
        assertEquals(200, rejectResult.getResponse().getStatus());
        JsonNode rejected = json(rejectResult);
        assertTrue(rejected.path("accepted").asBoolean());
        assertEquals("REJECT_APPROVAL", rejected.path("type").asText());
        assertEquals(rejectExecutionId, rejected.path("executionId").asText());
        assertEquals(rejectTaskId, rejected.path("approvalTaskId").asText());
        assertEquals("REJECTED", rejected.path("status").asText());
        assertEquals("审批已拒绝，调用已终止", rejected.path("message").asText());

        JsonNode rejectFinished = awaitAgUiEvent(tenant, rejectExecutionId, "run.finished", 5000);
        assertEquals("COMPLETED", rejectFinished.path("data").path("status").asText());

        JsonNode rejectHistory = agUiEvents(tenant, rejectExecutionId);
        JsonNode rejectResolved = findByField(rejectHistory, "type", "approval.resolved");
        assertNotNull(rejectResolved, "审批拒绝后应产生 approval.resolved 事件");
        assertEquals("REJECTED", rejectResolved.path("data").path("status").asText());
        assertEquals("console-admin", rejectResolved.path("data").path("approver").asText());
        assertEquals("风险过高", rejectResolved.path("data").path("reason").asText());
        assertEquals(ConsoleDemoRuntime.TOOL_CONSOLE_REFUND,
                rejectResolved.path("data").path("toolId").asText());
        assertEquals(rejectTaskId, rejectResolved.path("data").path("approvalTaskId").asText());

        JsonNode rejectToolResult = findByField(rejectHistory, "type", "tool.result");
        assertNotNull(rejectToolResult, "审批拒绝后应产生失败的工具结果事件");
        assertFalse(rejectToolResult.path("data").path("success").asBoolean());
        assertEquals("APPROVAL_REJECTED", rejectToolResult.path("data").path("errorCode").asText());
        assertTrue(rejectToolResult.path("data").path("content").asText().contains("风险过高"),
                "拒绝原因应回传至工具结果: " + rejectToolResult.path("data").path("content").asText());
        JsonNode rejectMetadata = rejectToolResult.path("data").path("metadata");
        assertEquals("console-admin", rejectMetadata.path("approver").asText());
        assertTrue(rejectMetadata.path("credentialJti").isMissingNode()
                || rejectMetadata.path("credentialJti").isNull()
                || rejectMetadata.path("credentialJti").asText().isBlank(), "审批拒绝不应签发工具调用凭证");

        JsonNode rejectConclusion = findByField(rejectHistory, "type", "run.conclusion");
        assertNotNull(rejectConclusion, "审批拒绝后应产生结论事件");
        assertTrue(rejectConclusion.path("data").path("conclusion").asText().contains("退款审批被拒绝"),
                "审批拒绝结论应说明未执行退款操作: " + rejectConclusion.path("data").path("conclusion").asText());

        JsonNode rejectRunItem = findByField(json(getCall("/api/console/protocol/agui/runs", tenant)).path("items"),
                "executionId", rejectExecutionId);
        assertNotNull(rejectRunItem);
        assertEquals("FINISHED", rejectRunItem.path("status").asText());
        assertTrue(rejectRunItem.path("terminal").asBoolean());
        assertFalse(rejectRunItem.path("pendingApproval").asBoolean());
    }

    // ------------------------------------------------------------------ 10.2 MCP 工具列表、调用与单帧 SSE

    @Test
    void mcpEndpointListsAndCallsToolAndReturnsSingleSseFrame() throws Exception {
        String suffix = uniqueSuffix();
        String tenant = "console-protocol-mcp-" + suffix;
        String otherTenant = "console-protocol-mcp-other-" + suffix;
        String toolId = "console_mcp_probe_" + suffix;

        // 为当前租户注册唯一的租户作用域 L1 工具，避免与全局平台工具或其他用例冲突
        Map<String, Object> toolSchema = new LinkedHashMap<>();
        toolSchema.put("type", "object");
        toolSchema.put("required", List.of("query"));
        toolSchema.put("properties", Map.of("query", Map.of("type", "string")));
        agentToolRegistry.registerForTenant(tenant, new ToolDefinition(toolId,
                        "控制台 MCP 探针工具", "用于 MCP 工具列表与调用联调", toolSchema, RiskLevel.L1,
                        ToolRegistry.requiredGuardrails("write", "reversible", "single", "internal", false),
                        "tenant", true),
                (arguments, context) -> Map.of(
                        "echo", String.valueOf(arguments.get("query")),
                        "toolId", toolId));

        // tools/list：当前租户可见新注册工具与平台全局工具
        MvcResult listResult = mockMvc.perform(mcpRequest(tenant,
                        "{\"jsonrpc\":\"2.0\",\"id\":21,\"method\":\"tools/list\"}"))
                .andReturn();
        assertEquals(200, listResult.getResponse().getStatus());
        JsonNode listResponse = json(listResult);
        assertTrue(listResponse.path("error").isMissingNode() || listResponse.path("error").isNull(),
                "tools/list 不应返回错误: " + listResponse.path("error"));
        JsonNode tools = listResponse.path("result").path("tools");
        JsonNode listedTool = findByField(tools, "name", toolId);
        assertNotNull(listedTool, "tools/list 应包含当前租户注册的工具: " + tools);
        assertEquals("控制台 MCP 探针工具", listedTool.path("title").asText());
        assertEquals("用于 MCP 工具列表与调用联调", listedTool.path("description").asText());
        assertEquals("L1", listedTool.path("riskLevel").asText());
        assertEquals("tenant", listedTool.path("resourceScope").asText());
        assertEquals("object", listedTool.path("inputSchema").path("type").asText());
        assertEquals("query", listedTool.path("inputSchema").path("required").get(0).asText());
        assertTrue(toolNames(listResponse).contains("evidence_search"),
                "tools/list 应同时包含平台全局工具: " + toolNames(listResponse));

        // 租户隔离：其他租户 tools/list 不包含该租户作用域工具
        MvcResult otherListResult = mockMvc.perform(mcpRequest(otherTenant,
                        "{\"jsonrpc\":\"2.0\",\"id\":22,\"method\":\"tools/list\"}"))
                .andReturn();
        assertEquals(200, otherListResult.getResponse().getStatus());
        assertNull(findByField(json(otherListResult).path("result").path("tools"), "name", toolId),
                "其他租户 tools/list 不应包含当前租户作用域工具");

        // tools/call：经治理网关执行并返回结构化结果
        String traceId = "trace-console-mcp-" + suffix;
        String query = "控制台 MCP 调用 " + suffix;
        String callBody = "{\"jsonrpc\":\"2.0\",\"id\":23,\"method\":\"tools/call\",\"params\":{"
                + "\"name\":\"" + toolId + "\",\"arguments\":{\"query\":\"" + query + "\"}}}";
        MvcResult callResult = mockMvc.perform(mcpRequest(tenant, callBody)
                        .header(TraceFilter.HEADER_TRACE_ID, traceId)
                        .header("X-Agent-Id", "console-mcp-agent")
                        .header("X-Execution-Id", "exec-console-mcp-" + suffix))
                .andReturn();
        assertEquals(200, callResult.getResponse().getStatus());
        JsonNode callResponse = json(callResult);
        assertTrue(callResponse.path("error").isMissingNode() || callResponse.path("error").isNull(),
                "tools/call 不应返回错误: " + callResponse.path("error"));
        JsonNode callOutcome = callResponse.path("result");
        assertFalse(callOutcome.path("isError").asBoolean());
        assertEquals("L1", callOutcome.path("riskLevel").asText());
        assertEquals("text", callOutcome.path("content").get(0).path("type").asText());
        assertTrue(callOutcome.path("content").get(0).path("text").asText().contains(query),
                "文本内容应回显工具结果: " + callOutcome.path("content").get(0).path("text").asText());
        assertEquals(query, callOutcome.path("structuredContent").path("echo").asText());
        assertEquals(toolId, callOutcome.path("structuredContent").path("toolId").asText());

        // Accept 含 text/event-stream 时返回单帧 SSE
        MvcResult sseResult = mockMvc.perform(mcpRequest(tenant, callBody)
                        .header(HttpHeaders.ACCEPT, "application/json, text/event-stream"))
                .andReturn();
        assertEquals(200, sseResult.getResponse().getStatus());
        assertNotNull(sseResult.getResponse().getContentType());
        assertTrue(sseResult.getResponse().getContentType().contains("text/event-stream"),
                "MCP SSE 响应内容类型不正确: " + sseResult.getResponse().getContentType());
        List<SseFrame> sseFrames = parseFrames(
                sseResult.getResponse().getContentAsString(StandardCharsets.UTF_8));
        assertEquals(1, sseFrames.size(), "MCP SSE 响应应仅包含单帧");
        assertEquals("message", sseFrames.get(0).event());
        JsonNode frameData = sseFrames.get(0).data();
        assertEquals("2.0", frameData.path("jsonrpc").asText());
        assertEquals(23, frameData.path("id").asInt());
        assertEquals(query, frameData.path("result").path("structuredContent").path("echo").asText());

        // 缺少租户头返回统一校验错误
        MvcResult missingTenant = mockMvc.perform(MockMvcRequestBuilders.post("/api/protocol/mcp")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"jsonrpc\":\"2.0\",\"id\":24,\"method\":\"tools/list\"}"))
                .andReturn();
        assertEquals(400, missingTenant.getResponse().getStatus());
        assertError(missingTenant, 40001, "VALIDATION_ERROR");
    }

    // ------------------------------------------------------------------ 10.2 通用 SSE 事件流续传

    @Test
    void sseEndpointReplaysFinishedExecutionAfterLastEventIdAndCloses() throws Exception {
        String suffix = uniqueSuffix();
        String sessionId = "sess-console-sse-" + suffix;
        MvcResult submittedResult = postJson("/api/agents/executions", "demo-tenant", Map.of(
                "agentId", "report-gen",
                "sessionId", sessionId,
                "input", "控制台 SSE 续传验证 " + suffix));
        assertEquals(200, submittedResult.getResponse().getStatus());
        JsonNode submitted = json(submittedResult);
        String executionId = submitted.path("executionId").asText();
        assertFalse(executionId.isBlank(), "执行提交应返回执行标识");
        int expectedEvents = submitted.path("events").size();
        assertTrue(expectedEvents >= 4, "已结束执行的事件数量应足以验证续传: " + expectedEvents);

        // 已结束执行携带 Last-Event-ID 续传：仅补发 seq > N，且在终态帧后结束连接
        int lastSeen = 2;
        SseResponse resumed = readSse(MockMvcRequestBuilders.get("/api/protocol/sse/" + executionId)
                .header(TraceFilter.HEADER_TENANT_ID, "demo-tenant")
                .header("Last-Event-ID", executionId + ":" + lastSeen));
        assertEquals(200, resumed.status());
        assertNotNull(resumed.contentType());
        assertTrue(resumed.contentType().contains("text/event-stream"),
                "SSE 响应内容类型应为 text/event-stream: " + resumed.contentType());
        List<SseFrame> frames = parseFrames(resumed.body());
        assertEquals(expectedEvents - lastSeen, frames.size(),
                "Last-Event-ID 续传应仅补发缺口事件");
        assertEquals("run.finished", frames.get(frames.size() - 1).event(),
                "回放末帧应为执行终态事件");
        int previousSeq = lastSeen;
        for (SseFrame frame : frames) {
            int seq = frame.data().path("seq").asInt();
            assertEquals(previousSeq + 1, seq, "续传帧序号应连续且全部大于 Last-Event-ID");
            assertEquals(executionId + ":" + seq, frame.id());
            assertEquals(executionId, frame.data().path("executionId").asText());
            assertEquals("demo-tenant", frame.data().path("tenantId").asText());
            assertEquals("report-gen", frame.data().path("agentId").asText());
            assertEquals(sessionId, frame.data().path("sessionId").asText());
            assertFalse(frame.event().isBlank());
            previousSeq = seq;
        }
        assertEquals(expectedEvents, previousSeq, "终态事件应为最后序号并正常结束连接");

        // 跨租户不可回放已结束执行
        MvcResult crossTenant = mockMvc.perform(MockMvcRequestBuilders.get("/api/protocol/sse/" + executionId)
                        .header(TraceFilter.HEADER_TENANT_ID, "console-protocol-sse-other-" + suffix))
                .andReturn();
        assertEquals(404, crossTenant.getResponse().getStatus());
        assertError(crossTenant, 40400, "NOT_FOUND");

        // 缺少租户头返回统一校验错误
        MvcResult missingTenant = mockMvc.perform(
                MockMvcRequestBuilders.get("/api/protocol/sse/" + executionId)).andReturn();
        assertEquals(400, missingTenant.getResponse().getStatus());
        assertError(missingTenant, 40001, "VALIDATION_ERROR");
    }

    // ------------------------------------------------------------------ 辅助方法

    private MockHttpServletRequestBuilder mcpRequest(String tenantId, String body) {
        return MockMvcRequestBuilders.post("/api/protocol/mcp")
                .header(TraceFilter.HEADER_TENANT_ID, tenantId)
                .header(TraceFilter.HEADER_USER_ID, "console-mcp-user")
                .contentType(MediaType.APPLICATION_JSON)
                .content(body);
    }

    private SseResponse readSse(MockHttpServletRequestBuilder builder) throws Exception {
        MvcResult initial = mockMvc.perform(builder).andReturn();
        if (!initial.getRequest().isAsyncStarted()) {
            return new SseResponse(initial.getResponse().getStatus(), initial.getResponse().getContentType(),
                    initial.getResponse().getContentAsString(StandardCharsets.UTF_8));
        }
        initial.getAsyncResult(5000L);
        MvcResult dispatched = mockMvc.perform(asyncDispatch(initial)).andReturn();
        String content = dispatched.getResponse().getContentAsString(StandardCharsets.UTF_8);
        if (content.isEmpty()) {
            content = initial.getResponse().getContentAsString(StandardCharsets.UTF_8);
        }
        return new SseResponse(dispatched.getResponse().getStatus(), dispatched.getResponse().getContentType(),
                content);
    }

    private List<SseFrame> parseFrames(String body) throws Exception {
        List<SseFrame> frames = new ArrayList<>();
        String id = null;
        String event = null;
        StringBuilder data = new StringBuilder();
        for (String line : body.split("\\r?\\n")) {
            if (line.isEmpty()) {
                if (id != null || event != null || data.length() > 0) {
                    frames.add(toFrame(id, event, data.toString()));
                }
                id = null;
                event = null;
                data.setLength(0);
                continue;
            }
            if (line.startsWith("id:")) {
                id = line.substring(3).trim();
            } else if (line.startsWith("event:")) {
                event = line.substring(6).trim();
            } else if (line.startsWith("data:")) {
                if (data.length() > 0) {
                    data.append('\n');
                }
                data.append(line.substring(5).trim());
            }
        }
        if (id != null || event != null || data.length() > 0) {
            frames.add(toFrame(id, event, data.toString()));
        }
        return frames;
    }

    private SseFrame toFrame(String id, String event, String data) throws Exception {
        JsonNode node = data == null || data.isBlank() ? null : objectMapper.readTree(data);
        return new SseFrame(id, event, node);
    }

    private static List<String> toolNames(JsonNode response) {
        assertTrue(response.path("error").isMissingNode() || response.path("error").isNull(),
                "tools/list 不应返回错误: " + response.path("error"));
        List<String> names = new ArrayList<>();
        for (JsonNode tool : response.path("result").path("tools")) {
            names.add(tool.path("name").asText());
        }
        return names;
    }

    private MvcResult getCall(String path, String tenantId) throws Exception {
        return mockMvc.perform(MockMvcRequestBuilders.get(path)
                        .header(TraceFilter.HEADER_TENANT_ID, tenantId)
                        .header(TraceFilter.HEADER_USER_ID, "console-user"))
                .andReturn();
    }

    private MvcResult postJson(String path, String tenantId, Object body) throws Exception {
        MockHttpServletRequestBuilder builder = MockMvcRequestBuilders.post(path)
                .header(TraceFilter.HEADER_TENANT_ID, tenantId)
                .header(TraceFilter.HEADER_USER_ID, "console-user")
                .contentType(MediaType.APPLICATION_JSON);
        if (body != null) {
            builder.content(objectMapper.writeValueAsString(body));
        }
        return mockMvc.perform(builder).andReturn();
    }

    private MvcResult postRawJson(String path, String tenantId, String rawJson) throws Exception {
        return mockMvc.perform(MockMvcRequestBuilders.post(path)
                        .header(TraceFilter.HEADER_TENANT_ID, tenantId)
                        .header(TraceFilter.HEADER_USER_ID, "console-user")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(rawJson))
                .andReturn();
    }

    private JsonNode agUiEvents(String tenantId, String executionId) throws Exception {
        MvcResult result = getCall("/api/protocol/agui/runs/" + executionId + "/events", tenantId);
        assertEquals(200, result.getResponse().getStatus(),
                "查询 AG-UI 事件失败: " + result.getResponse().getContentAsString(StandardCharsets.UTF_8));
        return json(result).path("events");
    }

    private JsonNode awaitAgUiEvent(String tenantId, String executionId, String type, long timeoutMillis)
            throws Exception {
        long deadline = System.currentTimeMillis() + timeoutMillis;
        JsonNode events = null;
        while (System.currentTimeMillis() < deadline) {
            MvcResult result = getCall("/api/protocol/agui/runs/" + executionId + "/events", tenantId);
            int status = result.getResponse().getStatus();
            if (status == 200) {
                events = json(result).path("events");
                JsonNode matched = findByField(events, "type", type);
                if (matched != null) {
                    return matched;
                }
            }
            Thread.sleep(20);
        }
        throw new AssertionError("等待 AG-UI 事件超时: " + type + " @ " + executionId
                + "，当前事件: " + (events == null ? "无" : events.toString()));
    }

    private JsonNode json(MvcResult result) throws Exception {
        return objectMapper.readTree(result.getResponse().getContentAsString(StandardCharsets.UTF_8));
    }

    private void assertError(MvcResult result, int code, String errorCode) throws Exception {
        JsonNode error = json(result).path("error");
        assertEquals(code, error.path("code").asInt());
        assertEquals(errorCode, error.path("errorCode").asText());
    }

    private static JsonNode findByField(JsonNode items, String field, String value) {
        if (items == null || !items.isArray()) {
            return null;
        }
        for (JsonNode item : items) {
            if (value.equals(item.path(field).asText())) {
                return item;
            }
        }
        return null;
    }

    private static String textOrNull(JsonNode node) {
        return node != null && node.isTextual() ? node.asText() : null;
    }

    private static String uniqueSuffix() {
        return UUID.randomUUID().toString().replace("-", "").substring(0, 8);
    }

    private record SseFrame(String id, String event, JsonNode data) {
    }

    private record SseResponse(int status, String contentType, String body) {
    }
}
