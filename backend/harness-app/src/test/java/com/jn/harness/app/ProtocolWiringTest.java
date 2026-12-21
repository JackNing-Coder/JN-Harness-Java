package com.jn.harness.app;

import com.jn.harness.agent.catalog.AgentCatalog;
import com.jn.harness.agent.events.ExecutionEventStream;
import com.jn.harness.agent.execution.AgentRuntimeService;
import com.jn.harness.agent.loop.AgentResult;
import com.jn.harness.agent.loop.AgentStatus;
import com.jn.harness.agent.middleware.MiddlewareChain;
import com.jn.harness.agent.middleware.ToolApprovalInterceptor;
import com.jn.harness.agent.middleware.ToolGovernanceMiddleware;
import com.jn.harness.agent.tools.AgentToolRegistry;
import com.jn.harness.common.context.ActorRole;
import com.jn.harness.common.context.ExecutionContext;
import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.error.HarnessException;
import com.jn.harness.governance.decay.DecayService;
import com.jn.harness.governance.facade.GovernanceFacade;
import com.jn.harness.protocol.a2a.A2AChainCoordinator;
import com.jn.harness.protocol.a2a.A2AChainResult;
import com.jn.harness.protocol.a2a.A2ATask;
import com.jn.harness.protocol.a2a.A2ATaskService;
import com.jn.harness.protocol.a2a.A2ATaskStatus;
import com.jn.harness.protocol.a2a.AgentCard;
import com.jn.harness.protocol.a2a.AgentCardService;
import com.jn.harness.protocol.agui.AgUiBridge;
import com.jn.harness.protocol.agui.AgUiEvent;
import com.jn.harness.protocol.agui.AgUiRunHandle;
import com.jn.harness.protocol.agui.AgUiRunRequest;
import com.jn.harness.protocol.agui.AgUiRunService;
import com.jn.harness.protocol.mcp.McpClient;
import com.jn.harness.protocol.mcp.McpRequestContext;
import com.jn.harness.protocol.mcp.McpServer;
import com.jn.harness.protocol.mcp.McpToolImporter;
import com.jn.harness.protocol.sse.ProtocolEvent;
import com.jn.harness.protocol.sse.ProtocolEventMapper;
import com.jn.harness.protocol.sse.SsePushService;
import com.jn.harness.protocol.support.ProtocolTimeoutConfig;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 阶段 9（9.1-9.6）协议适配层装配集成测试：
 * 验证协议超时配置、SSE 推送器、MCP Server/Client 与工具导入器、A2A 名片/任务/链式协同、
 * AG-UI 事件桥与异步运行服务均由应用配置正确装配，并经由真实治理注册表与 Agent 运行时完成端到端行为。
 */
@SpringBootTest
@ActiveProfiles("local")
class ProtocolWiringTest {

    private static final String TENANT = "demo-tenant";

    @Autowired
    private ProtocolTimeoutConfig protocolTimeoutConfig;

    @Autowired
    private ProtocolEventMapper protocolEventMapper;

    @Autowired
    private SsePushService ssePushService;

    @Autowired
    private McpServer mcpServer;

    @Autowired
    private McpClient mcpClient;

    @Autowired
    private McpToolImporter mcpToolImporter;

    @Autowired
    private DecayService decayService;

    @Autowired
    private AgentCardService agentCardService;

    @Autowired
    private A2ATaskService a2aTaskService;

    @Autowired
    private A2AChainCoordinator a2aChainCoordinator;

    @Autowired
    private AgUiBridge agUiBridge;

    @Autowired
    private AgUiRunService agUiRunService;

    @Autowired
    private MiddlewareChain middlewareChain;

    @Autowired
    private AgentCatalog agentCatalog;

    @Autowired
    private AgentToolRegistry agentToolRegistry;

    @Autowired
    private GovernanceFacade governanceFacade;

    @Autowired
    private AgentRuntimeService agentRuntimeService;

    @Autowired
    private ExecutionEventStream executionEventStream;

