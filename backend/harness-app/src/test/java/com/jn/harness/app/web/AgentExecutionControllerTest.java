package com.jn.harness.app.web;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 阶段 4（4.6）Agent 执行 REST 接口集成测试：
 * 覆盖任务提交、执行轨迹与结论查询、事件时间线查询，以及跨租户隔离、未启用租户拒绝与参数校验错误。
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("local")
class AgentExecutionControllerTest {

    private static final String DEMO_TENANT = "demo-tenant";
    private static final String BASE = "/api/agents/executions";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Test
    void submitExecutionReturnsConclusionTraceAndEventsThenDetailIsQueryable() throws Exception {
        String traceId = "trace-api-" + uniqueSuffix();
        String input = "生成 2026Q1 收入分析报告 " + uniqueSuffix();
        String body = objectMapper.writeValueAsString(Map.of(
                "agentId", "report-gen",
                "sessionId", "sess-api-1",
                "input", input));

        MvcResult submitResult = mockMvc.perform(post(BASE)
                        .header(TraceFilter.HEADER_TENANT_ID, DEMO_TENANT)
                        .header(TraceFilter.HEADER_USER_ID, "u-demo")
                        .header(TraceFilter.HEADER_TRACE_ID, traceId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isOk())
                .andExpect(header().string(TraceFilter.HEADER_TRACE_ID, traceId))
                .andReturn();
        JsonNode submitted = json(submitResult);

        String executionId = submitted.path("executionId").asText();
        assertFalse(executionId.isBlank(), "提交应返回执行标识");
        assertEquals("sess-api-1", submitted.path("sessionId").asText());
        assertEquals(DEMO_TENANT, submitted.path("tenantId").asText());
        assertEquals("report-gen", submitted.path("agentId").asText());
        assertEquals(traceId, submitted.path("traceId").asText());
        assertEquals("COMPLETED", submitted.path("status").asText());
        assertEquals("模型自主得出结论", submitted.path("terminationReason").asText());
        assertTrue(submitted.path("conclusion").asText().contains("确定性模型桩"),
                "结论应来自 LLM 网关确定性模型桩: " + submitted.path("conclusion").asText());
        assertTrue(submitted.path("conclusion").asText().contains("2026Q1"),
                "结论应包含任务输入摘要");
        assertEquals(1, submitted.path("iterations").asInt());
        assertTrue(submitted.path("totalTokens").asInt() > 0, "应统计模型 token 消耗");
        assertTrue(submitted.path("startedAt").asText().length() > 0);
        assertTrue(submitted.path("finishedAt").asText().length() > 0);
        assertFalse(submitted.path("trace").isEmpty(), "应返回执行轨迹");
        assertFalse(submitted.path("events").isEmpty(), "应返回结构化事件");

        List<String> phases = new ArrayList<>();
        submitted.path("trace").forEach(step -> phases.add(step.path("phase").asText()));
        assertEquals("EXECUTION_STARTED", phases.get(0));
        assertTrue(phases.contains("PLANNING"), "轨迹应包含规划阶段: " + phases);
        assertTrue(phases.contains("MODEL_REQUEST"), "轨迹应包含模型请求阶段: " + phases);
        assertTrue(phases.contains("CONCLUSION"), "轨迹应包含结论阶段: " + phases);
        assertEquals("EXECUTION_FINISHED", phases.get(phases.size() - 1));

        List<JsonNode> events = eventsOf(submitted);
        assertEquals("EXECUTION_STARTED", events.get(0).path("type").asText());
        assertEquals("EXECUTION_FINISHED", events.get(events.size() - 1).path("type").asText());
        assertTrue(eventTypes(events).containsAll(
                List.of("EXECUTION_STARTED", "PLANNING", "MODEL_REQUEST", "CONCLUSION", "EXECUTION_FINISHED")),
                "事件流应覆盖规划、模型请求、结论与收尾: " + eventTypes(events));
        for (int i = 0; i < events.size(); i++) {
            assertEquals(i + 1L, events.get(i).path("seq").asLong(), "事件序号应严格递增");
        }

        // 查询执行详情：返回一致的轨迹与结论
        MvcResult detailResult = mockMvc.perform(get(BASE + "/" + executionId)
                        .header(TraceFilter.HEADER_TENANT_ID, DEMO_TENANT))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode detail = json(detailResult);
        assertEquals(executionId, detail.path("executionId").asText());
        assertEquals("COMPLETED", detail.path("status").asText());
        assertEquals(submitted.path("conclusion").asText(), detail.path("conclusion").asText());
        assertEquals(phases.size(), detail.path("trace").size());
        assertEquals(events.size(), detail.path("events").size());

        // 查询事件列表：可按执行标识拉取完整事件时间线
        MvcResult eventsResult = mockMvc.perform(get(BASE + "/" + executionId + "/events")
                        .header(TraceFilter.HEADER_TENANT_ID, DEMO_TENANT))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode eventsBody = json(eventsResult);
        assertEquals(executionId, eventsBody.path("executionId").asText());
        assertEquals(events.size(), eventsBody.path("events").size());
        assertEquals("EXECUTION_STARTED", eventsBody.path("events").get(0).path("type").asText());
        JsonNode firstEvent = eventsBody.path("events").get(0);
        assertEquals(DEMO_TENANT, firstEvent.path("tenantId").asText());
        assertEquals("report-gen", firstEvent.path("agentId").asText());
        assertEquals(traceId, firstEvent.path("traceId").asText());
    }

    @Test
    void submissionHonorsPreassignedExecutionIdAndFallsBackWhenTraceHeaderMissing() throws Exception {
        String executionId = "exec-api-" + uniqueSuffix();
        String body = objectMapper.writeValueAsString(Map.of(
                "agentId", "rag-chat",
                "executionId", executionId,
                "input", "所得税政策 FAQ 咨询 " + uniqueSuffix()));

        MvcResult result = mockMvc.perform(post(BASE)
                        .header(TraceFilter.HEADER_TENANT_ID, DEMO_TENANT)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isOk())
                .andExpect(header().exists(TraceFilter.HEADER_TRACE_ID))
                .andReturn();
        String responseTraceId = result.getResponse().getHeader(TraceFilter.HEADER_TRACE_ID);
        JsonNode submitted = json(result);

        assertEquals(executionId, submitted.path("executionId").asText());
        assertNotNull(responseTraceId);
        assertEquals(responseTraceId, submitted.path("traceId").asText(),
                "未传 trace 头时应使用过滤器生成的 trace_id");
        assertEquals("COMPLETED", submitted.path("status").asText());
        assertTrue(submitted.path("conclusion").asText().contains("确定性模型桩"));
    }

    @Test
    void detailAndEventsAreTenantIsolatedAndUnknownExecutionReturnsNotFound() throws Exception {
        String input = "跨租户隔离验证报告 " + uniqueSuffix();
        JsonNode submitted = submit(DEMO_TENANT, "report-gen", input);
        String executionId = submitted.path("executionId").asText();

        mockMvc.perform(get(BASE + "/" + executionId)
                        .header(TraceFilter.HEADER_TENANT_ID, "other-tenant"))
                .andExpect(status().isNotFound());
        JsonNode crossTenant = json(mockMvc.perform(get(BASE + "/" + executionId)
                        .header(TraceFilter.HEADER_TENANT_ID, "other-tenant"))
                .andExpect(status().isNotFound())
                .andReturn());
        assertEquals("NOT_FOUND", crossTenant.path("error").path("errorCode").asText());
        assertEquals(40400, crossTenant.path("error").path("code").asInt());

        mockMvc.perform(get(BASE + "/" + executionId + "/events")
                        .header(TraceFilter.HEADER_TENANT_ID, "other-tenant"))
                .andExpect(status().isNotFound());

        JsonNode missing = json(mockMvc.perform(get(BASE + "/exec-not-exists-" + uniqueSuffix())
                        .header(TraceFilter.HEADER_TENANT_ID, DEMO_TENANT))
                .andExpect(status().isNotFound())
                .andReturn());
        assertEquals("NOT_FOUND", missing.path("error").path("errorCode").asText());
    }

    @Test
    void unenabledTenantSubmissionIsForbiddenWithTenantDetails() throws Exception {
        String body = objectMapper.writeValueAsString(Map.of(
                "agentId", "report-gen",
                "input", "未启用租户提交 " + uniqueSuffix()));

        MvcResult result = mockMvc.perform(post(BASE)
                        .header(TraceFilter.HEADER_TENANT_ID, "other-tenant")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isForbidden())
                .andReturn();
        JsonNode error = json(result).path("error");
        assertEquals(40301, error.path("code").asInt());
        assertEquals("FORBIDDEN", error.path("errorCode").asText());
        assertEquals("other-tenant", error.path("details").path("tenantId").asText());
        assertEquals("report-gen", error.path("details").path("agentId").asText());
    }

    @Test
    void missingTenantHeaderReturnsValidationError() throws Exception {
        String body = objectMapper.writeValueAsString(Map.of(
                "agentId", "report-gen",
                "input", "缺少租户头 " + uniqueSuffix()));

        MvcResult result = mockMvc.perform(post(BASE)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isBadRequest())
                .andReturn();
        JsonNode error = json(result).path("error");
        assertEquals(40001, error.path("code").asInt());
        assertEquals("VALIDATION_ERROR", error.path("errorCode").asText());
        assertEquals(TraceFilter.HEADER_TENANT_ID, error.path("details").path("header").asText());
    }

    @Test
    void unknownAgentMissingInputAndInvalidBodyReturnExpectedErrors() throws Exception {
        JsonNode unknownAgent = json(mockMvc.perform(post(BASE)
                        .header(TraceFilter.HEADER_TENANT_ID, DEMO_TENANT)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "agentId", "ghost-agent", "input", "x"))))
                .andExpect(status().isNotFound())
                .andReturn());
        assertEquals("NOT_FOUND", unknownAgent.path("error").path("errorCode").asText());
        assertEquals("ghost-agent", unknownAgent.path("error").path("details").path("agentId").asText());

        JsonNode missingInput = json(mockMvc.perform(post(BASE)
                        .header(TraceFilter.HEADER_TENANT_ID, DEMO_TENANT)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("agentId", "report-gen"))))
                .andExpect(status().isBadRequest())
                .andReturn());
        assertEquals("VALIDATION_ERROR", missingInput.path("error").path("errorCode").asText());
        assertEquals("input", missingInput.path("error").path("details").path("field").asText());

        mockMvc.perform(post(BASE)
                        .header(TraceFilter.HEADER_TENANT_ID, DEMO_TENANT)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(""))
                .andExpect(status().isBadRequest());

        mockMvc.perform(post(BASE)
                        .header(TraceFilter.HEADER_TENANT_ID, DEMO_TENANT)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{not-json"))
                .andExpect(status().isBadRequest());

        JsonNode badRole = json(mockMvc.perform(post(BASE)
                        .header(TraceFilter.HEADER_TENANT_ID, DEMO_TENANT)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "agentId", "report-gen", "input", "x", "role", "SUPER_ROOT"))))
                .andExpect(status().isBadRequest())
                .andReturn());
        assertEquals("VALIDATION_ERROR", badRole.path("error").path("errorCode").asText());
        assertEquals("role", badRole.path("error").path("details").path("field").asText());
    }

    @Test
    void customerFollowupAgentUsesGatewayStubAndRecordsAdminRole() throws Exception {
        String body = objectMapper.writeValueAsString(Map.of(
                "agentId", "customer-followup",
                "input", "为华东区重点客户生成跟进计划 " + uniqueSuffix(),
                "role", "TENANT_ADMIN"));

        JsonNode submitted = json(mockMvc.perform(post(BASE)
                        .header(TraceFilter.HEADER_TENANT_ID, DEMO_TENANT)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isOk())
                .andReturn());
        assertEquals("customer-followup", submitted.path("agentId").asText());
        assertEquals("COMPLETED", submitted.path("status").asText());
        assertTrue(submitted.path("conclusion").asText().contains("deepseek-chat-stub"),
                "客户跟进应路由到对话模型后端: " + submitted.path("conclusion").asText());
    }

    private JsonNode submit(String tenantId, String agentId, String input) throws Exception {
        String body = objectMapper.writeValueAsString(Map.of("agentId", agentId, "input", input));
        MvcResult result = mockMvc.perform(post(BASE)
                        .header(TraceFilter.HEADER_TENANT_ID, tenantId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isOk())
                .andReturn();
        return json(result);
    }

    private JsonNode json(MvcResult result) throws Exception {
        return objectMapper.readTree(result.getResponse().getContentAsString(StandardCharsets.UTF_8));
    }

    private static List<JsonNode> eventsOf(JsonNode body) {
        List<JsonNode> events = new ArrayList<>();
        body.path("events").forEach(events::add);
        return events;
    }

    private static List<String> eventTypes(List<JsonNode> events) {
        return events.stream().map(event -> event.path("type").asText()).toList();
    }

    private static String uniqueSuffix() {
        return UUID.randomUUID().toString().substring(0, 8);
    }
}
