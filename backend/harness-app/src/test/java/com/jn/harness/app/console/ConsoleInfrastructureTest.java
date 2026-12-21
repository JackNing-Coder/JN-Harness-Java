package com.jn.harness.app.console;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.jn.harness.app.console.web.ConsoleRequestContext;
import com.jn.harness.app.web.TraceFilter;
import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 控制台基础设施集成测试：验证租户上下文解析、缺省用户、trace 回写、
 * 非法角色校验、跨租户单资源 404，以及演示数据初始化的幂等与各能力域查询可用性。
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("local")
@Import(ConsoleInfrastructureTest.ProbeController.class)
class ConsoleInfrastructureTest {

    private static final String PROBE = "/api/console/probe";
    private static final String RESOURCE_BASE = "/api/console/probe/resources/";
    private static final String OWNER_TENANT = "owner-tenant";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Test
    void missingTenantHeaderReturnsUnifiedBadRequest() throws Exception {
        MvcResult result = mockMvc.perform(get(PROBE))
                .andExpect(status().isBadRequest())
                .andExpect(header().exists(TraceFilter.HEADER_TRACE_ID))
                .andReturn();

        JsonNode body = json(result);
        assertEquals(40001, body.path("error").path("code").asInt());
        assertEquals("VALIDATION_ERROR", body.path("error").path("errorCode").asText());
        assertEquals(TraceFilter.HEADER_TENANT_ID, body.path("error").path("details").path("header").asText());
        assertFalse(body.path("traceId").asText().isBlank(), "错误体应包含 traceId");
        assertEquals(result.getResponse().getHeader(TraceFilter.HEADER_TRACE_ID), body.path("traceId").asText());
    }

    @Test
    void tenantOnlyRequestDefaultsToAnonymousAndWritesGeneratedTraceHeader() throws Exception {
        MvcResult result = mockMvc.perform(get(PROBE)
                        .header(TraceFilter.HEADER_TENANT_ID, "demo-tenant"))
                .andExpect(status().isOk())
                .andExpect(header().exists(TraceFilter.HEADER_TRACE_ID))
                .andReturn();

        String responseTraceId = result.getResponse().getHeader(TraceFilter.HEADER_TRACE_ID);
        assertNotNull(responseTraceId);
        assertFalse(responseTraceId.isBlank());

        JsonNode body = json(result);
        assertEquals("demo-tenant", body.path("tenantId").asText());
        assertEquals("anonymous", body.path("userId").asText());
        assertEquals("TENANT_USER", body.path("role").asText());
        assertEquals(responseTraceId, body.path("traceId").asText(), "上下文应使用过滤器生成的 trace_id");
    }

    @Test
    void explicitTraceUserAndRoleHeadersAreHonored() throws Exception {
        String traceId = "trace-console-" + uniqueSuffix();
        MvcResult result = mockMvc.perform(get(PROBE)
                        .header(TraceFilter.HEADER_TENANT_ID, "demo-tenant")
                        .header(TraceFilter.HEADER_USER_ID, "u-console")
                        .header(TraceFilter.HEADER_TRACE_ID, traceId)
                        .header(ConsoleRequestContext.HEADER_ROLE, "platform_auditor"))
                .andExpect(status().isOk())
                .andExpect(header().string(TraceFilter.HEADER_TRACE_ID, traceId))
                .andReturn();

        JsonNode body = json(result);
        assertEquals("u-console", body.path("userId").asText());
        assertEquals("PLATFORM_AUDITOR", body.path("role").asText());
        assertEquals(traceId, body.path("traceId").asText());
    }

    @Test
    void invalidRoleHeaderReturnsValidationError() throws Exception {
        MvcResult result = mockMvc.perform(get(PROBE)
                        .header(TraceFilter.HEADER_TENANT_ID, "demo-tenant")
                        .header(ConsoleRequestContext.HEADER_ROLE, "SUPER_ROOT"))
                .andExpect(status().isBadRequest())
                .andReturn();

        JsonNode error = json(result).path("error");
        assertEquals(40001, error.path("code").asInt());
        assertEquals("VALIDATION_ERROR", error.path("errorCode").asText());
        assertEquals("role", error.path("details").path("field").asText());
    }