    @Test
    void protocolBeansAreWiredWithConfiguredTimeoutsAndGovernanceMiddleware() {
        assertNotNull(protocolTimeoutConfig);
        assertNotNull(protocolEventMapper);
        assertNotNull(ssePushService);
        assertNotNull(mcpServer);
        assertNotNull(mcpClient);
        assertNotNull(mcpToolImporter);
        assertNotNull(decayService);
        assertNotNull(agentCardService);
        assertNotNull(a2aTaskService);
        assertNotNull(a2aChainCoordinator);
        assertNotNull(agUiBridge);
        assertNotNull(agUiRunService);
        assertNotNull(middlewareChain);
        assertNotNull(agentCatalog);
        assertNotNull(agentToolRegistry);
        assertNotNull(governanceFacade);
        assertNotNull(agentRuntimeService);
        assertNotNull(executionEventStream);

        // local 配置覆盖统一的协议超时参数（A2A 默认 240s 以容纳链节点真实模型调用（单节点 180s），见 F-11）
        assertEquals(ProtocolTimeoutConfig.of(5000, 240000, 5000, 30000), protocolTimeoutConfig);
        assertEquals(protocolTimeoutConfig, agUiBridge.config());
        assertSame(agUiBridge, agUiRunService.bridge());
        assertSame(agentToolRegistry, mcpServer.registry());

        // 审批拦截器已注入治理中间件链
        assertTrue(agUiBridge instanceof ToolApprovalInterceptor);
        assertTrue(middlewareChain.middlewares().stream()
                        .anyMatch(middleware -> middleware instanceof ToolGovernanceMiddleware),
                "中间件链应包含工具治理中间件: " + middlewareChain.middlewares());

        // A2A 链式协同 Agent 已在应用装配时注册到垂直 Agent 目录
        for (String agentId : A2AChainCoordinator.CHAIN_AGENTS) {
            assertTrue(agentCatalog.isRegistered(agentId), "链式协同 Agent 应已注册: " + agentId);
        }
    }

