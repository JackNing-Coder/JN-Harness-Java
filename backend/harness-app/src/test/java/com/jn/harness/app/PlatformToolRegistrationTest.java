package com.jn.harness.app;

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
import com.jn.harness.agent.model.ModelRequest;
import com.jn.harness.agent.model.ToolCallRequest;
import com.jn.harness.agent.model.ToolDescriptor;
import com.jn.harness.agent.tools.AgentTool;
import com.jn.harness.agent.tools.AgentToolRegistry;
import com.jn.harness.app.config.PlatformToolRegistration;
import com.jn.harness.common.context.ActorRole;
import com.jn.harness.common.event.AgentEvent;
import com.jn.harness.common.event.AgentEventType;
import com.jn.harness.common.util.JsonUtils;
import com.jn.harness.governance.facade.GovernanceFacade;
import com.jn.harness.governance.model.RiskLevel;
import com.jn.harness.governance.model.ToolDefinition;
import com.jn.harness.knowledge.ingest.DocumentIngestionPipeline;
import com.jn.harness.knowledge.ingest.DocumentIngestionRequest;
import com.jn.harness.knowledge.model.Classification;
import com.jn.harness.knowledge.tools.PlatformToolCall;
import com.jn.harness.knowledge.tools.PlatformToolCatalog;
import com.jn.harness.knowledge.tools.PlatformToolDefinition;
import com.jn.harness.knowledge.tools.StressTestJob;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 阶段 5（5.5）平台工具注册与治理链路集成测试：
 * 验证证据检索、图谱查询、结论落库、报告生成与 JMeter 压测触发工具在应用装配后
 * 以正确的风险等级、参数模式、资源范围与九元护栏注册，并经由 Agent Loop + 治理中间件
 * 按风险等级放行、需审批与拒绝，覆盖各场景的返回结果与证据追溯查询。
 */
@SpringBootTest
@ActiveProfiles("local")
class PlatformToolRegistrationTest {

    private static final String TENANT = "demo-tenant";

    @Autowired
    private AgentToolRegistry registry;

    @Autowired
    private PlatformToolCatalog catalog;

    @Autowired
    private PlatformToolRegistration registration;

    @Autowired
    private GovernanceFacade facade;

    @Autowired
    private DocumentIngestionPipeline ingestionPipeline;

    @Autowired
    private AgentCatalog agentCatalog;

    @Test
    void platformToolsRegisteredWithGovernanceMetadata() {
        List<String> expectedIds = List.of(
                PlatformToolCatalog.TOOL_EVIDENCE_SEARCH,
                PlatformToolCatalog.TOOL_GRAPH_QUERY,
                PlatformToolCatalog.TOOL_CONCLUSION_PERSIST,
                PlatformToolCatalog.TOOL_REPORT_GENERATE,
                PlatformToolCatalog.TOOL_JMETER_STRESS_TRIGGER);
        assertEquals(expectedIds.size(), registration.registeredToolIds().size());
        assertTrue(registration.registeredToolIds().containsAll(expectedIds),
                "注册列表应覆盖全部平台工具: " + registration.registeredToolIds());

        Map<String, RiskLevel> expectedRisks = Map.of(
                PlatformToolCatalog.TOOL_EVIDENCE_SEARCH, RiskLevel.L0,
                PlatformToolCatalog.TOOL_GRAPH_QUERY, RiskLevel.L0,
                PlatformToolCatalog.TOOL_CONCLUSION_PERSIST, RiskLevel.L1,
                PlatformToolCatalog.TOOL_REPORT_GENERATE, RiskLevel.L1,
                PlatformToolCatalog.TOOL_JMETER_STRESS_TRIGGER, RiskLevel.L2);

        for (PlatformToolDefinition platformDefinition : catalog.definitions()) {
            String toolId = platformDefinition.toolId();
            assertTrue(registry.isRegistered(toolId), "平台工具应注册到治理注册表: " + toolId);
            assertFalse(registry.isPlanOnly(toolId), "平台工具均应为可执行工具: " + toolId);

            AgentToolRegistry.Entry entry = registry.find(toolId).orElseThrow();
            assertNotNull(entry.handler(), "平台工具应绑定处理实现: " + toolId);
            assertNull(entry.tenantId(), "平台工具为全局注册，由治理资源范围约束: " + toolId);

            ToolDefinition governanceDefinition = registry.currentDefinition(toolId).orElseThrow();
            assertEquals(expectedRisks.get(toolId), governanceDefinition.riskLevel());
            assertEquals(platformDefinition.name(), governanceDefinition.name());
            assertEquals(platformDefinition.description(), governanceDefinition.description());
            assertEquals(platformDefinition.inputSchema(), governanceDefinition.inputSchema());
            assertEquals("tenant", governanceDefinition.resourceScope());
            assertTrue(governanceDefinition.enabled());
            assertTrue(governanceDefinition.guardrails().missingRequiredFields().isEmpty(),
                    "九元护栏必填项应完整: " + toolId);
            assertEquals(platformDefinition.guardrails().size(), governanceDefinition.guardrails().asMap().size());
            assertEquals(platformDefinition.guardrails(), governanceDefinition.guardrails().asMap());
        }
    }