    @Test
    void crossTenantSingleResourceReturnsNotFound() throws Exception {
        String resourceId = "res-" + uniqueSuffix();
        MvcResult result = mockMvc.perform(get(RESOURCE_BASE + resourceId)
                        .header(TraceFilter.HEADER_TENANT_ID, "demo-tenant"))
                .andExpect(status().isNotFound())
                .andReturn();
        JsonNode error = json(result).path("error");
        assertEquals(40400, error.path("code").asInt());
        assertEquals("NOT_FOUND", error.path("errorCode").asText());

        mockMvc.perform(get(RESOURCE_BASE + resourceId)
                        .header(TraceFilter.HEADER_TENANT_ID, OWNER_TENANT))
                .andExpect(status().isOk());
    }

    @Test
    void demoSeedIsIdempotentAndFeedsConsoleQueries() throws Exception {
        String tenant = "console-infra-seed-" + uniqueSuffix();

        MvcResult firstResult = postJson("/api/console/demo/seed", tenant, null);
        assertEquals(200, firstResult.getResponse().getStatus(), () -> rawBody(firstResult));
        JsonNode first = json(firstResult);
        String seedTraceId = firstResult.getResponse().getHeader(TraceFilter.HEADER_TRACE_ID);
        assertNotNull(seedTraceId);
        assertEquals(tenant, first.path("tenantId").asText());
        assertFalse(first.path("alreadySeeded").asBoolean());
        assertEquals(seedTraceId, first.path("traceId").asText());
        assertEquals(2, first.path("documentIds").size());
        assertEquals(3, first.path("toolIds").size());
        assertTrue(first.path("agentIds").size() >= 3);

        JsonNode firstCounts = first.path("counts");
        assertEquals(4, firstCounts.path("agents").asInt());
        assertTrue(firstCounts.path("executions").asInt() >= 1);
        assertTrue(firstCounts.path("sessions").asInt() >= 1);
        assertEquals(2, firstCounts.path("documents").asInt());
        assertTrue(firstCounts.path("vectors").asInt() >= 2);
        assertTrue(firstCounts.path("graphNodes").asInt() >= 1);
        assertTrue(firstCounts.path("graphEdges").asInt() >= 1);
        assertTrue(firstCounts.path("memories").asInt() >= 4);
        assertTrue(firstCounts.path("memoryL0").asInt() >= 1);
        assertTrue(firstCounts.path("memoryL1").asInt() >= 1);
        assertTrue(firstCounts.path("memoryL2").asInt() >= 1);
        assertTrue(firstCounts.path("memoryL3").asInt() >= 1);
        assertTrue(firstCounts.path("keys").asInt() >= 1);
        assertTrue(firstCounts.path("datasets").asInt() >= 2);
        assertTrue(firstCounts.path("evaluationTasks").asInt() >= 1);
        assertTrue(firstCounts.path("regressionMappings").asInt() >= 1);
        assertTrue(firstCounts.path("governanceTools").asInt() >= 3);
        assertTrue(firstCounts.path("traces").asInt() >= 1);
        assertTrue(firstCounts.path("auditRecords").asInt() >= 1);
        assertFalse(first.toString().contains("sk-harness-"), "seed 响应不应包含明文 apiKey");

        MvcResult secondResult = postJson("/api/console/demo/seed", tenant, null);
        assertEquals(200, secondResult.getResponse().getStatus(), () -> rawBody(secondResult));
        JsonNode second = json(secondResult);
        assertTrue(second.path("alreadySeeded").asBoolean());
        assertEquals(first.path("counts"), second.path("counts"), "重复初始化不应改变计数快照");
        assertEquals(first.path("memoryCounts"), second.path("memoryCounts"));
        assertEquals(first.path("sessionId").asText(), second.path("sessionId").asText());
        assertEquals(first.path("keyId").asText(), second.path("keyId").asText());
        assertEquals(4, second.path("counts").path("agents").asInt());
        assertEquals(2, second.path("counts").path("documents").asInt());
        assertFalse(second.toString().contains("sk-harness-"));

        String sessionId = first.path("sessionId").asText();
        String executionId = first.path("executionId").asText();
        String keyId = first.path("keyId").asText();
        String ragDatasetId = first.path("ragDatasetId").asText();
        String agentDatasetId = first.path("agentDatasetId").asText();
        String mappingId = first.path("mappingId").asText();
        String baselineTaskId = first.path("baselineTaskId").asText();

        // 治理：演示工具已注册，L3 仅计划输出，L2 带完整护栏
        JsonNode governanceOverview = body(getCall("/api/console/governance/overview", tenant));
        assertTrue(governanceOverview.path("rings").size() >= 1);
        assertTrue(governanceOverview.path("toolCount").asInt() >= 3);
        JsonNode tools = body(getCall("/api/console/governance/tools", tenant));
        JsonNode l3Tool = findByField(tools.path("items"), "toolId", "console_l3_wipe_tool");
        assertNotNull(l3Tool, "治理工具列表应包含 L3 演示工具");
        assertEquals("L3", l3Tool.path("riskLevel").asText());
        assertTrue(l3Tool.path("planOnly").asBoolean());
        JsonNode refundTool = findByField(tools.path("items"), "toolId", "console_refund_tool");
        assertNotNull(refundTool, "治理工具列表应包含 L2 退款工具");
        assertEquals("L2", refundTool.path("riskLevel").asText());
        assertFalse(refundTool.path("planOnly").asBoolean());
        assertEquals("write", refundTool.path("guardrails").path("side_effect").asText());
        assertEquals("reversible", refundTool.path("guardrails").path("reversibility").asText());
        assertEquals("single", refundTool.path("guardrails").path("blast_radius").asText());
        assertEquals("internal", refundTool.path("guardrails").path("data_class").asText());
        JsonNode sinkTool = findByField(tools.path("items"), "toolId", "console_sink_write_tool");
        assertNotNull(sinkTool, "治理工具列表应包含 L1 汇点工具");
        assertEquals("L1", sinkTool.path("riskLevel").asText());

        // 记忆：四层均有种子数据
        JsonNode memories = body(getCall("/api/console/memories", tenant));
        assertTrue(memories.path("total").asInt() >= 4);
        JsonNode memoryCounts = memories.path("counts");
        assertTrue(memoryCounts.path("l0").asInt() >= 1);
        assertTrue(memoryCounts.path("l1").asInt() >= 1);
        assertTrue(memoryCounts.path("l2").asInt() >= 1);
        assertTrue(memoryCounts.path("l3").asInt() >= 1);
        assertTrue(memoryCounts.path("total").asInt() >= 4);

        // 知识：两篇文档入库并支持统一检索
        JsonNode knowledge = body(getCall("/api/console/knowledge/overview", tenant));
        assertEquals(2, knowledge.path("documentCount").asInt());
        assertTrue(knowledge.path("vectorCount").asInt() >= 2);
        assertTrue(knowledge.path("graphNodeCount").asInt() >= 1);
        assertTrue(knowledge.path("graphEdgeCount").asInt() >= 1);
        assertTrue(knowledge.path("chunkCount").asInt() >= 2);
        JsonNode retrieved = body(postJson("/api/console/knowledge/retrieve", tenant,
                Map.of("query", "季度经营报告 收入 成本 华东区 回款风险")));
        assertTrue(retrieved.path("count").asInt() >= 1, "演示文档应可被统一检索召回");

        // Agent 与会话
        JsonNode agents = body(getCall("/api/console/agents", tenant));
        for (String agentId : List.of("report-gen", "console-l3-guard-agent", "console-approval-agent",
                "console-report-agent")) {
            assertNotNull(findByField(agents.path("items"), "agentId", agentId), "Agent 目录应包含 " + agentId);
        }
        JsonNode executions = body(getCall("/api/console/agents/executions", tenant));
        JsonNode execution = findByField(executions.path("items"), "executionId", executionId);
        assertNotNull(execution, "执行列表应包含演示多轮执行");
        assertEquals("COMPLETED", execution.path("status").asText());
        assertEquals(seedTraceId, execution.path("traceId").asText());
        JsonNode sessions = body(getCall("/api/console/sessions", tenant));
        assertNotNull(findByField(sessions.path("items"), "sessionId", sessionId), "会话列表应包含演示会话");

        // 评测：数据集、回归映射与基线任务
        JsonNode evalOverview = body(getCall("/api/console/evaluation/overview", tenant));
        assertTrue(evalOverview.path("datasetCount").asInt() >= 2);
        assertTrue(evalOverview.path("taskCount").asInt() >= 1);
        assertTrue(evalOverview.path("regressionMappingCount").asInt() >= 1);
        JsonNode datasets = body(getCall("/api/console/evaluation/datasets", tenant));
        assertNotNull(findByField(datasets.path("items"), "datasetId", ragDatasetId));
        JsonNode agentDataset = findByField(datasets.path("items"), "datasetId", agentDatasetId);
        assertNotNull(agentDataset);
        assertEquals("AGENT", agentDataset.path("layer").asText());
        JsonNode agentCase = findByField(agentDataset.path("cases"), "caseId", "demo-agent-case");
        assertNotNull(agentCase, "演示 Agent 评测集应包含 demo-agent-case");
        assertTrue(agentCase.path("expectedKeywords").toString().contains("季度经营报告"),
                "演示 Agent 评测集期望关键词应使用与模型输出匹配的业务词");
        assertFalse(agentCase.path("expectedKeywords").toString().contains("确定性模型桩"),
                "演示 Agent 评测集期望关键词不应硬编码桩标识");
        JsonNode tasks = body(getCall("/api/console/evaluation/tasks", tenant));
        JsonNode baselineTask = findByField(tasks.path("items"), "taskId", baselineTaskId);
        assertNotNull(baselineTask, "评测任务列表应包含基线任务");
        assertEquals("COMPLETED", baselineTask.path("status").asText());
        JsonNode baselineReport = body(getCall("/api/console/evaluation/tasks/" + baselineTaskId + "/report", tenant));
        assertTrue(baselineReport.path("passed").asBoolean(),
                () -> "演示基线评测应通过: " + baselineReport);
        assertFalse(baselineReport.path("blocksRelease").asBoolean(), "演示基线评测通过后不应阻断发布");
        JsonNode caseResult = baselineReport.path("caseResults").get(0);
        assertEquals("demo-agent-case", caseResult.path("caseId").asText());
        assertTrue(caseResult.path("passed").asBoolean(), "演示基线用例应通过");
        assertEquals("季度经营报告", caseResult.path("expected").path("keywords").get(0).asText(),
                "演示基线评测期望关键词应为业务词而非桩标识");
        JsonNode mappings = body(getCall("/api/console/evaluation/regression/mappings", tenant));
        JsonNode mapping = findByField(mappings.path("items"), "mappingId", mappingId);
        assertNotNull(mapping, "回归映射列表应包含演示映射");
        assertEquals("PROMPT", mapping.path("changeType").asText());
        assertEquals("AGENT", mapping.path("layer").asText());
        assertEquals("report-gen", mapping.path("targetAgentId").asText());
        assertEquals(agentDatasetId, mapping.path("datasetId").asText());

        // 可观测：Trace、审计、日志与指标
        JsonNode traces = body(getCall("/api/console/observability/traces", tenant));
        assertTrue(traces.path("total").asInt() >= 1);
        assertNotNull(findByField(traces.path("items"), "traceId", seedTraceId), "Trace 列表应包含演示执行链路");
        JsonNode audit = body(getCall("/api/console/observability/audit", tenant));
        assertTrue(audit.path("total").asInt() >= 1);
        assertEquals(200, getCall("/api/console/observability/logs", tenant).getResponse().getStatus());
        assertEquals(200, getCall("/api/console/observability/metrics/snapshot", tenant).getResponse().getStatus());

        // LLM Key：仅返回掩码
        JsonNode llmKeys = body(getCall("/api/console/llm/keys", tenant));
        assertTrue(llmKeys.path("total").asInt() >= 1);
        assertNotNull(findByField(llmKeys.path("items"), "keyId", keyId));
        assertFalse(llmKeys.toString().contains("sk-harness-"), "Key 列表不应返回明文 apiKey");
        assertEquals(200, getCall("/api/console/llm/overview", tenant).getResponse().getStatus());

        // 协议：总览返回租户与既有端点
        JsonNode protocol = body(getCall("/api/console/protocol/overview", tenant));
        assertEquals(tenant, protocol.path("tenantId").asText());
        assertEquals("/api/protocol/mcp", protocol.path("mcpEndpoint").asText());
        assertTrue(protocol.path("enabledProtocols").size() >= 4);
    }