    @Test
    void mcpServerExposesToolsByRoleAndEnforcesGovernance() {
        McpRequestContext userContext = McpRequestContext.builder()
                .tenantId(TENANT)
                .userId("u-wire-mcp")
                .agentId("mcp-wire")
                .traceId("trace-wire-mcp")
                .executionId("exec-wire-mcp")
                .build();

        Map<String, Object> init = mcpServer.handleJson(
                "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":{}}", userContext);
        assertNull(init.get("error"));
        Map<String, Object> initResult = map(init.get("result"));
        assertEquals(McpServer.PROTOCOL_VERSION, initResult.get("protocolVersion"));
        assertEquals(McpServer.SERVER_NAME, map(initResult.get("serverInfo")).get("name"));
        assertEquals("1.0.0", map(initResult.get("serverInfo")).get("version"));
        assertEquals(Boolean.FALSE, map(map(initResult.get("capabilities")).get("tools")).get("listChanged"));

        // 普通租户用户：可见 L0/L1 平台工具，L2 工具被治理门面裁剪
        List<Map<String, Object>> userTools = toolsOf(
                mcpServer.handleJson("{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/list\"}", userContext));
        List<String> userToolNames = userTools.stream().map(tool -> String.valueOf(tool.get("name"))).toList();
        assertTrue(userToolNames.containsAll(List.of(
                "evidence_search", "graph_query", "conclusion_persist", "report_generate")),
                "普通用户应可见 L0/L1 平台工具: " + userToolNames);
        assertFalse(userToolNames.contains("jmeter_stress_trigger"),
                "普通用户不应看到 L2 工具: " + userToolNames);
        Map<String, Object> evidenceTool = userTools.stream()
                .filter(tool -> "evidence_search".equals(tool.get("name"))).findFirst().orElseThrow();
        assertEquals("L0", evidenceTool.get("riskLevel"));
        assertEquals("tenant", evidenceTool.get("resourceScope"));
        assertNotNull(evidenceTool.get("inputSchema"));

        // 租户管理员：可见 L2 平台工具
        McpRequestContext adminContext = McpRequestContext.builder()
                .tenantId(TENANT)
                .userId("admin-wire-mcp")
                .agentId("mcp-wire")
                .role(ActorRole.TENANT_ADMIN)
                .traceId("trace-wire-mcp")
                .executionId("exec-wire-mcp-admin")
                .build();
        List<String> adminToolNames = toolsOf(
                mcpServer.handleJson("{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"tools/list\"}", adminContext))
                .stream().map(tool -> String.valueOf(tool.get("name"))).toList();
        assertTrue(adminToolNames.contains("jmeter_stress_trigger"),
                "租户管理员应可见 L2 工具: " + adminToolNames);
        assertTrue(adminToolNames.containsAll(List.of("evidence_search", "report_generate")));

        // L0 证据检索：治理放行并返回结构化工具结果
        Map<String, Object> evidenceCall = mcpServer.handleJson(
                "{\"jsonrpc\":\"2.0\",\"id\":4,\"method\":\"tools/call\",\"params\":{"
                        + "\"name\":\"evidence_search\",\"arguments\":{\"query\":\"登录认证 安全基线\"}}}",
                userContext);
        assertNull(evidenceCall.get("error"));
        Map<String, Object> evidenceResult = map(evidenceCall.get("result"));
        assertEquals(Boolean.FALSE, evidenceResult.get("isError"));
        List<Object> content = list(evidenceResult.get("content"));
        assertEquals(1, content.size());
        assertEquals("text", map(content.get(0)).get("type"));
        assertTrue(String.valueOf(map(content.get(0)).get("text")).contains("evidenceIds"),
                "工具结果文本应包含证据标识列表: " + map(content.get(0)).get("text"));
        Map<String, Object> structured = map(evidenceResult.get("structuredContent"));
        assertEquals("登录认证 安全基线", structured.get("query"));
        assertTrue(structured.get("evidenceIds") instanceof List<?>,
                "结构化结果应包含证据标识数组: " + structured.get("evidenceIds"));

        // 普通用户调用 L2 工具：命中拒绝规则并返回 MCP 治理错误
        String l2Args = "\"params\":{\"name\":\"jmeter_stress_trigger\","
                + "\"arguments\":{\"target\":\"https://staging.example.test/api\"}}";
        Map<String, Object> userL2 = mcpServer.handleJson(
                "{\"jsonrpc\":\"2.0\",\"id\":5,\"method\":\"tools/call\"," + l2Args + "}", userContext);
        assertNull(userL2.get("result"));
        Map<String, Object> userL2Error = map(userL2.get("error"));
        assertEquals(-32001, intOf(userL2Error.get("code")));
        Map<String, Object> userL2Data = map(userL2Error.get("data"));
        assertEquals("jmeter_stress_trigger", userL2Data.get("toolId"));
        assertEquals("FORBIDDEN", userL2Data.get("harnessErrorCode"));

        // 租户管理员调用 L2 工具：进入人工审批节点，不直接执行工具
        Map<String, Object> adminL2 = mcpServer.handleJson(
                "{\"jsonrpc\":\"2.0\",\"id\":6,\"method\":\"tools/call\"," + l2Args + "}", adminContext);
        Map<String, Object> adminL2Error = map(adminL2.get("error"));
        assertEquals(-32006, intOf(adminL2Error.get("code")));
        assertEquals("工具调用需要人工审批", adminL2Error.get("message"));
        Map<String, Object> adminL2Data = map(adminL2Error.get("data"));
        assertEquals("APPROVAL_REQUIRED", adminL2Data.get("harnessErrorCode"));
        assertEquals("L2", adminL2Data.get("riskLevel"));
        assertNotNull(adminL2Data.get("approvalTaskId"));
        assertFalse(String.valueOf(adminL2Data.get("approvalTaskId")).isBlank());
    }