    @Test
    void l0EvidenceSearchAndL1ReportGenerateExecuteThroughGovernedLoop() {
        ingestionPipeline.ingest(DocumentIngestionRequest.of(TENANT, "auth-faq.md",
                        "安全基线要求所有登录认证启用多因素校验")
                .withDocumentId("app-tool-evidence-doc")
                .withClassification(Classification.INTERNAL));

        // L0 证据检索：rag-chat 经由治理网关放行，证据列表被提取为引用事件
        Set<String> seenTools = ConcurrentHashMap.newKeySet();
        AtomicInteger modelCalls = new AtomicInteger();
        AtomicReference<ModelRequest> secondRequest = new AtomicReference<>();
        AgentModel evidenceModel = req -> {
            if (modelCalls.incrementAndGet() == 1) {
                req.tools().forEach(tool -> seenTools.add(tool.toolId()));
                return ModelReply.toolCalls("检索登录认证证据",
                        List.of(ToolCallRequest.of(PlatformToolCatalog.TOOL_EVIDENCE_SEARCH,
                                Map.of("query", "登录认证 安全基线"))), 1, 1);
            }
            secondRequest.set(req);
            return ModelReply.text("已根据证据完成回答", 1, 1);
        };
        AgentRequest evidenceRequest = AgentRequest.builder().tenantId(TENANT).userId("u-tool")
                .agentId(AgentCatalog.RAG_CHAT).input("检索登录认证证据").traceId("trace-tool-l0").build();

        AgentResult evidenceResult = loop(evidenceModel, agentCatalog).execute(evidenceRequest);

        assertEquals(AgentStatus.COMPLETED, evidenceResult.status());
        assertTrue(seenTools.contains(PlatformToolCatalog.TOOL_EVIDENCE_SEARCH));
        assertTrue(seenTools.contains(PlatformToolCatalog.TOOL_GRAPH_QUERY));
        assertFalse(seenTools.contains(PlatformToolCatalog.TOOL_CONCLUSION_PERSIST),
                "未配置在 Agent 工具集合内的平台工具不应暴露给模型");
        AgentEvent evidenceToolResult = firstEvent(evidenceResult, AgentEventType.TOOL_RESULT);
        assertEquals(true, evidenceToolResult.payload().get("success"));
        Map<String, Object> evidenceMeta = metadata(evidenceToolResult);
        assertEquals("ALLOW", evidenceMeta.get("effect"));
        assertEquals("L0", evidenceMeta.get("riskLevel"));
        Object evidence = evidenceMeta.get("evidence");
        assertTrue(evidence instanceof List<?> && !((List<?>) evidence).isEmpty(),
                "证据检索结果应提取可追溯证据列表: " + evidence);
        AgentEvent evidenceReference = firstEvent(evidenceResult, AgentEventType.EVIDENCE_REFERENCE);
        assertEquals(PlatformToolCatalog.TOOL_EVIDENCE_SEARCH, evidenceReference.payload().get("toolId"));
        assertEquals(1, evidenceReference.payload().get("index"));
        assertNotNull(evidenceReference.payload().get("evidence"));
        String evidenceObservation = lastMessageContent(secondRequest.get());
        assertTrue(evidenceObservation.contains("\"evidenceIds\""), "观察结果应包含证据标识列表");
        assertTrue(evidenceObservation.contains("\"sources\""), "观察结果应包含各来源召回统计");

        // L1 报告生成：report-gen 经由治理网关放行，返回报告标识与文件位置
        String reportExecutionId = "exec-tool-report-" + uniqueSuffix();
        AtomicReference<ModelRequest> reportSecond = new AtomicReference<>();
        AgentModel reportModel = toolThenConclude(PlatformToolCatalog.TOOL_REPORT_GENERATE,
                Map.of("title", "集成测试报告", "content", "报告正文"), reportSecond);
        AgentRequest reportRequest = AgentRequest.builder().tenantId(TENANT).userId("u-tool")
                .agentId(AgentCatalog.REPORT_GEN).input("生成集成测试报告")
                .executionId(reportExecutionId).traceId("trace-tool-l1-report").build();

        AgentResult reportResult = loop(reportModel, agentCatalog).execute(reportRequest);

        assertEquals(AgentStatus.COMPLETED, reportResult.status());
        AgentEvent reportToolResult = firstEvent(reportResult, AgentEventType.TOOL_RESULT);
        assertEquals(true, reportToolResult.payload().get("success"));
        Map<String, Object> reportMeta = metadata(reportToolResult);
        assertEquals("ALLOW", reportMeta.get("effect"));
        assertEquals("L1", reportMeta.get("riskLevel"));
        assertNull(reportMeta.get("evidence"), "报告生成不应携带证据列表");
        Map<String, Object> reportResponse =
                observationJson(reportSecond.get(), PlatformToolCatalog.TOOL_REPORT_GENERATE);
        assertTrue(String.valueOf(reportResponse.get("reportId")).startsWith("report-"));
        assertTrue(String.valueOf(reportResponse.get("objectKey")).startsWith("reports/"));
        assertTrue(String.valueOf(reportResponse.get("location"))
                .contains("harness-knowledge/" + TENANT + "/reports/"));
        assertEquals(reportExecutionId, reportResponse.get("executionId"));
        assertEquals("集成测试报告", reportResponse.get("title"));
    }