    @Test
    void overviewReturnsProfileDefaultDemoTenantAndDomainCounts() throws Exception {
        String tenant = "console-infra-overview-" + uniqueSuffix();

        // 仅携带租户头：匿名用户缺省生效，服务端生成并回写 X-Trace-Id
        MvcResult beforeResult = mockMvc.perform(get("/api/console/overview")
                        .header(TraceFilter.HEADER_TENANT_ID, tenant))
                .andExpect(status().isOk())
                .andExpect(header().exists(TraceFilter.HEADER_TRACE_ID))
                .andReturn();
        String generatedTraceId = beforeResult.getResponse().getHeader(TraceFilter.HEADER_TRACE_ID);
        assertNotNull(generatedTraceId);
        assertFalse(generatedTraceId.isBlank());

        JsonNode before = body(beforeResult);
        assertEquals("local", before.path("profile").asText());
        assertEquals(tenant, before.path("tenantId").asText());
        assertEquals("anonymous", before.path("userId").asText());
        assertEquals("TENANT_USER", before.path("role").asText());
        assertEquals("demo-tenant", before.path("demoTenant").asText());
        assertFalse(before.path("serviceTokenEnabled").asBoolean());
        assertFalse(before.path("demoSeeded").asBoolean());
        assertEquals(8, before.path("capabilities").size());
        assertEquals(0, before.path("memoryCount").asLong());
        assertEquals(0, before.path("documentCount").asInt());
        assertEquals(0, before.path("executionCount").asInt());
        assertEquals(0, before.path("sessionCount").asInt());
        assertEquals(0, before.path("traceCount").asInt());
        assertFalse(before.toString().contains("sk-harness-"), "概览不应包含明文 apiKey");

        // 初始化演示数据后：demoSeeded=true，各能力域计数同步增长，显式 trace 头原样回写
        String seedTraceId = "trace-overview-seed-" + uniqueSuffix();
        MvcResult seedResult = mockMvc.perform(MockMvcRequestBuilders.post("/api/console/demo/seed")
                        .header(TraceFilter.HEADER_TENANT_ID, tenant)
                        .header(TraceFilter.HEADER_TRACE_ID, seedTraceId))
                .andExpect(status().isOk())
                .andExpect(header().string(TraceFilter.HEADER_TRACE_ID, seedTraceId))
                .andReturn();
        assertEquals(200, seedResult.getResponse().getStatus(), () -> rawBody(seedResult));

        MvcResult afterResult = mockMvc.perform(get("/api/console/overview")
                        .header(TraceFilter.HEADER_TENANT_ID, tenant)
                        .header(TraceFilter.HEADER_TRACE_ID, seedTraceId))
                .andExpect(status().isOk())
                .andExpect(header().string(TraceFilter.HEADER_TRACE_ID, seedTraceId))
                .andReturn();
        JsonNode after = body(afterResult);
        assertEquals("local", after.path("profile").asText());
        assertEquals(tenant, after.path("tenantId").asText());
        assertEquals("anonymous", after.path("userId").asText());
        assertEquals("TENANT_USER", after.path("role").asText());
        assertEquals("demo-tenant", after.path("demoTenant").asText());
        assertFalse(after.path("serviceTokenEnabled").asBoolean());
        assertTrue(after.path("demoSeeded").asBoolean());
        assertTrue(after.path("agentCount").asInt() >= 4);
        assertTrue(after.path("executionCount").asInt() >= 1);
        assertTrue(after.path("sessionCount").asInt() >= 1);
        assertTrue(after.path("toolCount").asInt() >= 3);
        assertTrue(after.path("executableToolCount").asInt() >= 2);
        assertTrue(after.path("planOnlyToolCount").asInt() >= 1);
        assertTrue(after.path("approvalCount").asInt() >= 0);
        assertTrue(after.path("pendingApprovalCount").asInt() >= 0);
        assertTrue(after.path("keyCount").asInt() >= 1);
        assertTrue(after.path("enabledKeyCount").asInt() >= 1);
        assertTrue(after.path("memoryCount").asLong() >= 4);
        assertTrue(after.path("memoryCounts").path("l0").asLong() >= 1);
        assertTrue(after.path("memoryCounts").path("l1").asLong() >= 1);
        assertTrue(after.path("memoryCounts").path("l2").asLong() >= 1);
        assertTrue(after.path("memoryCounts").path("l3").asLong() >= 1);
        assertEquals(2, after.path("documentCount").asInt());
        assertTrue(after.path("datasetCount").asInt() >= 2);
        assertTrue(after.path("evaluationTaskCount").asInt() >= 1);
        assertTrue(after.path("alertCount").asInt() >= 0);
        assertTrue(after.path("protocolEnabledCount").asInt() >= 4);
        assertTrue(after.path("sseConnections").asInt() >= 0);
        assertTrue(after.path("traceCount").asInt() >= 1);
        assertFalse(after.toString().contains("sk-harness-"), "概览不应包含明文 apiKey");
    }