    @Test
    void a2aAgentCardsExposeCapabilitiesAndEnforceTenantIsolation() {
        List<AgentCard> cards = agentCardService.cards(TENANT, "http://agent.example.com");
        List<String> ids = cards.stream().map(AgentCard::agentId).toList();
        assertTrue(ids.containsAll(List.of("report-gen", "rag-chat", "customer-followup",
                "stress-orchestration", "defect-triage", "case-heal")),
                "名片发现应覆盖内置垂直 Agent: " + ids);

        AgentCard reportCard = cards.stream()
                .filter(card -> "report-gen".equals(card.agentId())).findFirst().orElseThrow();
        assertEquals("report-gen", reportCard.agentId());
        assertEquals("1.0.0", reportCard.version());
        assertEquals("report-gen", reportCard.logicalModel());
        assertEquals("report", reportCard.domain());
        assertEquals("http://agent.example.com/api/protocol/a2a/tasks", reportCard.endpoint());
        assertEquals("a2a", reportCard.capabilities().get("protocol"));
        assertEquals(Boolean.TRUE, reportCard.capabilities().get("taskSend"));
        assertEquals(Boolean.TRUE, reportCard.capabilities().get("taskQuery"));
        assertEquals(Boolean.TRUE, reportCard.capabilities().get("permissionDecay"));
        assertTrue(reportCard.tools().contains("evidence_search"));
        assertTrue(reportCard.tools().contains("report_generate"));

        // 未提供基础地址时仅返回任务入口路径
        AgentCard pathOnly = agentCardService.card(TENANT, "rag-chat");
        assertEquals(AgentCardService.TASK_ENDPOINT_PATH, pathOnly.endpoint());

        HarnessException unknown = assertThrows(HarnessException.class,
                () -> agentCardService.card(TENANT, "ghost-agent"));
        assertEquals(ErrorCode.NOT_FOUND, unknown.errorCode());
        assertEquals("ghost-agent", unknown.details().get("agentId"));

        HarnessException forbidden = assertThrows(HarnessException.class,
                () -> agentCardService.card("other-tenant", "report-gen"));
        assertEquals(ErrorCode.FORBIDDEN, forbidden.errorCode());
        assertEquals("other-tenant", forbidden.details().get("tenantId"));
        assertEquals("report-gen", forbidden.details().get("agentId"));
    }

    @Test
    void a2aTaskSendDecaysScopePropagatesChainAndRecordsFailures() {
        String chainId = "chain-wire-" + uniqueSuffix();
        String traceId = "trace-wire-a2a-" + uniqueSuffix();
        ExecutionContext parent = ExecutionContext.builder()
                .executionId("exec-parent-" + uniqueSuffix())
                .tenantId(TENANT)
                .userId("u-wire-a2a")
                .agentId("wire-source")
                .sessionId("a2a-" + chainId)
                .traceId(traceId)
                .chainId(chainId)
                .depth(0)
                .budget(100)
                .role(ActorRole.TENANT_USER)
                .permissions(Set.of("*"))
                .allowedTools(Set.of("*"))
                .build();

        A2ATask completed = a2aTaskService.sendTask(parent, "report-gen", "生成 2026Q1 收入分析报告",
                40, Set.of("evidence_search"), Set.of("read"), null);
        assertEquals(A2ATaskStatus.COMPLETED, completed.status());
        assertEquals("report-gen", completed.targetAgentId());
        assertEquals("wire-source", completed.sourceAgentId());
        assertEquals(TENANT, completed.tenantId());
        assertEquals("u-wire-a2a", completed.userId());
        assertEquals(chainId, completed.chainId());
        assertEquals(traceId, completed.traceId());
        assertNotNull(completed.executionId());
        assertEquals(1, completed.depth());
        assertEquals(40L, completed.budget());
        assertTrue(completed.permissions().contains("read"));
        assertFalse(completed.permissions().contains("*"));
        assertTrue(completed.allowedTools().contains("evidence_search"));
        assertFalse(completed.allowedTools().contains("*"));
        assertTrue(String.valueOf(completed.result()).contains("确定性模型桩"));
        assertNull(completed.failureNode());
        assertTrue(completed.finishedAtMillis() >= completed.createdAtMillis());
        assertEquals(completed.taskId(), a2aTaskService.requireTask(TENANT, completed.taskId()).taskId());

        // 目标 Agent 未注册：记录失败节点与错误码
        A2ATask ghost = a2aTaskService.sendTask(parent, "ghost-agent", "不存在目标 Agent 任务");
        assertEquals(A2ATaskStatus.FAILED, ghost.status());
        assertEquals("ghost-agent", ghost.failureNode());
        assertEquals("NOT_FOUND", ghost.errorCode());
        assertTrue(String.valueOf(ghost.failureReason()).contains("未注册"),
                "失败原因应说明 Agent 未注册: " + ghost.failureReason());
        assertNull(ghost.result());

        // 未启用租户：记录权限拒绝失败
        ExecutionContext otherTenantParent = parent.derive().tenantId("other-tenant").build();
        A2ATask forbidden = a2aTaskService.sendTask(otherTenantParent, "report-gen", "未启用租户任务");
        assertEquals(A2ATaskStatus.FAILED, forbidden.status());
        assertEquals("report-gen", forbidden.failureNode());
        assertEquals("FORBIDDEN", forbidden.errorCode());
        assertEquals("other-tenant", forbidden.tenantId());
    }