    @Test
    void l1ConclusionPersistBindsExecutionAndEvidenceThroughLoop() {
        AgentCatalog localCatalog = new AgentCatalog();
        localCatalog.register(new AgentDefinition("platform-l1-agent", "平台 L1 测试 Agent",
                "验证结论落库工具", "test", "test-model", "你是测试助手", Set.of("knowledge"),
                Set.of(PlatformToolCatalog.TOOL_CONCLUSION_PERSIST), 4, 4000, Duration.ofSeconds(5)));
        localCatalog.enableForTenant(TENANT, "platform-l1-agent");

        String executionId = "exec-concl-" + uniqueSuffix();
        AtomicReference<ModelRequest> secondRequest = new AtomicReference<>();
        AgentModel model = toolThenConclude(PlatformToolCatalog.TOOL_CONCLUSION_PERSIST,
                Map.of("content", "登录认证需启用多因素校验", "evidenceIds", List.of("ev-1", "ev-2")),
                secondRequest);
        AgentRequest request = AgentRequest.builder().tenantId(TENANT).userId("u-tool")
                .agentId("platform-l1-agent").input("落库结论").executionId(executionId)
                .traceId("trace-tool-conclusion").build();

        AgentResult result = loop(model, localCatalog).execute(request);

        assertEquals(AgentStatus.COMPLETED, result.status());
        AgentEvent toolResult = firstEvent(result, AgentEventType.TOOL_RESULT);
        assertEquals(true, toolResult.payload().get("success"));
        Map<String, Object> meta = metadata(toolResult);
        assertEquals("ALLOW", meta.get("effect"));
        assertEquals("L1", meta.get("riskLevel"));

        Map<String, Object> response = observationJson(secondRequest.get(), PlatformToolCatalog.TOOL_CONCLUSION_PERSIST);
        assertTrue(String.valueOf(response.get("conclusionId")).startsWith("concl-"));
        assertEquals(executionId, response.get("executionId"));
        assertEquals(TENANT, response.get("tenantId"));
        assertEquals("platform-l1-agent", response.get("agentId"));
        assertEquals("PENDING_REVIEW", response.get("approvalStatus"));
        assertEquals(List.of("ev-1", "ev-2"), response.get("evidenceIds"));

        // 结论可通过执行标识追溯证据
        assertEquals(1, catalog.conclusionService().findByExecution(TENANT, executionId).size());
        assertEquals(List.of("ev-1", "ev-2"),
                catalog.conclusionService().evidenceIdsForExecution(TENANT, executionId));
        assertTrue(catalog.conclusionService().listByTenant(TENANT).stream()
                .anyMatch(record -> response.get("conclusionId").equals(record.conclusionId())));
    }