    @Test
    void demoScenarioL3BlockReturnsRegistrationRingRejection() throws Exception {
        String tenant = "console-infra-l3-" + uniqueSuffix();

        // 未显式初始化：场景触发应先自动完成演示数据初始化
        MvcResult result = postJson("/api/console/demo/scenarios/l3-block", tenant, null);
        assertEquals(200, result.getResponse().getStatus(), () -> rawBody(result));
        assertFalse(rawBody(result).contains("cred.v1."), "场景结果不应包含一次性凭据明文");
        JsonNode scenario = json(result);
        assertEquals("l3-block", scenario.path("scenarioId").asText());
        assertEquals("COMPLETED", scenario.path("status").asText());
        assertFalse(scenario.path("summary").asText().isBlank());

        JsonNode entities = scenario.path("entities");
        assertFalse(entities.path("decisionId").asText().isBlank());
        assertEquals("console_l3_wipe_tool", entities.path("toolId").asText());
        assertEquals("DENY", entities.path("effect").asText());
        assertEquals("PLAN_ONLY", entities.path("conclusion").asText());
        assertEquals("TOOL_L3_FORBIDDEN", entities.path("errorCode").asText());
        assertEquals("2:registration", entities.path("hitRing").asText());
        assertEquals(40303, entities.path("code").asInt());

        JsonNode details = scenario.path("details");
        assertEquals("TOOL_L3_FORBIDDEN", details.path("errorCode").asText());
        assertEquals("2:registration", details.path("hitRing").asText());
        JsonNode ringTrace = details.path("ringTrace");
        assertEquals(8, ringTrace.size());
        assertEquals("1:blacklist", ringTrace.get(0).path("ring").asText());
        assertEquals("PASSED", ringTrace.get(0).path("status").asText());
        assertEquals("2:registration", ringTrace.get(1).path("ring").asText());
        assertEquals("SHORT_CIRCUITED", ringTrace.get(1).path("status").asText());
        assertEquals("NOT_EXECUTED", ringTrace.get(2).path("status").asText());

        JsonNode tools = body(getCall("/api/console/governance/tools", tenant));
        assertNotNull(findByField(tools.path("items"), "toolId", "console_l3_wipe_tool"),
                "场景触发应自动完成演示数据初始化");
    }