    @Test
    void a2aChainRunsFourAgentsPropagatingTraceChainAndDecayedScope() {
        String traceId = "trace-wire-chain-" + uniqueSuffix();
        String input = "资料入库 2026Q1 资料 " + uniqueSuffix();
        A2AChainResult result = a2aChainCoordinator.runChain(TENANT, "u-wire-chain", input, traceId,
                Set.of("read"), Set.of("evidence_search"), 60L);

        assertEquals(A2ATaskStatus.COMPLETED, result.status());
        assertTrue(result.succeeded());
        assertEquals(TENANT, result.tenantId());
        assertEquals("u-wire-chain", result.userId());
        assertEquals(traceId, result.traceId());
        assertTrue(result.chainId().startsWith("chain-"));
        assertNull(result.failedNode());
        assertNull(result.failureReason());

        List<A2ATask> tasks = result.tasks();
        assertEquals(4, tasks.size());
        assertEquals(List.of(A2AChainCoordinator.PARSE_AGENT, A2AChainCoordinator.ASSESSMENT_AGENT,
                        A2AChainCoordinator.CONSISTENCY_AGENT, A2AChainCoordinator.SCORING_AGENT),
                tasks.stream().map(A2ATask::targetAgentId).toList());
        String previousTaskId = null;
        for (int i = 0; i < tasks.size(); i++) {
            A2ATask task = tasks.get(i);
            assertEquals(A2ATaskStatus.COMPLETED, task.status());
            assertEquals(result.chainId(), task.chainId());
            assertEquals(traceId, task.traceId());
            assertEquals(i + 1, task.depth(), "链式协同深度应逐级递增");
            assertTrue(task.budget() <= 60L, "子任务预算不应超过父预算: " + task.budget());
            assertTrue(task.permissions().contains("read"), "衰减后权限应保留 read: " + task.permissions());
            assertTrue(task.allowedTools().contains("evidence_search"),
                    "衰减后工具应保留 evidence_search: " + task.allowedTools());
            assertFalse(task.allowedTools().contains("*"), "衰减后工具不应保留通配符");
            assertEquals(previousTaskId, task.parentTaskId(), "任务应串联父任务标识");
            previousTaskId = task.taskId();
        }
        assertTrue(String.valueOf(result.finalResult()).contains("确定性模型桩"));

        List<A2ATask> chainTasks = a2aTaskService.chainTasks(TENANT, result.chainId());
        assertEquals(tasks.size(), chainTasks.size());
        assertEquals(tasks.stream().map(A2ATask::taskId).toList(),
                chainTasks.stream().map(A2ATask::taskId).toList());
        for (String agentId : A2AChainCoordinator.CHAIN_AGENTS) {
            assertTrue(agentCatalog.isEnabledForTenant(TENANT, agentId),
                    "链式协同执行后应对租户启用: " + agentId);
        }
    }

