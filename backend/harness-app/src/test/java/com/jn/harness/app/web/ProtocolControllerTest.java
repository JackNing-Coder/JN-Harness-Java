package com.jn.harness.app.web;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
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

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 阶段 9（9.1-9.6）协议适配 REST 入口集成测试：
 * 覆盖 MCP JSON-RPC/SSE 入口、通用 SSE 事件流续传、A2A 名片发现/任务/链式协同、
 * AG-UI 异步运行/事件查询/事件流订阅与上行命令，以及统一租户隔离、参数校验与协议错误隔离。
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("local")
class ProtocolControllerTest {

    private static final String DEMO_TENANT = "demo-tenant";
    private static final String OTHER_TENANT = "other-tenant";
    private static final String MCP_BASE = "/api/protocol/mcp";
    private static final String SSE_BASE = "/api/protocol/sse";
    private static final String A2A_BASE = "/api/protocol/a2a";
    private static final String AGUI_BASE = "/api/protocol/agui";
    private static final String EXEC_BASE = "/api/agents/executions";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    // ------------------------------------------------------------------ MCP

    @Test
    void mcpEndpointValidatesTenantAndServesInitializeToolsAndSseFrames() throws Exception {
        // 缺少租户头
        JsonNode missingTenant = json(mockMvc.perform(post(MCP_BASE)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\"}"))
                .andExpect(status().isBadRequest())
                .andReturn());
        assertEquals(40001, missingTenant.path("error").path("code").asInt());
        assertEquals("VALIDATION_ERROR", missingTenant.path("error").path("errorCode").asText());
        assertEquals(TraceFilter.HEADER_TENANT_ID,
                missingTenant.path("error").path("details").path("header").asText());

        // 非法角色头
        JsonNode badRole = json(mockMvc.perform(jsonPost(MCP_BASE, DEMO_TENANT,
                        "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\"}")
                        .header(ProtocolRequestSupport.HEADER_ROLE, "SUPER_ROOT"))
                .andExpect(status().isBadRequest())
                .andReturn());
        assertEquals("VALIDATION_ERROR", badRole.path("error").path("errorCode").asText());
        assertEquals("role", badRole.path("error").path("details").path("field").asText());

        // initialize 握手并沿用 trace 过滤器上下文
        String traceId = "trace-api-mcp-" + uniqueSuffix();
        MvcResult initResult = mockMvc.perform(jsonPost(MCP_BASE, DEMO_TENANT,
                        "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":{}}")
                        .header(TraceFilter.HEADER_TRACE_ID, traceId)
                        .header(TraceFilter.HEADER_USER_ID, "u-api-mcp")
                        .header(ProtocolRequestSupport.HEADER_AGENT_ID, "mcp-api-agent")
                        .header(ProtocolRequestSupport.HEADER_EXECUTION_ID, "exec-api-mcp"))
                .andExpect(status().isOk())
                .andExpect(header().exists(TraceFilter.HEADER_TRACE_ID))
                .andReturn();
        JsonNode init = json(initResult);
        assertEquals("2.0", init.path("jsonrpc").asText());
        assertEquals(1, init.path("id").asInt());
        assertEquals("2024-11-05", init.path("result").path("protocolVersion").asText());
        assertEquals("jn-harness-mcp", init.path("result").path("serverInfo").path("name").asText());
        assertEquals("1.0.0", init.path("result").path("serverInfo").path("version").asText());
        assertFalse(init.path("result").path("capabilities").path("tools").path("listChanged").asBoolean());

        // tools/list 按角色裁剪可见性
        JsonNode userTools = json(mockMvc.perform(jsonPost(MCP_BASE, DEMO_TENANT,
                        "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/list\"}"))
                .andExpect(status().isOk())
                .andReturn());
        List<String> userNames = toolNames(userTools);
        assertTrue(userNames.containsAll(List.of(
                "evidence_search", "graph_query", "conclusion_persist", "report_generate")),
                "普通用户应可见 L0/L1 平台工具: " + userNames);
        assertFalse(userNames.contains("jmeter_stress_trigger"),
                "普通用户不应看到 L2 工具: " + userNames);

        JsonNode adminTools = json(mockMvc.perform(jsonPost(MCP_BASE, DEMO_TENANT,
                        "{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"tools/list\"}")
                        .header(ProtocolRequestSupport.HEADER_ROLE, "TENANT_ADMIN"))
                .andExpect(status().isOk())
                .andReturn());
        List<String> adminNames = toolNames(adminTools);
        assertTrue(adminNames.contains("jmeter_stress_trigger"),
                "租户管理员应可见 L2 工具: " + adminNames);
        assertTrue(adminNames.contains("evidence_search"));

        // Accept 含 text/event-stream 时以单帧 SSE 响应
        MvcResult sseResult = mockMvc.perform(jsonPost(MCP_BASE, DEMO_TENANT,
                        "{\"jsonrpc\":\"2.0\",\"id\":9,\"method\":\"ping\"}")
                        .header(HttpHeaders.ACCEPT, "application/json, text/event-stream"))
                .andExpect(status().isOk())
                .andReturn();
        assertNotNull(sseResult.getResponse().getContentType());
        assertTrue(sseResult.getResponse().getContentType().contains("text/event-stream"),
                "SSE 响应内容类型不正确: " + sseResult.getResponse().getContentType());
        String body = sseResult.getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertTrue(body.startsWith("event: message\n") || body.contains("event: message"),
                "MCP SSE 帧应包含 message 事件: " + body);
        JsonNode frame = sseMessageData(body);
        assertEquals("2.0", frame.path("jsonrpc").asText());
        assertEquals(9, frame.path("id").asInt());
        assertTrue(frame.path("result").isObject());

