package com.jn.harness.app.console;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.jn.harness.agent.catalog.AgentCatalog;
import com.jn.harness.agent.events.ExecutionEventStream;
import com.jn.harness.agent.execution.ExecutionStore;
import com.jn.harness.agent.loop.AgentRequest;
import com.jn.harness.agent.loop.AgentResult;
import com.jn.harness.agent.loop.AgentStep;
import com.jn.harness.app.console.service.ConsoleDemoRuntime;
import com.jn.harness.app.web.TraceFilter;
import com.jn.harness.common.event.AgentEvent;
import com.jn.harness.common.event.AgentEventType;
import com.jn.harness.knowledge.ingest.DocumentIngestionPipeline;
import com.jn.harness.knowledge.ingest.DocumentIngestionRequest;
import com.jn.harness.knowledge.model.Classification;
import com.jn.harness.knowledge.tools.PlatformToolCatalog;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 控制台演示运行时与 Agent 控制台测试：覆盖脚本化模型多轮工具调用、共享事件流与执行存储写入。
 */
@SpringBootTest(properties = {
        "harness.storage.queue-dir=${java.io.tmpdir}/jn-harness-console-agent-${random.uuid}/queues"
})
@AutoConfigureMockMvc
@ActiveProfiles("local")
class ConsoleAgentTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private ConsoleDemoRuntime demoRuntime;

    @Autowired
    private AgentCatalog agentCatalog;

    @Autowired
    private ExecutionEventStream executionEventStream;

    @Autowired
    private ExecutionStore executionStore;

    @Autowired
    private DocumentIngestionPipeline ingestionPipeline;

    // ------------------------------------------------------------------ 9.1 脚本化运行时

    @Test
    void scriptedRuntimeRunsMultiRoundReportExecutionWithSharedStreamAndStore() {
        String suffix = uniqueSuffix();
        String tenant = "console-agent-" + suffix;
        agentCatalog.enableForTenant(tenant, AgentCatalog.REPORT_GEN);
        ingestionPipeline.ingest(DocumentIngestionRequest.of(tenant, "report-2026q1.md",
                        "2026Q1 季度经营报告：本季度收入同比增长，成本环比下降，华东区回款风险需要重点关注。")
                .withDocumentId("console-agent-report-doc-" + suffix)
                .withClassification(Classification.INTERNAL));
        String executionId = "exec-console-agent-" + suffix;
        String traceId = "trace-console-agent-" + suffix;

        AgentResult result = demoRuntime.execute(AgentRequest.builder()
                .tenantId(tenant)
                .userId("console-user")
                .agentId(AgentCatalog.REPORT_GEN)
                .input("多轮自主执行：生成季度经营报告")
                .executionId(executionId)
                .traceId(traceId)
                .build());

        assertTrue(result.succeeded(), "脚本化多轮执行应成功完成: " + result.terminationReason());
        assertTrue(result.iterations() >= 2,
                "多轮自主执行应至少经过 2 轮迭代，实际: " + result.iterations());
        assertTrue(result.conclusion().contains("季度经营报告"),
                "结论应包含季度经营报告说明: " + result.conclusion());
        assertTrue(result.conclusion().contains("已完成多轮自主执行"),
                "结论应包含多轮执行说明: " + result.conclusion());

        List<String> toolCallSteps = result.trace().stream()
                .filter(step -> "TOOL_CALL".equals(step.phase()))
                .map(step -> String.valueOf(step.detail().get("toolId")))
                .toList();
        assertEquals(List.of(PlatformToolCatalog.TOOL_EVIDENCE_SEARCH,
                PlatformToolCatalog.TOOL_REPORT_GENERATE), toolCallSteps,
                "执行轨迹应依序包含证据检索与报告生成工具调用步骤");
        assertTrue(result.trace().stream().anyMatch(step -> "TOOL_CALL".equals(step.phase())
                        && step.summary().contains(PlatformToolCatalog.TOOL_EVIDENCE_SEARCH)),
                "轨迹步骤摘要应包含 evidence_search");
        assertTrue(result.trace().stream().anyMatch(step -> "TOOL_CALL".equals(step.phase())
                        && step.summary().contains(PlatformToolCatalog.TOOL_REPORT_GENERATE)),
                "轨迹步骤摘要应包含 report_generate");

        List<AgentEvent> streamedEvents = executionEventStream.history(executionId);
        assertFalse(streamedEvents.isEmpty(), "执行事件应进入共享 ExecutionEventStream");
        List<AgentEventType> eventTypes = streamedEvents.stream()
                .map(AgentEvent::type)
                .collect(Collectors.toList());
        assertTrue(eventTypes.contains(AgentEventType.EXECUTION_STARTED), "共享事件流应包含执行开始事件");
        assertTrue(eventTypes.contains(AgentEventType.TOOL_CALL), "共享事件流应包含工具调用事件");
        assertTrue(eventTypes.contains(AgentEventType.CONCLUSION), "共享事件流应包含结论事件");
        assertTrue(eventTypes.contains(AgentEventType.EXECUTION_FINISHED), "共享事件流应包含执行结束事件");
        for (int i = 1; i < streamedEvents.size(); i++) {
            assertTrue(streamedEvents.get(i).seq() > streamedEvents.get(i - 1).seq(),
                    "共享事件流序号应严格递增");
        }
        assertEquals(result.events().size(), streamedEvents.size(),
                "执行结果事件快照应与共享事件流历史一致");

        AgentResult stored = executionStore.findForTenant(tenant, executionId)
                .orElseThrow(() -> new AssertionError("执行结果应写入共享 ExecutionStore"));
        assertEquals(result.conclusion(), stored.conclusion());
        assertEquals(result.iterations(), stored.iterations());
    }

    // ------------------------------------------------------------------ 9.2 控制台端点

    @Test
    void consoleAgentEndpointsExposeCatalogExecutionDetailEventsAndTenantIsolation() throws Exception {
        // Agent 目录：演示租户默认启用六类内置垂直 Agent
        MvcResult catalogResult = getCall("/api/console/agents", "demo-tenant");
        assertEquals(200, catalogResult.getResponse().getStatus());
        JsonNode catalog = json(catalogResult);
        assertTrue(catalog.path("total").asInt() >= 6, "Agent 目录应至少包含内置六个 Agent");
        for (String agentId : List.of(AgentCatalog.REPORT_GEN, AgentCatalog.RAG_CHAT,
                AgentCatalog.CUSTOMER_FOLLOWUP, AgentCatalog.STRESS_ORCHESTRATION,
                AgentCatalog.DEFECT_TRIAGE, AgentCatalog.CASE_HEAL)) {
            JsonNode item = findByField(catalog.path("items"), "agentId", agentId);
            assertNotNull(item, "Agent 目录应包含内置 Agent: " + agentId);
            assertFalse(item.path("name").asText().isBlank());
            assertFalse(item.path("logicalModel").asText().isBlank());
            assertFalse(item.path("domain").asText().isBlank());
            assertTrue(item.path("enabled").asBoolean());
            assertTrue(item.path("tools").isArray() && !item.path("tools").isEmpty());
            assertTrue(item.path("maxIterations").asInt() > 0);
            assertTrue(item.path("tokenBudget").asInt() > 0);
            assertTrue(item.path("timeoutMs").asLong() > 0);
        }

        // 触发演示执行：使用预生成 executionId 与独立租户
        String suffix = uniqueSuffix();
        String tenant = "console-agent-api-" + suffix;
        String otherTenant = "console-agent-other-" + suffix;
        agentCatalog.enableForTenant(tenant, AgentCatalog.REPORT_GEN);
        ingestionPipeline.ingest(DocumentIngestionRequest.of(tenant, "report-2026q1.md",
                        "2026Q1 季度经营报告：本季度收入同比增长，成本环比下降，华东区回款风险需要重点关注。")
                .withDocumentId("console-agent-api-doc-" + suffix)
                .withClassification(Classification.INTERNAL));
        String executionId = "exec-console-agent-api-" + suffix;
        MvcResult submitResult = postJson("/api/console/agents/executions", tenant, Map.of(
                "agentId", AgentCatalog.REPORT_GEN,
                "input", "多轮自主执行：生成季度经营报告",
                "executionId", executionId,
                "maxIterations", 6,
                "tokenBudget", 4096,
                "timeoutMs", 15000));
        assertEquals(200, submitResult.getResponse().getStatus());
        JsonNode submitted = json(submitResult);
        assertEquals(executionId, submitted.path("executionId").asText());
        assertEquals(tenant, submitted.path("tenantId").asText());
        assertEquals(AgentCatalog.REPORT_GEN, submitted.path("agentId").asText());
        assertEquals("COMPLETED", submitted.path("status").asText());
        assertFalse(submitted.path("terminationReason").asText().isBlank(), "执行详情应返回 terminationReason");
        assertTrue(submitted.path("conclusion").asText().contains("季度经营报告"));
        assertTrue(submitted.path("iterations").asInt() >= 2);
        assertTrue(submitted.path("inputTokens").asInt() > 0);
        assertTrue(submitted.path("outputTokens").asInt() > 0);
        assertEquals(submitted.path("inputTokens").asInt() + submitted.path("outputTokens").asInt(),
                submitted.path("totalTokens").asInt(), "总 Token 应等于输入与输出之和");
        assertTrue(submitted.path("errorCode").isNull() || submitted.path("errorCode").asText().isBlank(),
                "成功执行不应返回 errorCode");
        assertFalse(submitted.path("traceId").asText().isBlank());
        assertFalse(submitted.path("startedAt").asText().isBlank());
        assertFalse(submitted.path("finishedAt").asText().isBlank());
        JsonNode trace = submitted.path("trace");
        assertTrue(trace.isArray() && !trace.isEmpty(), "执行详情应返回轨迹步骤");
        assertTrue(trace.findValuesAsText("phase").contains("TOOL_CALL"), "轨迹应包含工具调用步骤");
        JsonNode events = submitted.path("events");
        assertTrue(events.isArray() && !events.isEmpty(), "执行详情应返回事件列表");
        long previousSeq = 0;
        for (JsonNode event : events) {
            assertTrue(event.path("seq").asLong() > previousSeq, "事件序号应严格递增");
            previousSeq = event.path("seq").asLong();
        }
        long maxSeq = previousSeq;

        // 执行详情查询
        MvcResult detailResult = getCall("/api/console/agents/executions/" + executionId, tenant);
        assertEquals(200, detailResult.getResponse().getStatus());
        JsonNode detail = json(detailResult);
        assertEquals(executionId, detail.path("executionId").asText());
        assertEquals("COMPLETED", detail.path("status").asText());
        assertEquals(submitted.path("conclusion").asText(), detail.path("conclusion").asText());
        assertEquals(submitted.path("iterations").asInt(), detail.path("iterations").asInt());
        assertEquals(submitted.path("totalTokens").asInt(), detail.path("totalTokens").asInt());
        assertTrue(detail.path("trace").isArray() && !detail.path("trace").isEmpty());
        assertEquals(events.size(), detail.path("events").size());

        // 执行记录列表：按 startedAt 倒序并包含新执行摘要
        MvcResult listResult = getCall("/api/console/agents/executions", tenant);
        assertEquals(200, listResult.getResponse().getStatus());
        JsonNode list = json(listResult);
        JsonNode summary = findByField(list.path("items"), "executionId", executionId);
        assertNotNull(summary, "执行列表应包含新提交执行");
        assertEquals("COMPLETED", summary.path("status").asText());
        assertEquals(submitted.path("iterations").asInt(), summary.path("iterations").asInt());
        assertTrue(summary.path("traceStepCount").asInt() >= 1);
        assertEquals(events.size(), summary.path("eventCount").asInt());
        assertTrue(summary.path("events").isMissingNode(), "执行摘要不应包含事件明细");

        // 按 afterSeq 增量读取：仅返回 seq > afterSeq 且严格递增
        long afterSeq = events.get(events.size() / 2).path("seq").asLong();
        int expectedRemaining = 0;
        for (JsonNode event : events) {
            if (event.path("seq").asLong() > afterSeq) {
                expectedRemaining++;
            }
        }
        MvcResult eventsResult = getCall("/api/console/agents/executions/" + executionId
                + "/events?afterSeq=" + afterSeq, tenant);
        assertEquals(200, eventsResult.getResponse().getStatus());
        JsonNode eventsResponse = json(eventsResult);
        assertEquals(executionId, eventsResponse.path("executionId").asText());
        assertEquals(afterSeq, eventsResponse.path("afterSeq").asLong());
        assertEquals(maxSeq, eventsResponse.path("maxSeq").asLong());
        JsonNode filtered = eventsResponse.path("events");
        assertTrue(filtered.isArray() && !filtered.isEmpty());
        assertEquals(expectedRemaining, filtered.size(), "afterSeq 过滤应只保留序号更大的事件");
        long lastSeq = afterSeq;
        for (JsonNode event : filtered) {
            assertTrue(event.path("seq").asLong() > lastSeq, "afterSeq 过滤后事件序号应严格递增");
            lastSeq = event.path("seq").asLong();
        }
        assertEquals(maxSeq, lastSeq, "过滤结果最后一条应等于最大序号");

        MvcResult emptyEvents = getCall("/api/console/agents/executions/" + executionId
                + "/events?afterSeq=" + maxSeq, tenant);
        assertEquals(200, emptyEvents.getResponse().getStatus());
        assertTrue(json(emptyEvents).path("events").isEmpty(), "afterSeq 等于最大序号时应返回空事件");

        // 跨租户访问详情与事件统一 404，列表不可见
        MvcResult crossDetail = getCall("/api/console/agents/executions/" + executionId, otherTenant);
        assertEquals(404, crossDetail.getResponse().getStatus());
        assertError(crossDetail, 40400, "NOT_FOUND");
        MvcResult crossEvents = getCall("/api/console/agents/executions/" + executionId
                + "/events?afterSeq=0", otherTenant);
        assertEquals(404, crossEvents.getResponse().getStatus());
        assertError(crossEvents, 40400, "NOT_FOUND");
        MvcResult otherList = getCall("/api/console/agents/executions", otherTenant);
        assertEquals(200, otherList.getResponse().getStatus());
        assertNull(findByField(json(otherList).path("items"), "executionId", executionId),
                "其他租户执行列表不应包含该执行");

        // 缺少输入与负数 afterSeq 返回统一校验错误
        MvcResult invalidSubmit = postJson("/api/console/agents/executions", tenant,
                Map.of("agentId", AgentCatalog.REPORT_GEN, "input", " "));
        assertEquals(400, invalidSubmit.getResponse().getStatus());
        assertError(invalidSubmit, 40001, "VALIDATION_ERROR");
        MvcResult invalidSeq = getCall("/api/console/agents/executions/" + executionId
                + "/events?afterSeq=-1", tenant);
        assertEquals(400, invalidSeq.getResponse().getStatus());
        assertError(invalidSeq, 40001, "VALIDATION_ERROR");
    }

    // ------------------------------------------------------------------ 辅助方法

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

    private static String uniqueSuffix() {
        return UUID.randomUUID().toString().replace("-", "").substring(0, 8);
    }
}