    @Test
    void agUiRunServiceStreamsEventsMappedForBothAgUiAndSseProtocols() throws Exception {
        String executionId = "exec-wire-agui-" + uniqueSuffix();
        String traceId = "trace-wire-agui-" + uniqueSuffix();
        AgUiRunHandle handle = agUiRunService.startAsync(AgUiRunRequest.builder()
                .tenantId(TENANT)
                .userId("u-wire-agui")
                .agentId(AgentCatalog.REPORT_GEN)
                .input("AG-UI 事件流装配验证 " + uniqueSuffix())
                .executionId(executionId)
                .traceId(traceId)
                .build());

        assertEquals(executionId, handle.executionId());
        assertEquals(AgentCatalog.REPORT_GEN, handle.agentId());
        assertEquals(TENANT, handle.tenantId());
        AgentResult result = handle.await(Duration.ofSeconds(5));
        assertTrue(result.succeeded());
        assertEquals(AgentStatus.COMPLETED, result.status());
        assertTrue(result.conclusion().contains("确定性模型桩"),
                "结论应来自确定性模型桩: " + result.conclusion());
        assertEquals(executionId, result.executionId());
        assertEquals(traceId, result.traceId());

        // AG-UI 事件桥：映射事件类型、序号、关联字段并覆盖审批事件通道
        List<AgUiEvent> agUiEvents = agUiBridge.history(executionId);
        assertFalse(agUiEvents.isEmpty());
        assertEquals("run.started", agUiEvents.get(0).type());
        AgUiEvent agUiTerminal = agUiEvents.get(agUiEvents.size() - 1);
        assertEquals("run.finished", agUiTerminal.type());
        assertTrue(agUiTerminal.terminal());
        assertEquals("COMPLETED", agUiTerminal.data().get("status"));
        assertTrue(agUiEvents.stream().anyMatch(event -> "run.conclusion".equals(event.type())),
                "AG-UI 事件流应包含结论事件");
        for (int i = 0; i < agUiEvents.size(); i++) {
            AgUiEvent event = agUiEvents.get(i);
            assertEquals(i + 1L, event.seq());
            assertEquals(executionId + ":" + event.seq(), event.eventId());
            assertEquals(executionId, event.executionId());
            assertEquals(TENANT, event.data().get("tenantId"));
            assertEquals(AgentCatalog.REPORT_GEN, event.data().get("agentId"));
            assertEquals(traceId, event.data().get("traceId"));
            assertEquals(result.sessionId(), event.data().get("sessionId"));
        }

        // 通用 SSE 推送器：同一事件流映射为外部协议事件与 SSE 帧
        List<ProtocolEvent> sseEvents = ssePushService.history(executionId);
        assertEquals(agUiEvents.size(), sseEvents.size());
        assertEquals("run.started", sseEvents.get(0).type());
        ProtocolEvent sseTerminal = sseEvents.get(sseEvents.size() - 1);
        assertEquals("run.finished", sseTerminal.type());
        assertTrue(sseTerminal.isTerminal());
        assertEquals("COMPLETED", sseTerminal.data().get("status"));
        for (int i = 0; i < sseEvents.size(); i++) {
            ProtocolEvent event = sseEvents.get(i);
            assertEquals(i + 1L, event.seq());
            assertEquals(executionId + ":" + event.seq(), event.eventId());
            assertEquals(executionId, event.executionId());
            assertEquals(TENANT, event.tenantId());
            assertEquals(TENANT, event.data().get("tenantId"));
            assertEquals(AgentCatalog.REPORT_GEN, event.agentId());
            assertEquals(traceId, event.traceId());
            assertEquals(traceId, event.data().get("traceId"));
            assertEquals(result.sessionId(), event.sessionId());
            assertEquals(result.sessionId(), event.data().get("sessionId"));
        }
        String frame = SsePushService.formatFrame(sseTerminal);
        assertTrue(frame.startsWith("id: " + executionId + ":"));
        assertTrue(frame.contains("event: run.finished"));
        assertTrue(frame.contains("data: {"));
        assertFalse(ssePushService.formatFrames(sseEvents).isBlank());
    }

    // ------------------------------------------------------------------ helpers

    @SuppressWarnings("unchecked")
    private static Map<String, Object> map(Object value) {
        assertTrue(value instanceof Map<?, ?>, "预期对象结构: " + value);
        return (Map<String, Object>) value;
    }

    @SuppressWarnings("unchecked")
    private static List<Object> list(Object value) {
        assertTrue(value instanceof List<?>, "预期数组结构: " + value);
        return (List<Object>) value;
    }

    private static int intOf(Object value) {
        assertTrue(value instanceof Number, "预期数字: " + value);
        return ((Number) value).intValue();
    }

    private static List<Map<String, Object>> toolsOf(Map<String, Object> response) {
        assertNull(response.get("error"), "tools/list 不应返回错误: " + response.get("error"));
        List<Map<String, Object>> tools = new ArrayList<>();
        for (Object item : list(map(response.get("result")).get("tools"))) {
            tools.add(map(item));
        }
        return tools;
    }

    private static String uniqueSuffix() {
        return UUID.randomUUID().toString().substring(0, 8);
    }
}