    @Test
    void l2StressTriggerRequiresApprovalForAdminAndIsForbiddenForUser() {
        AgentCatalog localCatalog = new AgentCatalog();
        localCatalog.register(new AgentDefinition("platform-l2-agent", "平台 L2 测试 Agent",
                "验证 L2 压测触发审批", "test", "test-model", "你是测试助手", Set.of("testing"),
                Set.of(PlatformToolCatalog.TOOL_JMETER_STRESS_TRIGGER), 4, 4000, Duration.ofSeconds(5)));
        localCatalog.enableForTenant(TENANT, "platform-l2-agent");

        int baselineJobs = catalog.stressTestService().list(TENANT).size();

        // 租户普通用户：L2 对普通用户不可见且命中拒绝规则，压测任务不会提交
        AtomicReference<ModelRequest> userSecond = new AtomicReference<>();
        AgentModel userModel = toolThenConclude(PlatformToolCatalog.TOOL_JMETER_STRESS_TRIGGER,
                Map.of("target", "https://staging.example.test/api"), userSecond, false);
        AgentRequest userRequest = AgentRequest.builder().tenantId(TENANT).userId("u-tool")
                .agentId("platform-l2-agent").input("触发压测").traceId("trace-tool-l2-user").build();

        AgentResult userResult = loop(userModel, localCatalog).execute(userRequest);

        assertEquals(AgentStatus.COMPLETED, userResult.status());
        AgentEvent userToolResult = firstEvent(userResult, AgentEventType.TOOL_RESULT);
        assertEquals(false, userToolResult.payload().get("success"));
        assertEquals("FORBIDDEN", userToolResult.payload().get("errorCode"));
        assertEquals("deny-user-l2", metadata(userToolResult).get("hitRuleId"));
        assertTrue(lastMessageContent(userSecond.get()).contains("ERROR[FORBIDDEN]"));
        assertEquals(baselineJobs, catalog.stressTestService().list(TENANT).size());

        // 租户管理员：L2 进入人工审批环，生成审批任务并等待审批，压力任务尚未提交
        AtomicReference<ModelRequest> adminSecond = new AtomicReference<>();
        AgentModel adminModel = toolThenConclude(PlatformToolCatalog.TOOL_JMETER_STRESS_TRIGGER,
                Map.of("target", "https://staging.example.test/api"), adminSecond);
        AgentRequest adminRequest = AgentRequest.builder().tenantId(TENANT).userId("admin-tool")
                .agentId("platform-l2-agent").input("触发压测审批").traceId("trace-tool-l2-admin")
                .role(ActorRole.TENANT_ADMIN).build();

        AgentResult adminResult = loop(adminModel, localCatalog).execute(adminRequest);

        assertEquals(AgentStatus.COMPLETED, adminResult.status());
        AgentEvent adminToolResult = firstEvent(adminResult, AgentEventType.TOOL_RESULT);
        assertEquals(false, adminToolResult.payload().get("success"));
        assertEquals("APPROVAL_REQUIRED", adminToolResult.payload().get("errorCode"));
        Map<String, Object> adminMeta = metadata(adminToolResult);
        assertEquals("REQUIRE_APPROVAL", adminMeta.get("effect"));
        assertEquals("WAITING_APPROVAL", adminMeta.get("approvalStatus"));
        assertEquals("L2", adminMeta.get("riskLevel"));
        Object taskId = adminMeta.get("approvalTaskId");
        assertNotNull(taskId);
        assertNotNull(facade.approvals().get(String.valueOf(taskId)));
        AgentEvent waiting = firstEvent(adminResult, AgentEventType.APPROVAL_WAITING);
        assertEquals(taskId, waiting.payload().get("approvalTaskId"));
        assertEquals("WAITING_APPROVAL", waiting.payload().get("status"));
        assertTrue(lastMessageContent(adminSecond.get()).contains("ERROR[APPROVAL_REQUIRED]"));
        List<StressTestJob> jobs = catalog.stressTestService().list(TENANT);
        assertEquals(baselineJobs, jobs.size());
        assertTrue(jobs.stream().noneMatch(job -> String.valueOf(taskId).equals(job.jobId())));
    }