    @Test
    void demoScenarioCredentialReplayReturnsFourSteps() throws Exception {
        String tenant = "console-infra-cred-" + uniqueSuffix();
        MvcResult result = postJson("/api/console/demo/scenarios/credential-replay", tenant, null);
        assertEquals(200, result.getResponse().getStatus(), () -> rawBody(result));
        assertFalse(rawBody(result).contains("cred.v1."), "场景结果不应泄露凭据明文 token");

        JsonNode scenario = json(result);
        assertEquals("credential-replay", scenario.path("scenarioId").asText());
        assertEquals("COMPLETED", scenario.path("status").asText());
        assertFalse(scenario.path("summary").asText().isBlank());

        JsonNode entities = scenario.path("entities");
        assertFalse(entities.path("credentialId").asText().isBlank());
        assertFalse(entities.path("secondCredentialId").asText().isBlank());
        List<String> expected = List.of("CONSUMED", "CREDENTIAL_REPLAYED", "CREDENTIAL_MISMATCH", "CONSUMED");
        JsonNode stepStatuses = entities.path("stepStatuses");
        assertEquals(expected.size(), stepStatuses.size());
        for (int i = 0; i < expected.size(); i++) {
            assertEquals(expected.get(i), stepStatuses.get(i).asText());
        }

        JsonNode steps = scenario.path("details").path("steps");
        assertEquals(expected.size(), steps.size());
        for (int i = 0; i < expected.size(); i++) {
            assertEquals(i + 1, steps.get(i).path("step").asInt());
            assertEquals(expected.get(i), steps.get(i).path("status").asText());
            assertFalse(steps.get(i).path("credentialId").asText().isBlank());
        }
        assertEquals("CREDENTIAL_REPLAYED", steps.get(1).path("errorCode").asText());
        assertEquals("CREDENTIAL_MISMATCH", steps.get(2).path("errorCode").asText());
        assertTrue(steps.get(0).path("errorCode").isMissingNode()
                || steps.get(0).path("errorCode").isNull());
        assertTrue(steps.get(3).path("errorCode").isMissingNode()
                || steps.get(3).path("errorCode").isNull());
    }