        // 非法 JSON：MCP HTTP 语义返回 200 + JSON-RPC 解析错误
        JsonNode parseError = json(mockMvc.perform(jsonPost(MCP_BASE, DEMO_TENANT, "{not-json"))
                .andExpect(status().isOk())
                .andReturn());
        assertEquals(-32700, parseError.path("error").path("code").asInt());
        assertTrue(parseError.path("error").path("message").asText().contains("JSON 解析失败"));
    }

    @Test
    void mcpEndpointCallsToolsThroughGovernanceAndReturnsStructuredOutcome() throws Exception {
        String traceId = "trace-api-mcp-call-" + uniqueSuffix();
        JsonNode evidence = json(mockMvc.perform(jsonPost(MCP_BASE, DEMO_TENANT,
                        "{\"jsonrpc\":\"2.0\",\"id\":11,\"method\":\"tools/call\",\"params\":{"
                                + "\"name\":\"evidence_search\",\"arguments\":{\"query\":\"登录认证 安全基线\"}}}")
                        .header(TraceFilter.HEADER_TRACE_ID, traceId)
                        .header(TraceFilter.HEADER_USER_ID, "u-api-mcp-call")
                        .header(ProtocolRequestSupport.HEADER_AGENT_ID, "mcp-api-agent")
                        .header(ProtocolRequestSupport.HEADER_EXECUTION_ID, "exec-api-mcp-call"))
                .andExpect(status().isOk())
                .andExpect(header().string(TraceFilter.HEADER_TRACE_ID, traceId))
                .andReturn());
        assertTrue(evidence.path("error").isMissingNode() || evidence.path("error").isNull());
        JsonNode evidenceResult = evidence.path("result");
        assertFalse(evidenceResult.path("isError").asBoolean());
        assertEquals("text", evidenceResult.path("content").get(0).path("type").asText());
        assertTrue(evidenceResult.path("content").get(0).path("text").asText().contains("evidenceIds"));
        assertEquals("登录认证 安全基线", evidenceResult.path("structuredContent").path("query").asText());
        assertEquals("L0", evidenceResult.path("riskLevel").asText());

        // 普通用户调用 L2 工具：命中拒绝规则，工具不执行
        String l2Call = "{\"jsonrpc\":\"2.0\",\"id\":12,\"method\":\"tools/call\",\"params\":{"
                + "\"name\":\"jmeter_stress_trigger\",\"arguments\":{\"target\":\"https://staging.example.test/api\"}}}";
        JsonNode userL2 = json(mockMvc.perform(jsonPost(MCP_BASE, DEMO_TENANT, l2Call))
                .andExpect(status().isOk())
                .andReturn());
        assertEquals(-32001, userL2.path("error").path("code").asInt());
        assertEquals("jmeter_stress_trigger", userL2.path("error").path("data").path("toolId").asText());
        assertEquals("FORBIDDEN", userL2.path("error").path("data").path("harnessErrorCode").asText());

        // 租户管理员调用 L2 工具：进入人工审批节点
        JsonNode adminL2 = json(mockMvc.perform(jsonPost(MCP_BASE, DEMO_TENANT, l2Call)
                        .header(ProtocolRequestSupport.HEADER_ROLE, "TENANT_ADMIN"))
                .andExpect(status().isOk())
                .andReturn());
        assertEquals(-32006, adminL2.path("error").path("code").asInt());
        assertEquals("工具调用需要人工审批", adminL2.path("error").path("message").asText());
        assertEquals("APPROVAL_REQUIRED",
                adminL2.path("error").path("data").path("harnessErrorCode").asText());
        assertEquals("L2", adminL2.path("error").path("data").path("riskLevel").asText());
        assertFalse(adminL2.path("error").path("data").path("approvalTaskId").asText().isBlank());
    }

    // ------------------------------------------------------------------ SSE

    @Test
    void sseEndpointReplaysTerminalExecutionResumesAndIsolatesTenants() throws Exception {
        String suffix = uniqueSuffix();
        String sessionId = "sess-sse-" + suffix;
        JsonNode submitted = json(mockMvc.perform(jsonPost(EXEC_BASE, DEMO_TENANT,
                        objectMapper.writeValueAsString(Map.of(
                                "agentId", "report-gen",
                                "sessionId", sessionId,
                                "input", "SSE 协议对接验证 " + suffix)))
                        .header(TraceFilter.HEADER_USER_ID, "u-api-sse")
                        .header(TraceFilter.HEADER_TRACE_ID, "trace-api-sse-" + suffix))
                .andExpect(status().isOk())
                .andReturn());
        String executionId = submitted.path("executionId").asText();
        assertFalse(executionId.isBlank());
        int expectedEvents = submitted.path("events").size();
        assertTrue(expectedEvents >= 4, "执行事件数量应足以验证续传: " + expectedEvents);

        // 终态历史全量回放
        SseResponse full = readSse(get(SSE_BASE + "/" + executionId)
                .header(TraceFilter.HEADER_TENANT_ID, DEMO_TENANT));
        assertEquals(200, full.status());
        assertTrue(String.valueOf(full.contentType()).contains("text/event-stream"),
                "SSE 响应内容类型应为 text/event-stream: " + full.contentType());
        List<SseFrame> frames = parseFrames(full.body());
        assertEquals(expectedEvents, frames.size());
        assertEquals("run.started", frames.get(0).event());
        assertEquals("run.finished", frames.get(frames.size() - 1).event());
        for (int i = 0; i < frames.size(); i++) {
            SseFrame frame = frames.get(i);
            assertEquals(executionId + ":" + (i + 1), frame.id());
            assertEquals(i + 1, frame.data().path("seq").asInt());
            assertEquals(executionId, frame.data().path("executionId").asText());
            assertEquals(DEMO_TENANT, frame.data().path("tenantId").asText());
            assertEquals("report-gen", frame.data().path("agentId").asText());
            assertEquals(sessionId, frame.data().path("sessionId").asText());
            assertFalse(frame.event().isBlank());
        }

        // Last-Event-ID 头续传：仅回放缺口事件
        SseResponse resumed = readSse(get(SSE_BASE + "/" + executionId)
                .header(TraceFilter.HEADER_TENANT_ID, DEMO_TENANT)
                .header(ProtocolRequestSupport.HEADER_LAST_EVENT_ID, executionId + ":2"));
        assertEquals(200, resumed.status());
        List<SseFrame> resumedFrames = parseFrames(resumed.body());
        assertEquals(expectedEvents - 2, resumedFrames.size());
        assertEquals(executionId + ":3", resumedFrames.get(0).id());
        assertEquals(3, resumedFrames.get(0).data().path("seq").asInt());
        for (SseFrame frame : resumedFrames) {
            assertTrue(frame.data().path("seq").asInt() > 2);
        }

        // 查询参数 lastEventId 续传
        SseResponse queried = readSse(get(SSE_BASE + "/" + executionId)
                .param("lastEventId", executionId + ":3")
                .header(TraceFilter.HEADER_TENANT_ID, DEMO_TENANT));
        assertEquals(200, queried.status());
        List<SseFrame> queriedFrames = parseFrames(queried.body());
        assertEquals(expectedEvents - 3, queriedFrames.size());
        assertEquals(4, queriedFrames.get(0).data().path("seq").asInt());

        // 非法 Last-Event-ID：执行标识不匹配与序号非法
        JsonNode mismatch = json(mockMvc.perform(get(SSE_BASE + "/" + executionId)
                        .header(TraceFilter.HEADER_TENANT_ID, DEMO_TENANT)
                        .header(ProtocolRequestSupport.HEADER_LAST_EVENT_ID, "other-exec:5"))
                .andExpect(status().isBadRequest())
                .andReturn());
        assertEquals("PROTOCOL_ERROR", mismatch.path("error").path("errorCode").asText());
        assertTrue(mismatch.path("error").path("message").asText()
                .contains("Last-Event-ID 与当前执行标识不匹配"));

        JsonNode badSeq = json(mockMvc.perform(get(SSE_BASE + "/" + executionId)
                        .header(TraceFilter.HEADER_TENANT_ID, DEMO_TENANT)
                        .header(ProtocolRequestSupport.HEADER_LAST_EVENT_ID, executionId + ":abc"))
                .andExpect(status().isBadRequest())
                .andReturn());
        assertEquals("PROTOCOL_ERROR", badSeq.path("error").path("errorCode").asText());
        assertTrue(badSeq.path("error").path("message").asText()
                .contains("Last-Event-ID 不是合法的事件序号"));

        // 跨租户与缺少租户
        JsonNode crossTenant = json(mockMvc.perform(get(SSE_BASE + "/" + executionId)
                        .header(TraceFilter.HEADER_TENANT_ID, OTHER_TENANT))
                .andExpect(status().isNotFound())
                .andReturn());
        assertEquals("NOT_FOUND", crossTenant.path("error").path("errorCode").asText());
        assertEquals(executionId, crossTenant.path("error").path("details").path("executionId").asText());
        assertEquals(OTHER_TENANT, crossTenant.path("error").path("details").path("tenantId").asText());

        JsonNode missingTenant = json(mockMvc.perform(get(SSE_BASE + "/" + executionId))
                .andExpect(status().isBadRequest())
                .andReturn());
        assertEquals("VALIDATION_ERROR", missingTenant.path("error").path("errorCode").asText());
    }

    // ------------------------------------------------------------------ A2A

    @Test
    void a2aEndpointExposesDiscoveryAndCardsWithTenantIsolation() throws Exception {
        JsonNode discovery = json(mockMvc.perform(get(A2A_BASE + "/agents")
                        .param("baseUrl", "http://agent.example.com")
                        .header(TraceFilter.HEADER_TENANT_ID, DEMO_TENANT))
                .andExpect(status().isOk())
                .andReturn());
        assertEquals(DEMO_TENANT, discovery.path("tenantId").asText());
        JsonNode agents = discovery.path("agents");
        assertTrue(agents.isArray() && agents.size() >= 6, "发现文档应列出内置 Agent: " + agents);
        JsonNode reportCard = findAgent(agents, "report-gen");
        assertNotNull(reportCard, "发现文档应包含报告生成 Agent");
        assertEquals("report-gen", reportCard.path("agentId").asText());
        assertEquals("1.0.0", reportCard.path("version").asText());
        assertEquals("report-gen", reportCard.path("logicalModel").asText());
        assertEquals("http://agent.example.com/api/protocol/a2a/tasks", reportCard.path("endpoint").asText());
        assertEquals("a2a", reportCard.path("capabilities").path("protocol").asText());
        assertTrue(reportCard.path("capabilities").path("permissionDecay").asBoolean());
        assertTrue(reportCard.path("capabilities").path("taskSend").asBoolean());
        assertTrue(toolListContains(reportCard.path("tools"), "evidence_search"));

        // 未传 baseUrl 时按当前请求地址推导基础地址
        JsonNode defaultDiscovery = json(mockMvc.perform(get(A2A_BASE + "/agents")
                        .header(TraceFilter.HEADER_TENANT_ID, DEMO_TENANT))
                .andExpect(status().isOk())
                .andReturn());
        JsonNode defaultCard = findAgent(defaultDiscovery.path("agents"), "report-gen");
        assertNotNull(defaultCard);
        String defaultEndpoint = defaultCard.path("endpoint").asText();
        assertTrue(defaultEndpoint.startsWith("http://localhost"), "应由请求地址推导基础地址: " + defaultEndpoint);
        assertTrue(defaultEndpoint.endsWith("/api/protocol/a2a/tasks"),
                "应拼接任务入口路径: " + defaultEndpoint);

        // 单卡查询与 baseUrl 尾斜杠归一
        JsonNode card = json(mockMvc.perform(get(A2A_BASE + "/agents/report-gen/card")
                        .param("baseUrl", "http://a2a.local:8080/")
                        .header(TraceFilter.HEADER_TENANT_ID, DEMO_TENANT))
                .andExpect(status().isOk())
                .andReturn());
        assertEquals("report-gen", card.path("agentId").asText());
        assertEquals("http://a2a.local:8080/api/protocol/a2a/tasks", card.path("endpoint").asText());
        assertEquals("report", card.path("domain").asText());

        // 未注册 Agent → 404
        JsonNode unknown = json(mockMvc.perform(get(A2A_BASE + "/agents/ghost-agent/card")
                        .header(TraceFilter.HEADER_TENANT_ID, DEMO_TENANT))
                .andExpect(status().isNotFound())
                .andReturn());
        assertEquals("NOT_FOUND", unknown.path("error").path("errorCode").asText());
        assertEquals("ghost-agent", unknown.path("error").path("details").path("agentId").asText());

        // 未启用租户 → 403
        JsonNode forbidden = json(mockMvc.perform(get(A2A_BASE + "/agents/report-gen/card")
                        .header(TraceFilter.HEADER_TENANT_ID, OTHER_TENANT))
                .andExpect(status().isForbidden())
                .andReturn());
        assertEquals("FORBIDDEN", forbidden.path("error").path("errorCode").asText());
        assertEquals(OTHER_TENANT, forbidden.path("error").path("details").path("tenantId").asText());
        assertEquals("report-gen", forbidden.path("error").path("details").path("agentId").asText());

        // 缺少租户 → 400
        mockMvc.perform(get(A2A_BASE + "/agents")).andExpect(status().isBadRequest());
    }

    @Test
    void a2aEndpointSendsTasksQueriesResultsAndRunsChain() throws Exception {
        String suffix = uniqueSuffix();
        String traceId = "trace-api-a2a-" + suffix;
        String chainId = "chain-api-a2a-" + suffix;
        Map<String, Object> taskBody = new LinkedHashMap<>();
        taskBody.put("targetAgentId", "report-gen");
        taskBody.put("input", "A2A 任务接口对接验证 " + suffix);
        taskBody.put("traceId", traceId);
        taskBody.put("chainId", chainId);
        taskBody.put("requestedBudget", 30);
        taskBody.put("requestedTools", List.of("evidence_search"));
        taskBody.put("requestedPermissions", List.of("read"));

        JsonNode task = json(mockMvc.perform(jsonPost(A2A_BASE + "/tasks", DEMO_TENANT,
                        objectMapper.writeValueAsString(taskBody))
                        .header(TraceFilter.HEADER_USER_ID, "u-api-a2a"))
                .andExpect(status().isOk())
                .andReturn());
        String taskId = task.path("taskId").asText();
        assertTrue(taskId.startsWith("a2a-"), "应返回任务标识: " + taskId);
        assertEquals("COMPLETED", task.path("status").asText());
        assertEquals("a2a-gateway", task.path("sourceAgentId").asText());
        assertEquals("report-gen", task.path("targetAgentId").asText());
        assertEquals(DEMO_TENANT, task.path("tenantId").asText());
        assertEquals("u-api-a2a", task.path("userId").asText());
        assertEquals(traceId, task.path("traceId").asText());
        assertEquals(chainId, task.path("chainId").asText());
        assertEquals(1, task.path("depth").asInt());
        assertEquals(30, task.path("budget").asInt());
        assertTrue(task.path("permissions").toString().contains("read"));
        assertTrue(task.path("allowedTools").toString().contains("evidence_search"));
        assertFalse(task.path("allowedTools").toString().contains("\"*\""));
        assertTrue(task.path("result").asText().contains("确定性模型桩"));
        assertTrue(task.path("failureNode").isNull() || task.path("failureNode").isMissingNode());
        assertFalse(task.path("executionId").asText().isBlank());
        assertTrue(task.path("finishedAtMillis").asLong() >= task.path("createdAtMillis").asLong());

        // 任务查询与租户隔离
        JsonNode queried = json(mockMvc.perform(get(A2A_BASE + "/tasks/" + taskId)
                        .header(TraceFilter.HEADER_TENANT_ID, DEMO_TENANT))
                .andExpect(status().isOk())
                .andReturn());
        assertEquals(taskId, queried.path("taskId").asText());
        assertEquals("COMPLETED", queried.path("status").asText());
        JsonNode crossTask = json(mockMvc.perform(get(A2A_BASE + "/tasks/" + taskId)
                        .header(TraceFilter.HEADER_TENANT_ID, OTHER_TENANT))
                .andExpect(status().isNotFound())
                .andReturn());
        assertEquals("NOT_FOUND", crossTask.path("error").path("errorCode").asText());
        assertEquals(taskId, crossTask.path("error").path("details").path("taskId").asText());

        // 目标 Agent 不存在：任务记录失败节点与错误码
        Map<String, Object> ghostBody = new LinkedHashMap<>();
        ghostBody.put("targetAgentId", "ghost-agent");
        ghostBody.put("input", "不存在的目标 Agent");
        JsonNode ghost = json(mockMvc.perform(jsonPost(A2A_BASE + "/tasks", DEMO_TENANT,
                        objectMapper.writeValueAsString(ghostBody)))
                .andExpect(status().isOk())
                .andReturn());
        assertEquals("FAILED", ghost.path("status").asText());
        assertEquals("ghost-agent", ghost.path("failureNode").asText());
        assertEquals("NOT_FOUND", ghost.path("errorCode").asText());
        assertTrue(ghost.path("failureReason").asText().contains("未注册"));

        // 缺少租户头
        JsonNode missingTenant = json(mockMvc.perform(post(A2A_BASE + "/tasks")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(ghostBody)))
                .andExpect(status().isBadRequest())
                .andReturn());
        assertEquals("VALIDATION_ERROR", missingTenant.path("error").path("errorCode").asText());

        // 链式协同：解析—测评—一致性—评分
        String chainTrace = "trace-api-chain-" + suffix;
        Map<String, Object> chainBody = new LinkedHashMap<>();
        chainBody.put("input", "资料入库 2026Q1 资料 " + suffix);
        chainBody.put("traceId", chainTrace);
        chainBody.put("permissions", List.of("read"));
        chainBody.put("allowedTools", List.of("evidence_search"));
        chainBody.put("budget", 50);
        JsonNode chain = json(mockMvc.perform(jsonPost(A2A_BASE + "/chains", DEMO_TENANT,
                        objectMapper.writeValueAsString(chainBody))
                        .header(TraceFilter.HEADER_USER_ID, "u-api-chain"))
                .andExpect(status().isOk())
                .andReturn());
        String resultChainId = chain.path("chainId").asText();
        assertTrue(resultChainId.startsWith("chain-"));
        assertEquals("COMPLETED", chain.path("status").asText());
        assertEquals(DEMO_TENANT, chain.path("tenantId").asText());
        assertEquals("u-api-chain", chain.path("userId").asText());
        assertEquals(chainTrace, chain.path("traceId").asText());
        assertTrue(chain.path("finalResult").asText().contains("确定性模型桩"));
        JsonNode chainTasks = chain.path("tasks");
        assertEquals(4, chainTasks.size());
        List<String> expectedAgents = List.of(
                "parse-agent", "assessment-agent", "consistency-agent", "scoring-agent");
        String previousTaskId = null;
        for (int i = 0; i < chainTasks.size(); i++) {
            JsonNode step = chainTasks.get(i);
            assertEquals(expectedAgents.get(i), step.path("targetAgentId").asText());
            assertEquals("COMPLETED", step.path("status").asText());
            assertEquals(resultChainId, step.path("chainId").asText());
            assertEquals(chainTrace, step.path("traceId").asText());
            assertEquals(i + 1, step.path("depth").asInt());
            assertTrue(step.path("budget").asLong() <= 50L);
            if (previousTaskId == null) {
                assertTrue(step.path("parentTaskId").isNull() || step.path("parentTaskId").isMissingNode());
            } else {
                assertEquals(previousTaskId, step.path("parentTaskId").asText());
            }
            previousTaskId = step.path("taskId").asText();
        }

        // 链路查询与租户隔离
        JsonNode queriedChain = json(mockMvc.perform(get(A2A_BASE + "/chains/" + resultChainId)
                        .header(TraceFilter.HEADER_TENANT_ID, DEMO_TENANT))
                .andExpect(status().isOk())
                .andReturn());
        assertEquals(DEMO_TENANT, queriedChain.path("tenantId").asText());
        assertEquals(resultChainId, queriedChain.path("chainId").asText());
        assertEquals(4, queriedChain.path("tasks").size());

        JsonNode crossChain = json(mockMvc.perform(get(A2A_BASE + "/chains/" + resultChainId)
                        .header(TraceFilter.HEADER_TENANT_ID, OTHER_TENANT))
                .andExpect(status().isNotFound())
                .andReturn());
        assertEquals("NOT_FOUND", crossChain.path("error").path("errorCode").asText());
        JsonNode unknownChain = json(mockMvc.perform(get(A2A_BASE + "/chains/chain-missing-" + suffix)
                        .header(TraceFilter.HEADER_TENANT_ID, DEMO_TENANT))
                .andExpect(status().isNotFound())
                .andReturn());
        assertEquals("NOT_FOUND", unknownChain.path("error").path("errorCode").asText());
        assertEquals("chain-missing-" + suffix,
                unknownChain.path("error").path("details").path("chainId").asText());
    }

    // ------------------------------------------------------------------ AG-UI

    @Test
    void agUiEndpointStartsRunQueriesEventsAndStreamsWithResume() throws Exception {
        String suffix = uniqueSuffix();
        String sessionId = "sess-api-agui-" + suffix;
        String traceId = "trace-api-agui-" + suffix;
        Map<String, Object> runBody = new LinkedHashMap<>();
        runBody.put("agentId", "rag-chat");
        runBody.put("input", "所得税政策问答 " + suffix);
        runBody.put("sessionId", sessionId);
        runBody.put("traceId", traceId);
        JsonNode started = json(mockMvc.perform(jsonPost(AGUI_BASE + "/runs", DEMO_TENANT,
                        objectMapper.writeValueAsString(runBody))
                        .header(TraceFilter.HEADER_USER_ID, "u-api-agui"))
                .andExpect(status().isOk())
                .andReturn());
        String executionId = started.path("executionId").asText();
        assertTrue(executionId.startsWith("exec-"));
        assertEquals("rag-chat", started.path("agentId").asText());
        assertEquals(sessionId, started.path("sessionId").asText());
        assertEquals(DEMO_TENANT, started.path("tenantId").asText());
        assertEquals(traceId, started.path("traceId").asText());
        assertEquals("RUNNING", started.path("status").asText());

        JsonNode eventsBody = awaitRunFinished(executionId);
        assertEquals(executionId, eventsBody.path("executionId").asText());
        assertEquals(DEMO_TENANT, eventsBody.path("tenantId").asText());
        assertFalse(eventsBody.path("active").asBoolean());
        assertFalse(eventsBody.path("pendingApproval").asBoolean());
        JsonNode events = eventsBody.path("events");
        int expectedEvents = events.size();
        assertTrue(expectedEvents >= 4, "AG-UI 事件数量应足以验证续传: " + expectedEvents);
        assertEquals("run.started", events.get(0).path("type").asText());
        JsonNode terminal = events.get(expectedEvents - 1);
        assertEquals("run.finished", terminal.path("type").asText());
        assertEquals("COMPLETED", terminal.path("data").path("status").asText());
        boolean hasConclusion = false;
        for (int i = 0; i < expectedEvents; i++) {
            JsonNode event = events.get(i);
            assertEquals(i + 1, event.path("seq").asInt());
            assertEquals(executionId + ":" + (i + 1), event.path("eventId").asText());
            assertEquals(executionId, event.path("executionId").asText());
            assertEquals(DEMO_TENANT, event.path("data").path("tenantId").asText());
            assertEquals(traceId, event.path("data").path("traceId").asText());
            assertEquals("rag-chat", event.path("data").path("agentId").asText());
            assertEquals(sessionId, event.path("data").path("sessionId").asText());
            if ("run.conclusion".equals(event.path("type").asText())) {
                hasConclusion = true;
            }
        }
        assertTrue(hasConclusion, "AG-UI 事件流应包含结论事件");

        // 事件流订阅：终态历史回放后自动结束
        SseResponse full = readSse(get(AGUI_BASE + "/runs/" + executionId + "/events/stream")
                .header(TraceFilter.HEADER_TENANT_ID, DEMO_TENANT));
        assertEquals(200, full.status());
        assertTrue(String.valueOf(full.contentType()).contains("text/event-stream"));
        List<SseFrame> frames = parseFrames(full.body());
        assertEquals(expectedEvents, frames.size());
        assertEquals("run.started", frames.get(0).event());
        assertEquals("run.finished", frames.get(frames.size() - 1).event());
        for (int i = 0; i < frames.size(); i++) {
            assertEquals(executionId + ":" + (i + 1), frames.get(i).id());
            assertEquals(executionId, frames.get(i).data().path("executionId").asText());
            assertEquals(DEMO_TENANT, frames.get(i).data().path("tenantId").asText());
        }

        SseResponse resumed = readSse(get(AGUI_BASE + "/runs/" + executionId + "/events/stream")
                .header(TraceFilter.HEADER_TENANT_ID, DEMO_TENANT)
                .header(ProtocolRequestSupport.HEADER_LAST_EVENT_ID, executionId + ":2"));
        assertEquals(200, resumed.status());
        List<SseFrame> resumedFrames = parseFrames(resumed.body());
        assertEquals(expectedEvents - 2, resumedFrames.size());
        for (SseFrame frame : resumedFrames) {
            assertTrue(frame.data().path("seq").asInt() > 2);
        }

        // 跨租户查询与非法续传标识
        JsonNode crossTenantEvents = json(mockMvc.perform(get(AGUI_BASE + "/runs/" + executionId + "/events")
                        .header(TraceFilter.HEADER_TENANT_ID, OTHER_TENANT))
                .andExpect(status().isNotFound())
                .andReturn());
        assertEquals("NOT_FOUND", crossTenantEvents.path("error").path("errorCode").asText());
        JsonNode crossTenantStream = json(mockMvc.perform(get(AGUI_BASE + "/runs/" + executionId + "/events/stream")
                        .header(TraceFilter.HEADER_TENANT_ID, OTHER_TENANT))
                .andExpect(status().isNotFound())
                .andReturn());
        assertEquals("NOT_FOUND", crossTenantStream.path("error").path("errorCode").asText());
        JsonNode badLastEvent = json(mockMvc.perform(get(AGUI_BASE + "/runs/" + executionId + "/events/stream")
                        .header(TraceFilter.HEADER_TENANT_ID, DEMO_TENANT)
                        .header(ProtocolRequestSupport.HEADER_LAST_EVENT_ID, "other-exec:4"))
                .andExpect(status().isBadRequest())
                .andReturn());
        assertEquals("PROTOCOL_ERROR", badLastEvent.path("error").path("errorCode").asText());
    }

    @Test
    void agUiEndpointValidatesStartRequestsAndRejectsInvalidCommands() throws Exception {
        // 缺少租户头
        JsonNode missingTenant = json(mockMvc.perform(jsonPost(AGUI_BASE + "/runs", null,
                        "{\"agentId\":\"rag-chat\",\"input\":\"x\"}"))
                .andExpect(status().isBadRequest())
                .andReturn());
        assertEquals("VALIDATION_ERROR", missingTenant.path("error").path("errorCode").asText());
        assertEquals(TraceFilter.HEADER_TENANT_ID,
                missingTenant.path("error").path("details").path("header").asText());

        // 缺少 agentId / 缺少 input
        JsonNode missingAgent = json(mockMvc.perform(jsonPost(AGUI_BASE + "/runs", DEMO_TENANT,
                        "{\"input\":\"x\"}"))
                .andExpect(status().isBadRequest())
                .andReturn());
        assertEquals("VALIDATION_ERROR", missingAgent.path("error").path("errorCode").asText());
        assertEquals("agentId", missingAgent.path("error").path("details").path("field").asText());

        JsonNode missingInput = json(mockMvc.perform(jsonPost(AGUI_BASE + "/runs", DEMO_TENANT,
                        "{\"agentId\":\"rag-chat\"}"))
                .andExpect(status().isBadRequest())
                .andReturn());
        assertEquals("VALIDATION_ERROR", missingInput.path("error").path("errorCode").asText());
        assertEquals("input", missingInput.path("error").path("details").path("field").asText());

        // 未注册 Agent / 未启用租户 / 非法角色
        JsonNode unknownAgent = json(mockMvc.perform(jsonPost(AGUI_BASE + "/runs", DEMO_TENANT,
                        "{\"agentId\":\"ghost-agent\",\"input\":\"x\"}"))
                .andExpect(status().isNotFound())
                .andReturn());
        assertEquals("NOT_FOUND", unknownAgent.path("error").path("errorCode").asText());
        assertEquals("ghost-agent", unknownAgent.path("error").path("details").path("agentId").asText());

        JsonNode forbidden = json(mockMvc.perform(jsonPost(AGUI_BASE + "/runs", OTHER_TENANT,
                        "{\"agentId\":\"rag-chat\",\"input\":\"x\"}"))
                .andExpect(status().isForbidden())
                .andReturn());
        assertEquals("FORBIDDEN", forbidden.path("error").path("errorCode").asText());
        assertEquals(OTHER_TENANT, forbidden.path("error").path("details").path("tenantId").asText());

        JsonNode badRole = json(mockMvc.perform(jsonPost(AGUI_BASE + "/runs", DEMO_TENANT,
                        "{\"agentId\":\"rag-chat\",\"input\":\"x\"}")
                        .header(ProtocolRequestSupport.HEADER_ROLE, "SUPER_ROOT"))
                .andExpect(status().isBadRequest())
                .andReturn());
        assertEquals("VALIDATION_ERROR", badRole.path("error").path("errorCode").asText());
        assertEquals("role", badRole.path("error").path("details").path("field").asText());

        // 启动一次执行用于命令与跨租户校验
        String suffix = uniqueSuffix();
        JsonNode started = json(mockMvc.perform(jsonPost(AGUI_BASE + "/runs", DEMO_TENANT,
                        "{\"agentId\":\"report-gen\",\"input\":\"AG-UI 命令校验 " + suffix + "\"}"))
                .andExpect(status().isOk())
                .andReturn());
        String executionId = started.path("executionId").asText();
        awaitRunFinished(executionId);

        // 命令校验：执行标识不一致 / 非法 JSON / 不支持的命令类型 / 无待审批节点
        JsonNode mismatch = json(mockMvc.perform(jsonPost(AGUI_BASE + "/runs/" + executionId + "/commands",
                        DEMO_TENANT, "{\"type\":\"CONFIRM\",\"executionId\":\"other-exec\"}"))
                .andExpect(status().isBadRequest())
                .andReturn());
        assertEquals("PROTOCOL_ERROR", mismatch.path("error").path("errorCode").asText());
        assertTrue(mismatch.path("error").path("message").asText()
                .contains("AG-UI 命令执行标识与路径不一致"));

        JsonNode invalidJson = json(mockMvc.perform(jsonPost(AGUI_BASE + "/runs/" + executionId + "/commands",
                        DEMO_TENANT, "not-json"))
                .andExpect(status().isBadRequest())
                .andReturn());
        assertEquals("PROTOCOL_ERROR", invalidJson.path("error").path("errorCode").asText());
        assertTrue(invalidJson.path("error").path("message").asText().contains("不是合法 JSON"));

        JsonNode unknownType = json(mockMvc.perform(jsonPost(AGUI_BASE + "/runs/" + executionId + "/commands",
                        DEMO_TENANT, "{\"type\":\"UNKNOWN_CMD\"}"))
                .andExpect(status().isBadRequest())
                .andReturn());
        assertEquals("PROTOCOL_ERROR", unknownType.path("error").path("errorCode").asText());
        assertTrue(unknownType.path("error").path("message").asText()
                .contains("不支持的 AG-UI 命令类型"));

        JsonNode noPending = json(mockMvc.perform(jsonPost(AGUI_BASE + "/runs/" + executionId + "/commands",
                        DEMO_TENANT, "{\"type\":\"reject-approval\"}"))
                .andExpect(status().isNotFound())
                .andReturn());
        assertEquals("NOT_FOUND", noPending.path("error").path("errorCode").asText());
        assertTrue(noPending.path("error").path("message").asText()
                .contains("当前执行没有待处理的审批节点"));

        // 中断已完成执行：桥仍识别该执行通道并返回已发送中断信号
        JsonNode interrupt = json(mockMvc.perform(jsonPost(AGUI_BASE + "/runs/" + executionId + "/commands",
                        DEMO_TENANT, "{\"type\":\"interrupt\"}"))
                .andExpect(status().isOk())
                .andReturn());
        assertTrue(interrupt.path("accepted").asBoolean());
        assertEquals("INTERRUPT", interrupt.path("type").asText());
        assertEquals("INTERRUPTED", interrupt.path("status").asText());
        assertEquals("已发送执行中断信号", interrupt.path("message").asText());
        assertEquals(executionId, interrupt.path("executionId").asText());

        // 跨租户与缺少租户
        JsonNode crossTenant = json(mockMvc.perform(jsonPost(AGUI_BASE + "/runs/" + executionId + "/commands",
                        OTHER_TENANT, "{\"type\":\"interrupt\"}"))
                .andExpect(status().isNotFound())
                .andReturn());
        assertEquals("NOT_FOUND", crossTenant.path("error").path("errorCode").asText());

        JsonNode commandMissingTenant = json(mockMvc.perform(post(AGUI_BASE + "/runs/" + executionId + "/commands")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"type\":\"interrupt\"}"))
                .andExpect(status().isBadRequest())
                .andReturn());
        assertEquals("VALIDATION_ERROR", commandMissingTenant.path("error").path("errorCode").asText());
    }

    // ------------------------------------------------------------------ helpers

    private MockHttpServletRequestBuilder jsonPost(String path, String tenantId, String body) {
        MockHttpServletRequestBuilder builder = post(path)
                .contentType(MediaType.APPLICATION_JSON)
                .content(body);
        if (tenantId != null) {
            builder.header(TraceFilter.HEADER_TENANT_ID, tenantId);
        }
        return builder;
    }

    private JsonNode json(MvcResult result) throws Exception {
        return objectMapper.readTree(result.getResponse().getContentAsString(StandardCharsets.UTF_8));
    }

    private JsonNode awaitRunFinished(String executionId) throws Exception {
        long deadline = System.currentTimeMillis() + 5000L;
        JsonNode last = null;
        while (System.currentTimeMillis() < deadline) {
            last = json(mockMvc.perform(get(AGUI_BASE + "/runs/" + executionId + "/events")
                            .header(TraceFilter.HEADER_TENANT_ID, DEMO_TENANT))
                    .andExpect(status().isOk())
                    .andReturn());
            if (!last.path("active").asBoolean()) {
                return last;
            }
            Thread.sleep(20L);
        }
        throw new AssertionError("等待 AG-UI 执行结束超时: " + executionId + "，最后响应: " + last);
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

    private JsonNode sseMessageData(String body) throws Exception {
        boolean messageEvent = false;
        for (String line : body.split("\\r?\\n")) {
            if (line.startsWith("event:")) {
                assertEquals("message", line.substring(6).trim());
                messageEvent = true;
            }
            if (line.startsWith("data:")) {
                return objectMapper.readTree(line.substring(5).trim());
            }
        }
        throw new AssertionError("未找到 MCP SSE data 帧: " + body);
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

    private static JsonNode findAgent(JsonNode agents, String agentId) {
        for (JsonNode agent : agents) {
            if (agentId.equals(agent.path("agentId").asText())) {
                return agent;
            }
        }
        return null;
    }

    private static boolean toolListContains(JsonNode tools, String toolId) {
        for (JsonNode tool : tools) {
            if (toolId.equals(tool.asText())) {
                return true;
            }
        }
        return false;
    }

    private static String uniqueSuffix() {
        return UUID.randomUUID().toString().substring(0, 8);
    }

    private record SseFrame(String id, String event, JsonNode data) {
    }

    private record SseResponse(int status, String contentType, String body) {
    }
}