    // ------------------------------------------------------------------ helpers

    private AgentLoop loop(AgentModel model, AgentCatalog localCatalog) {
        RetryPolicy policy = RetryPolicy.defaults();
        MiddlewareChain chain = new MiddlewareChain().add(new ToolGovernanceMiddleware(registry, policy));
        return new AgentLoop(localCatalog, model, registry, chain, new ExecutionEventStream(), policy);
    }

    private static AgentModel toolThenConclude(String toolId, Map<String, Object> arguments,
                                               AtomicReference<ModelRequest> secondRequest) {
        return toolThenConclude(toolId, arguments, secondRequest, true);
    }

    private static AgentModel toolThenConclude(String toolId, Map<String, Object> arguments,
                                               AtomicReference<ModelRequest> secondRequest, boolean expectListed) {
        AtomicInteger calls = new AtomicInteger();
        return req -> {
            if (calls.incrementAndGet() == 1) {
                List<ToolDescriptor> descriptors = req.tools();
                boolean listed = descriptors.stream().anyMatch(tool -> tool.toolId().equals(toolId));
                assertEquals(expectListed, listed, "工具在模型请求中的可见性与预期不符: " + toolId);
                return ModelReply.toolCalls("执行工具", List.of(ToolCallRequest.of(toolId, arguments)), 1, 1);
            }
            secondRequest.set(req);
            return ModelReply.text("已根据工具观察完成结论", 1, 1);
        };
    }

    private static AgentEvent firstEvent(AgentResult result, AgentEventType type) {
        return result.events().stream().filter(e -> e.type() == type).findFirst().orElseThrow();
    }

    private static String lastMessageContent(ModelRequest request) {
        return request.messages().get(request.messages().size() - 1).content();
    }

    /** 提取工具观察消息中的 JSON 载荷（格式为 [toolId] {json}）。 */
    private static Map<String, Object> observationJson(ModelRequest request, String toolId) {
        String content = lastMessageContent(request);
        String prefix = "[" + toolId + "] ";
        assertTrue(content.startsWith(prefix), "工具观察应以 [" + toolId + "] 开头: " + content);
        return JsonUtils.toMap(content.substring(prefix.length()));
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> metadata(AgentEvent event) {
        return (Map<String, Object>) event.payload().get("metadata");
    }

    private static String uniqueSuffix() {
        return UUID.randomUUID().toString().substring(0, 8);
    }
}