    @Test
    void demoScenarioUnknownReturnsNotFound() throws Exception {
        String tenant = "console-infra-unknown-" + uniqueSuffix();
        MvcResult result = postJson("/api/console/demo/scenarios/not-a-scenario", tenant, null);
        assertEquals(404, result.getResponse().getStatus(), () -> rawBody(result));
        JsonNode body = json(result);
        assertEquals(40400, body.path("error").path("code").asInt());
        assertEquals("NOT_FOUND", body.path("error").path("errorCode").asText());
        assertFalse(body.path("traceId").asText().isBlank());
    }

    @Test
    void demoScenariosCoverAllConfiguredPresets() throws Exception {
        String tenant = "console-infra-scenarios-" + uniqueSuffix();

        // 环 7 污点-汇点短路
        JsonNode ring = runDemoScenario(tenant, "ring-short-circuit");
        JsonNode ringEntities = ring.path("entities");
        assertFalse(ringEntities.path("decisionId").asText().isBlank());
        assertEquals("DENY", ringEntities.path("effect").asText());
        assertEquals("FORBIDDEN", ringEntities.path("errorCode").asText());
        assertEquals("7:taint-sink", ringEntities.path("hitRing").asText());
        assertEquals("taint-sink", ringEntities.path("hitRuleId").asText());

        // 人工审批：任务 A 批准后核销，任务 B 拒绝
        JsonNode approval = runDemoScenario(tenant, "approval-flow");
        JsonNode approvalEntities = approval.path("entities");
        assertEquals(2, approvalEntities.path("approvalIds").size());
        String approvedTaskId = approvalEntities.path("approvedTaskId").asText();
        String rejectedTaskId = approvalEntities.path("rejectedTaskId").asText();
        assertEquals("CONSUMED", approvalEntities.path("statuses").path(approvedTaskId).asText());
        assertEquals("REJECTED", approvalEntities.path("statuses").path(rejectedTaskId).asText());
        assertEquals(5, approval.path("details").path("steps").size());

        // 报告生成：多轮执行完成并产出结论
        JsonNode report = runDemoScenario(tenant, "report-generation");
        JsonNode reportEntities = report.path("entities");
        assertTrue(reportEntities.path("executionId").asText().startsWith("exec-scenario-report-"));
        assertFalse(reportEntities.path("traceId").asText().isBlank());
        assertEquals("COMPLETED", reportEntities.path("status").asText());
        assertTrue(reportEntities.path("conclusion").asText().contains("季度经营报告"));
        assertTrue(report.path("details").path("eventCount").asInt() >= 1);

        // SSE 续传：事件游标由 executionId:seq 组成
        JsonNode sse = runDemoScenario(tenant, "sse-resume");
        JsonNode sseEntities = sse.path("entities");
        String sseExecutionId = sseEntities.path("executionId").asText();
        assertTrue(sseExecutionId.startsWith("exec-scenario-sse-"));
        assertTrue(sseEntities.path("eventCount").asInt() >= 1);
        long lastSeq = sseEntities.path("lastSeq").asLong();
        assertTrue(lastSeq >= 1);
        assertEquals(sseExecutionId + ":" + lastSeq, sseEntities.path("lastEventId").asText());

        // A2A 链式协同：四步子任务串行完成
        JsonNode a2a = runDemoScenario(tenant, "a2a-chain");
        JsonNode a2aEntities = a2a.path("entities");
        assertTrue(a2aEntities.path("chainId").asText().startsWith("chain-"));
        assertEquals(4, a2aEntities.path("taskIds").size());
        assertEquals("COMPLETED", a2aEntities.path("status").asText());

        // 评测回归：提示词变更生成任务与报告
        JsonNode evaluation = runDemoScenario(tenant, "eval-regression");
        JsonNode evaluationEntities = evaluation.path("entities");
        assertFalse(evaluationEntities.path("changeId").asText().isBlank());
        assertTrue(evaluationEntities.path("taskIds").size() >= 1);
        assertTrue(evaluationEntities.path("reportIds").size() >= 1);
        assertEquals(evaluationEntities.path("taskIds").size(), evaluationEntities.path("taskCount").asInt());
        assertTrue(evaluation.path("details").path("releaseBlocked").isBoolean());

        // 记忆清理：清理后列表为空并写审计记录标识
        JsonNode cleanup = runDemoScenario(tenant, "memory-cleanup");
        JsonNode cleanupEntities = cleanup.path("entities");
        assertEquals("COMPLETED", cleanupEntities.path("status").asText());
        assertFalse(cleanupEntities.path("auditRecordId").asText().isBlank());
        assertTrue(cleanupEntities.path("totalCount").asLong() >= 4);
        assertEquals(0, body(getCall("/api/console/memories", tenant)).path("total").asInt());

        // 协议审批：启动 AG-UI 审批运行并等待人工命令解除
        JsonNode protocolApproval = runDemoScenario(tenant, "protocol-approval");
        JsonNode protocolEntities = protocolApproval.path("entities");
        String executionId = protocolEntities.path("executionId").asText();
        assertTrue(executionId.startsWith("exec-scenario-approval-"));
        assertEquals("console-approval-agent", protocolEntities.path("agentId").asText());
        String scenarioTaskId = protocolEntities.path("taskId").asText();
        assertFalse(scenarioTaskId.isBlank(), "协议审批场景应返回审批任务标识");
        assertEquals("RUNNING", protocolEntities.path("status").asText());

        JsonNode waiting = awaitAgUiEvent(tenant, executionId, "approval.waiting", 5000);
        String approvalTaskId = waiting.path("data").path("approvalTaskId").asText();
        assertEquals(scenarioTaskId, approvalTaskId, "场景返回的任务标识应与 approval.waiting 事件一致");
        MvcResult rejectResult = postJson("/api/protocol/agui/runs/" + executionId + "/commands", tenant,
                Map.of("type", "reject-approval",
                        "executionId", executionId,
                        "approvalTaskId", approvalTaskId,
                        "approver", "console-admin",
                        "reason", "控制台场景测试清理"));
        assertEquals(200, rejectResult.getResponse().getStatus(), () -> rawBody(rejectResult));
        assertTrue(json(rejectResult).path("accepted").asBoolean());
        JsonNode finished = awaitAgUiEvent(tenant, executionId, "run.finished", 5000);
        assertEquals("COMPLETED", finished.path("data").path("status").asText());
    }

    private JsonNode runDemoScenario(String tenantId, String scenarioId) throws Exception {
        MvcResult result = postJson("/api/console/demo/scenarios/" + scenarioId, tenantId, null);
        assertEquals(200, result.getResponse().getStatus(), () -> rawBody(result));
        assertFalse(rawBody(result).contains("cred.v1."), "场景结果不应包含一次性凭据明文");
        JsonNode scenario = json(result);
        assertEquals(scenarioId, scenario.path("scenarioId").asText());
        assertEquals("COMPLETED", scenario.path("status").asText());
        assertFalse(scenario.path("summary").asText().isBlank());
        return scenario;
    }

    private JsonNode awaitAgUiEvent(String tenantId, String executionId, String type, long timeoutMillis)
            throws Exception {
        long deadline = System.currentTimeMillis() + timeoutMillis;
        JsonNode events = null;
        while (System.currentTimeMillis() < deadline) {
            MvcResult result = getCall("/api/protocol/agui/runs/" + executionId + "/events", tenantId);
            if (result.getResponse().getStatus() == 200) {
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

    private MvcResult getCall(String path, String tenantId) throws Exception {
        return mockMvc.perform(get(path)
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

    private JsonNode body(MvcResult result) throws Exception {
        return objectMapper.readTree(rawBody(result));
    }

    private JsonNode findByField(JsonNode items, String field, String value) {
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

    private static String rawBody(MvcResult result) {
        try {
            return result.getResponse().getContentAsString(StandardCharsets.UTF_8);
        } catch (Exception ex) {
            return "";
        }
    }

    private JsonNode json(MvcResult result) throws Exception {
        return objectMapper.readTree(result.getResponse().getContentAsString(StandardCharsets.UTF_8));
    }

    private static String uniqueSuffix() {
        return UUID.randomUUID().toString().substring(0, 8);
    }

    /** 测试探针控制器：不依赖具体业务域，仅验证上下文解析与跨租户单资源判定。 */
    @RestController
    static class ProbeController {

        @GetMapping(PROBE)
        Map<String, Object> probe(HttpServletRequest http) {
            ConsoleRequestContext context = ConsoleRequestContext.resolve(http);
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("tenantId", context.tenantId());
            body.put("userId", context.userId());
            body.put("role", context.role().name());
            body.put("traceId", context.traceId());
            return body;
        }

        @GetMapping(RESOURCE_BASE + "{resourceId}")
        Map<String, Object> resource(@PathVariable String resourceId, HttpServletRequest http) {
            ConsoleRequestContext context = ConsoleRequestContext.resolve(http);
            context.requireSameTenant(OWNER_TENANT, "演示资源", resourceId);
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("resourceId", resourceId);
            body.put("tenantId", context.tenantId());
            return body;
        }
    }
}
