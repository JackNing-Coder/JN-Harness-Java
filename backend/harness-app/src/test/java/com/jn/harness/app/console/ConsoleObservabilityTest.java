package com.jn.harness.app.console;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.jn.harness.agent.catalog.AgentCatalog;
import com.jn.harness.agent.events.ExecutionEventStream;
import com.jn.harness.app.web.TraceFilter;
import com.jn.harness.common.event.AgentEvent;
import com.jn.harness.common.event.AgentEventType;
import com.jn.harness.observability.audit.AuditRecord;
import com.jn.harness.observability.audit.AuditService;
import com.jn.harness.observability.log.StructuredLogCollector;
import com.jn.harness.observability.metrics.MetricsService;
import com.jn.harness.observability.trace.SpanRecord;
import com.jn.harness.observability.trace.SpanStore;
import com.jn.harness.observability.trace.Tracer;
import com.jn.harness.session.model.ExecutionStatus;
import com.jn.harness.session.model.RecoveryEvent;
import com.jn.harness.session.model.SessionCommand;
import com.jn.harness.session.service.SessionRegistry;
import com.jn.harness.session.service.SessionScheduler;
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
import java.time.Duration;
import java.time.Instant;
import java.util.HashSet;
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
 * 可观测控制台集成测试：覆盖跨服务 span 的链路树还原（根/子 span 父子关系、层级深度与耗时）、
 * 关联日志与审计、租户隔离与平台审计角色跨租户读取留痕，日志过滤与参数校验，
 * 以及指标快照与时间序列、审计查询与告警规则评估通知。
 */
@SpringBootTest(properties = {
        "harness.storage.queue-dir=${java.io.tmpdir}/jn-harness-console-observability-${random.uuid}/queues"
})
@AutoConfigureMockMvc
@ActiveProfiles("local")
class ConsoleObservabilityTest {

    private static final String OBSERVABILITY_BASE = "/api/console/observability";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private SpanStore spanStore;

    @Autowired
    private StructuredLogCollector logCollector;

    @Autowired
    private AuditService auditService;

    @Autowired
    private MetricsService metricsService;

    @Autowired
    private AgentCatalog agentCatalog;

    @Autowired
    private SessionScheduler sessionScheduler;

    @Autowired
    private SessionRegistry sessionRegistry;

    @Autowired
    private ExecutionEventStream executionEventStream;

    // ------------------------------------------------------------------ 8.1 链路、日志与审计

    @Test
    void crossServiceTraceTreeLogsAndAuditWithTenantIsolation() throws Exception {
        String tenant = uniqueTenant("obs");
        String otherTenant = uniqueTenant("obs-other");
        String traceId = "trace-obs-" + uniqueSuffix();
        String executionId = "exec-obs-" + uniqueSuffix();
        String rootSpanId = "span-root-" + uniqueSuffix();
        String planningSpanId = "span-plan-" + uniqueSuffix();
        String modelSpanId = "span-model-" + uniqueSuffix();
        String toolSpanId = "span-tool-" + uniqueSuffix();

        long base = 1_700_000_000_000L;
        spanStore.save(new SpanRecord(rootSpanId, traceId, null, Tracer.SPAN_AGENT_EXECUTION,
                base, base + 600L, 600L, "OK", tenant, executionId, "report-gen",
                Map.of("service", "harness-app")));
        spanStore.save(new SpanRecord(planningSpanId, traceId, rootSpanId, Tracer.SPAN_PLANNING,
                base + 50L, base + 300L, 250L, "OK", tenant, executionId, "report-gen",
                Map.of("service", "harness-runtime", "iterations", 2)));
        spanStore.save(new SpanRecord(modelSpanId, traceId, planningSpanId, Tracer.SPAN_MODEL_REQUEST,
                base + 100L, base + 250L, 150L, "ERROR", tenant, executionId, "report-gen",
                Map.of("service", "llm-gateway", "error", "MODEL_TIMEOUT")));
        spanStore.save(new SpanRecord(toolSpanId, traceId, rootSpanId, Tracer.SPAN_TOOL_CALL,
                base + 300L, base + 500L, 200L, "OK", tenant, executionId, "report-gen",
                Map.of("service", "knowledge-hub", "toolId", "console_l3_wipe_tool")));

        logCollector.log(traceId, tenant, "agent-runtime", "INFO", "执行开始", Map.of("step", 1));
        logCollector.log(traceId, tenant, "agent-runtime", "WARN", "工具被拒绝",
                Map.of("toolId", "console_l3_wipe_tool"));
        AuditRecord audit = auditService.append(new AuditRecord(null, executionId, tenant, "console-user",
                "report-gen", traceId, AuditService.CATEGORY_TOOL_DECISION, null, null, "工具判定",
                Map.of("toolId", "console_l3_wipe_tool"), List.of(), null, null, null, Instant.now()));
        assertNotNull(audit.id());

        // 链路列表：按租户过滤，spanLimit 截断预览
        MvcResult listResult = getCallAs(OBSERVABILITY_BASE + "/traces", tenant, "console-user", null,
                "spanLimit", "2");
        assertEquals(200, listResult.getResponse().getStatus());
        JsonNode traceList = json(listResult);
        assertTrue(traceList.path("total").asInt() >= 1);
        JsonNode summary = findByField(traceList.path("items"), "traceId", traceId);
        assertNotNull(summary, "本租户链路列表应包含该 trace");
        assertEquals(tenant, summary.path("tenantId").asText());
        assertEquals(rootSpanId, summary.path("rootSpanId").asText());
        assertEquals(Tracer.SPAN_AGENT_EXECUTION, summary.path("rootSpanName").asText());
        assertEquals("OK", summary.path("status").asText());
        assertEquals(base, summary.path("startMillis").asLong());
        assertEquals(base + 600L, summary.path("endMillis").asLong());
        assertEquals(600L, summary.path("durationMillis").asLong());
        assertEquals(4, summary.path("spanCount").asInt());
        assertEquals(1, summary.path("errorSpanCount").asInt());
        assertEquals(executionId, summary.path("executionId").asText());
        assertEquals("report-gen", summary.path("agentId").asText());
        assertEquals(2, summary.path("spans").size(), "spanLimit 应截断预览 span 数量");
        assertEquals(rootSpanId, summary.path("spans").get(0).path("spanId").asText());
        assertEquals(0, summary.path("spans").get(0).path("depth").asInt());
        assertEquals(planningSpanId, summary.path("spans").get(1).path("spanId").asText());
        assertEquals(1, summary.path("spans").get(1).path("depth").asInt());

        MvcResult otherList = getCall(OBSERVABILITY_BASE + "/traces", otherTenant);
        assertEquals(200, otherList.getResponse().getStatus());
        JsonNode otherListBody = json(otherList);
        assertEquals(0, otherListBody.path("total").asInt());
        assertNull(findByField(otherListBody.path("items"), "traceId", traceId),
                "其他租户链路列表不应包含该 trace");

        // 链路详情：根/子 span 父子关系、层级深度、耗时与属性
        MvcResult detailResult = getCall(OBSERVABILITY_BASE + "/traces/" + traceId, tenant);
        assertEquals(200, detailResult.getResponse().getStatus());
        JsonNode detail = json(detailResult);
        JsonNode trace = detail.path("trace");
        assertEquals(traceId, trace.path("traceId").asText());
        assertEquals(rootSpanId, trace.path("rootSpanId").asText());
        assertEquals(600L, trace.path("totalDurationMs").asLong());
        assertTrue(trace.path("complete").asBoolean());
        JsonNode spans = trace.path("spans");
        assertEquals(4, spans.size());

        JsonNode root = spans.get(0);
        assertEquals(rootSpanId, root.path("spanId").asText());
        assertTrue(root.path("parentSpanId").isMissingNode(), "根 span 不应包含 parentSpanId");
        assertEquals(Tracer.SPAN_AGENT_EXECUTION, root.path("name").asText());
        assertEquals(0, root.path("depth").asInt());
        assertEquals(600L, root.path("durationMillis").asLong());
        assertEquals("OK", root.path("status").asText());
        assertFalse(root.path("error").asBoolean());
        assertEquals(tenant, root.path("tenantId").asText());
        assertEquals(executionId, root.path("executionId").asText());
        assertEquals("report-gen", root.path("agentId").asText());
        assertEquals("harness-app", root.path("attributes").path("service").asText());

        JsonNode planning = spans.get(1);
        assertEquals(planningSpanId, planning.path("spanId").asText());
        assertEquals(rootSpanId, planning.path("parentSpanId").asText());
        assertEquals(1, planning.path("depth").asInt());
        assertEquals(250L, planning.path("durationMillis").asLong());
        assertEquals("harness-runtime", planning.path("attributes").path("service").asText());

        JsonNode model = spans.get(2);
        assertEquals(modelSpanId, model.path("spanId").asText());
        assertEquals(planningSpanId, model.path("parentSpanId").asText());
        assertEquals(2, model.path("depth").asInt());
        assertEquals(150L, model.path("durationMillis").asLong());
        assertEquals("ERROR", model.path("status").asText());
        assertTrue(model.path("error").asBoolean());
        assertEquals("llm-gateway", model.path("attributes").path("service").asText());
        assertEquals("MODEL_TIMEOUT", model.path("attributes").path("error").asText());

        JsonNode tool = spans.get(3);
        assertEquals(toolSpanId, tool.path("spanId").asText());
        assertEquals(rootSpanId, tool.path("parentSpanId").asText());
        assertEquals(1, tool.path("depth").asInt());
        assertEquals(200L, tool.path("durationMillis").asLong());
        assertEquals("knowledge-hub", tool.path("attributes").path("service").asText());

        // 关联日志与审计
        JsonNode logs = detail.path("logs");
        assertEquals(2, logs.size(), "trace 详情应包含该 trace 的两条日志");
        assertEquals("INFO", logs.get(0).path("level").asText());
        assertEquals("执行开始", logs.get(0).path("message").asText());
        assertEquals("agent-runtime", logs.get(0).path("component").asText());
        assertEquals(tenant, logs.get(0).path("tenantId").asText());
        assertEquals(1, logs.get(0).path("fields").path("step").asInt());
        assertEquals("WARN", logs.get(1).path("level").asText());
        assertEquals("console_l3_wipe_tool", logs.get(1).path("fields").path("toolId").asText());
        assertTrue(logs.get(0).path("timestampMillis").asLong()
                <= logs.get(1).path("timestampMillis").asLong(), "日志应按时间升序");

        JsonNode audits = detail.path("audits");
        assertEquals(1, audits.size());
        assertEquals(AuditService.CATEGORY_TOOL_DECISION, audits.get(0).path("category").asText());
        assertEquals(traceId, audits.get(0).path("traceId").asText());
        assertEquals(executionId, audits.get(0).path("executionId").asText());
        assertEquals(tenant, audits.get(0).path("tenantId").asText());
        assertEquals("工具判定", audits.get(0).path("summary").asText());
        assertEquals("console_l3_wipe_tool", audits.get(0).path("detail").path("toolId").asText());
        assertEquals(audit.id(), audits.get(0).path("auditId").asText());

        // 未知链路返回 404
        MvcResult unknownTrace = getCall(OBSERVABILITY_BASE + "/traces/trace-missing-" + uniqueSuffix(), tenant);
        assertEquals(404, unknownTrace.getResponse().getStatus());
        assertError(unknownTrace, 40400, "NOT_FOUND");

        // 普通角色跨租户读取链路被禁止
        MvcResult forbiddenTrace = getCall(OBSERVABILITY_BASE + "/traces/" + traceId, otherTenant);
        assertEquals(403, forbiddenTrace.getResponse().getStatus());
        assertError(forbiddenTrace, 40301, "FORBIDDEN");

        // 平台审计角色跨租户可读，并产生 CROSS_TENANT_ACCESS 审计
        MvcResult auditorTrace = getCallAs(OBSERVABILITY_BASE + "/traces/" + traceId,
                otherTenant, "auditor-1", "PLATFORM_AUDITOR");
        assertEquals(200, auditorTrace.getResponse().getStatus());
        JsonNode auditorDetail = json(auditorTrace);
        assertEquals(4, auditorDetail.path("trace").path("spans").size());
        assertEquals(2, auditorDetail.path("logs").size());
        assertEquals(1, auditorDetail.path("audits").size());
        boolean crossTenantAudited = auditService.findAll().stream()
                .anyMatch(record -> AuditService.CATEGORY_CROSS_TENANT_ACCESS.equals(record.category())
                        && traceId.equals(record.traceId())
                        && otherTenant.equals(record.tenantId())
                        && "auditor-1".equals(record.userId()));
        assertTrue(crossTenantAudited, "平台审计角色跨租户读取应写入 CROSS_TENANT_ACCESS 审计");

        // 日志查询：按 traceId、级别、组件过滤与条数上限
        MvcResult traceLogs = getCall(OBSERVABILITY_BASE + "/logs", tenant, "traceId", traceId);
        assertEquals(200, traceLogs.getResponse().getStatus());
        JsonNode traceLogsBody = json(traceLogs);
        assertEquals(2, traceLogsBody.path("total").asInt());
        assertEquals(2, traceLogsBody.path("items").size());
        assertEquals(traceId, traceLogsBody.path("items").get(0).path("traceId").asText());

        MvcResult filteredLogs = getCall(OBSERVABILITY_BASE + "/logs", tenant,
                "level", "WARN", "component", "agent-runtime");
        assertEquals(200, filteredLogs.getResponse().getStatus());
        JsonNode filteredBody = json(filteredLogs);
        assertEquals(1, filteredBody.path("total").asInt());
        JsonNode filteredItem = filteredBody.path("items").get(0);
        assertEquals("WARN", filteredItem.path("level").asText());
        assertEquals("agent-runtime", filteredItem.path("component").asText());
        assertEquals(tenant, filteredItem.path("tenantId").asText());

        MvcResult limitedLogs = getCall(OBSERVABILITY_BASE + "/logs", tenant, "traceId", traceId, "limit", "1");
        assertEquals(200, limitedLogs.getResponse().getStatus());
        JsonNode limitedBody = json(limitedLogs);
        assertEquals(2, limitedBody.path("total").asInt());
        assertEquals(1, limitedBody.path("items").size());
        assertEquals("WARN", limitedBody.path("items").get(0).path("level").asText(),
                "limit 截断应保留最新日志");

        MvcResult otherTenantLogs = getCall(OBSERVABILITY_BASE + "/logs", otherTenant);
        assertEquals(200, otherTenantLogs.getResponse().getStatus());
        assertEquals(0, json(otherTenantLogs).path("total").asInt());

        // 普通角色跨租户按 traceId 查询日志被禁止；平台审计角色可读并留痕
        MvcResult forbiddenLogs = getCall(OBSERVABILITY_BASE + "/logs", otherTenant, "traceId", traceId);
        assertEquals(403, forbiddenLogs.getResponse().getStatus());
        assertError(forbiddenLogs, 40301, "FORBIDDEN");

        MvcResult auditorLogs = getCallAs(OBSERVABILITY_BASE + "/logs", otherTenant, "auditor-2", "PLATFORM_AUDITOR",
                "traceId", traceId);
        assertEquals(200, auditorLogs.getResponse().getStatus());
        assertEquals(2, json(auditorLogs).path("total").asInt());
        boolean logCrossTenantAudited = auditService.findAll().stream()
                .anyMatch(record -> AuditService.CATEGORY_CROSS_TENANT_ACCESS.equals(record.category())
                        && traceId.equals(record.traceId())
                        && "平台审计角色跨租户查询结构化日志".equals(record.summary())
                        && otherTenant.equals(record.tenantId())
                        && "auditor-2".equals(record.userId()));
        assertTrue(logCrossTenantAudited, "平台审计角色跨租户查询日志应写入 CROSS_TENANT_ACCESS 审计");

        // 参数校验
        MvcResult zeroLimit = getCall(OBSERVABILITY_BASE + "/logs", tenant, "limit", "0");
        assertEquals(400, zeroLimit.getResponse().getStatus());
        assertError(zeroLimit, 40001, "VALIDATION_ERROR");

        MvcResult hugeLimit = getCall(OBSERVABILITY_BASE + "/logs", tenant, "limit", "5000");
        assertEquals(400, hugeLimit.getResponse().getStatus());
        assertError(hugeLimit, 40001, "VALIDATION_ERROR");

        MvcResult zeroTraceLimit = getCall(OBSERVABILITY_BASE + "/traces", tenant, "limit", "0");
        assertEquals(400, zeroTraceLimit.getResponse().getStatus());
        assertError(zeroTraceLimit, 40001, "VALIDATION_ERROR");

        MvcResult hugeSpanLimit = getCall(OBSERVABILITY_BASE + "/traces", tenant, "spanLimit", "999");
        assertEquals(400, hugeSpanLimit.getResponse().getStatus());
        assertError(hugeSpanLimit, 40001, "VALIDATION_ERROR");
    }

    // ------------------------------------------------------------------ 8.2 指标、审计与告警

    @Test
    void metricsSnapshotAndTimeseriesExposeDimensionsAndBuckets() throws Exception {
        String tenant = uniqueTenant("metrics");
        String otherTenant = uniqueTenant("metrics-other");

        metricsService.recordModelCall(tenant, "report-gen", "report-text", 100L, 10L, 20L, true, false, false);
        metricsService.recordModelCall(tenant, "report-gen", "report-text", 200L, 30L, 10L, false, true, false);
        metricsService.recordModelCall(tenant, "report-gen", "report-text", 300L, 5L, 25L, false, true, true);
        metricsService.recordModelCall(tenant, "report-gen", "report-draft", 400L, 1L, 4L, false, false, false);
        metricsService.recordModelCall(tenant, "report-gen", "report-draft", 500L, 2L, 3L, false, false, false);
        metricsService.recordToolDecision(tenant, "report-gen", "console_l3_wipe_tool", "2:registration", false);
        metricsService.recordToolDecision(tenant, "report-gen", "console_sink_write_tool", null, true);
        metricsService.recordQueue(tenant, 12L, 100L);
        metricsService.recordQueue(tenant, 4L, 200L);
        metricsService.recordHeartbeat(tenant, true, true);
        metricsService.recordQuotaUtilization(tenant, 0.95d);
        metricsService.recordSseConnection(tenant, 2);

        Instant now = Instant.now();
        Instant from = now.minusSeconds(120);
        Instant to = now.plusSeconds(5);

        MvcResult snapshotResult = getCall(OBSERVABILITY_BASE + "/metrics/snapshot", tenant,
                "from", from.toString(), "to", to.toString());
        assertEquals(200, snapshotResult.getResponse().getStatus());
        JsonNode snapshot = json(snapshotResult);
        assertEquals(tenant, snapshot.path("tenantId").asText());
        assertEquals(from.toEpochMilli(), snapshot.path("fromMillis").asLong());
        assertEquals(to.toEpochMilli(), snapshot.path("toMillis").asLong());
        assertEquals(5, snapshot.path("modelCalls").asLong());
        assertEquals(1, snapshot.path("modelErrors").asLong());
        assertEquals(0.2d, snapshot.path("modelErrorRate").asDouble(), 1e-6);
        assertEquals(300.0d, snapshot.path("avgLatencyMs").asDouble(), 1e-6);
        assertEquals(110, snapshot.path("totalTokens").asLong());
        assertEquals(2, snapshot.path("cacheHits").asLong());
        assertEquals(0.4d, snapshot.path("cacheHitRate").asDouble(), 1e-6);
        assertEquals(1, snapshot.path("degradedCalls").asLong());
        assertEquals(2, snapshot.path("toolDecisions").asLong());
        assertEquals(1, snapshot.path("toolRejections").asLong());
        assertEquals(0.5d, snapshot.path("toolRejectionRate").asDouble(), 1e-6);
        assertEquals(1, snapshot.path("shortCircuitByRing").path("2:registration").asLong());
        assertEquals(12, snapshot.path("maxQueueLength").asLong());
        assertEquals(150.0d, snapshot.path("avgQueueWaitMs").asDouble(), 1e-6);
        assertEquals(1, snapshot.path("heartbeatLosts").asLong());
        assertEquals(1, snapshot.path("forceEnds").asLong());
        assertEquals(2, snapshot.path("sseConnections").asInt());
        assertEquals(0.95d, snapshot.path("maxQuotaUtilization").asDouble(), 1e-6);

        JsonNode agentStats = snapshot.path("byAgent").path("report-gen");
        assertEquals(5, agentStats.path("calls").asLong());
        assertEquals(1, agentStats.path("errors").asLong());
        assertEquals(110, agentStats.path("tokens").asLong());
        assertEquals(300.0d, agentStats.path("avgLatencyMs").asDouble(), 1e-6);
        JsonNode textStats = snapshot.path("byModel").path("report-text");
        assertEquals(3, textStats.path("calls").asLong());
        assertEquals(1, textStats.path("errors").asLong());
        assertEquals(100, textStats.path("tokens").asLong());
        assertEquals(200.0d, textStats.path("avgLatencyMs").asDouble(), 1e-6);
        JsonNode draftStats = snapshot.path("byModel").path("report-draft");
        assertEquals(2, draftStats.path("calls").asLong());
        assertEquals(0, draftStats.path("errors").asLong());
        assertEquals(10, draftStats.path("tokens").asLong());
        assertEquals(450.0d, draftStats.path("avgLatencyMs").asDouble(), 1e-6);

        MvcResult otherSnapshot = getCall(OBSERVABILITY_BASE + "/metrics/snapshot", otherTenant);
        assertEquals(200, otherSnapshot.getResponse().getStatus());
        assertEquals(0, json(otherSnapshot).path("modelCalls").asLong());

        // 时间序列：90 秒窗口按 30 秒分 3 桶
        long toMs = now.toEpochMilli();
        long fromMs = toMs - 90_000L;
        MvcResult seriesResult = getCall(OBSERVABILITY_BASE + "/metrics/timeseries", tenant,
                "from", Instant.ofEpochMilli(fromMs).toString(),
                "to", Instant.ofEpochMilli(toMs).toString(),
                "bucketMs", "30000");
        assertEquals(200, seriesResult.getResponse().getStatus());
        JsonNode series = json(seriesResult);
        assertEquals(tenant, series.path("tenantId").asText());
        assertEquals(fromMs, series.path("fromMillis").asLong());
        assertEquals(toMs, series.path("toMillis").asLong());
        assertEquals(30_000L, series.path("bucketMs").asLong());
        assertEquals(3, series.path("bucketCount").asInt());
        JsonNode buckets = series.path("buckets");
        assertEquals(3, buckets.size());
        long totalCalls = 0;
        long totalTokens = 0;
        long totalRejections = 0;
        for (int i = 0; i < buckets.size(); i++) {
            JsonNode bucket = buckets.get(i);
            long expectedStart = fromMs + i * 30_000L;
            assertEquals(expectedStart, bucket.path("bucketStartMillis").asLong());
            long expectedEnd = i == buckets.size() - 1 ? toMs : expectedStart + 29_999L;
            assertEquals(expectedEnd, bucket.path("bucketEndMillis").asLong());
            totalCalls += bucket.path("modelCalls").asLong();
            totalTokens += bucket.path("totalTokens").asLong();
            totalRejections += bucket.path("toolRejections").asLong();
        }
        assertEquals(5, totalCalls, "各桶模型调用之和应等于总调用数");
        assertEquals(110, totalTokens, "各桶 Token 之和应等于总 Token");
        assertEquals(1, totalRejections, "各桶工具拒绝之和应等于总拒绝数");
        assertEquals(0, buckets.get(0).path("modelCalls").asLong());
        JsonNode lastBucket = buckets.get(2);
        assertEquals(5, lastBucket.path("modelCalls").asLong());
        assertEquals(1, lastBucket.path("modelErrors").asLong());
        assertEquals(300.0d, lastBucket.path("avgLatency").asDouble(), 1e-6);
        assertEquals(110, lastBucket.path("totalTokens").asLong());
        assertEquals(2, lastBucket.path("cacheHits").asLong());
        assertEquals(2, lastBucket.path("toolDecisions").asLong());
        assertEquals(1, lastBucket.path("toolRejections").asLong());
        assertEquals(1, lastBucket.path("shortCircuit").path("2:registration").asLong());
        assertEquals(12, lastBucket.path("maxQueue").asLong());
        assertEquals(150.0d, lastBucket.path("avgWait").asDouble(), 1e-6);
        assertEquals(1, lastBucket.path("lostHeartbeats").asLong());
        assertEquals(1, lastBucket.path("forceEnds").asLong());
        assertEquals(0.95d, lastBucket.path("maxQuotaUtilization").asDouble(), 1e-6);

        // 缺省时间序列：最近 15 分钟、30 秒桶、30 个桶
        MvcResult defaultSeries = getCall(OBSERVABILITY_BASE + "/metrics/timeseries", tenant);
        assertEquals(200, defaultSeries.getResponse().getStatus());
        JsonNode defaults = json(defaultSeries);
        assertEquals(30_000L, defaults.path("bucketMs").asLong());
        assertEquals(30, defaults.path("bucketCount").asInt());
        assertEquals(30, defaults.path("buckets").size());
        assertEquals(900_000L, defaults.path("toMillis").asLong() - defaults.path("fromMillis").asLong());
        assertEquals(defaults.path("toMillis").asLong(),
                defaults.path("buckets").get(29).path("bucketEndMillis").asLong());

        // 桶数超限与参数校验
        MvcResult tooManyBuckets = getCall(OBSERVABILITY_BASE + "/metrics/timeseries", tenant,
                "from", Instant.ofEpochMilli(fromMs).toString(),
                "to", Instant.ofEpochMilli(toMs).toString(), "bucketMs", "1000");
        assertEquals(400, tooManyBuckets.getResponse().getStatus());
        assertError(tooManyBuckets, 40001, "VALIDATION_ERROR");

        MvcResult zeroBucket = getCall(OBSERVABILITY_BASE + "/metrics/timeseries", tenant,
                "from", Instant.ofEpochMilli(fromMs).toString(),
                "to", Instant.ofEpochMilli(toMs).toString(), "bucketMs", "0");
        assertEquals(400, zeroBucket.getResponse().getStatus());
        assertError(zeroBucket, 40001, "VALIDATION_ERROR");

        MvcResult reversedSnapshot = getCall(OBSERVABILITY_BASE + "/metrics/snapshot", tenant,
                "from", to.toString(), "to", from.toString());
        assertEquals(400, reversedSnapshot.getResponse().getStatus());
        assertError(reversedSnapshot, 40001, "VALIDATION_ERROR");

        MvcResult badTime = getCall(OBSERVABILITY_BASE + "/metrics/snapshot", tenant, "from", "not-a-time");
        assertEquals(400, badTime.getResponse().getStatus());
        assertError(badTime, 40001, "VALIDATION_ERROR");
    }

    @Test
    void auditQueryFiltersByTenantAndAuditorCrossTenantWritesAudit() throws Exception {
        String tenant = uniqueTenant("audit");
        String otherTenant = uniqueTenant("audit-other");
        String traceA = "trace-audit-a-" + uniqueSuffix();
        String traceB = "trace-audit-b-" + uniqueSuffix();
        String traceC = "trace-audit-c-" + uniqueSuffix();
        String execA = "exec-audit-a-" + uniqueSuffix();
        String execB = "exec-audit-b-" + uniqueSuffix();
        String execC = "exec-audit-c-" + uniqueSuffix();
        Instant base = Instant.now().minusSeconds(60);
        AuditRecord recA = auditService.append(new AuditRecord(null, execA, tenant, "audit-user", "report-gen",
                traceA, AuditService.CATEGORY_TOOL_DECISION, null, null, "工具判定 A",
                Map.of("toolId", "console_l3_wipe_tool"), List.of(), null, null, null, base));
        AuditRecord recB = auditService.append(new AuditRecord(null, execB, tenant, "audit-user", "report-gen",
                traceB, AuditService.CATEGORY_MODEL_CALL, "report-gen", "report-text", "模型调用 B",
                Map.of("latencyMs", 120), List.of("ev-1"), null, null, null, base.plusSeconds(10)));
        AuditRecord recC = auditService.append(new AuditRecord(null, execC, otherTenant, "audit-user", "report-gen",
                traceC, AuditService.CATEGORY_TOOL_DECISION, null, null, "其他租户工具判定",
                Map.of("toolId", "console_l3_wipe_tool"), List.of(), null, null, null, base.plusSeconds(20)));
        assertNotNull(recC.id());

        MvcResult byTrace = getCall(OBSERVABILITY_BASE + "/audit", tenant, "traceId", traceA);
        assertEquals(200, byTrace.getResponse().getStatus());
        JsonNode byTraceBody = json(byTrace);
        assertEquals(1, byTraceBody.path("total").asInt());
        assertEquals(1, byTraceBody.path("items").size());
        JsonNode itemA = byTraceBody.path("items").get(0);
        assertEquals(recA.id(), itemA.path("auditId").asText());
        assertEquals(execA, itemA.path("executionId").asText());
        assertEquals(tenant, itemA.path("tenantId").asText());
        assertEquals(traceA, itemA.path("traceId").asText());
        assertEquals(AuditService.CATEGORY_TOOL_DECISION, itemA.path("category").asText());
        assertEquals("工具判定 A", itemA.path("summary").asText());
        assertEquals("console_l3_wipe_tool", itemA.path("detail").path("toolId").asText());
        assertEquals(base.toEpochMilli(), itemA.path("timestampMillis").asLong());

        MvcResult byExecution = getCall(OBSERVABILITY_BASE + "/audit", tenant, "executionId", execB);
        assertEquals(200, byExecution.getResponse().getStatus());
        JsonNode byExecutionBody = json(byExecution);
        assertEquals(1, byExecutionBody.path("total").asInt());
        JsonNode itemB = byExecutionBody.path("items").get(0);
        assertEquals(recB.id(), itemB.path("auditId").asText());
        assertEquals("report-text", itemB.path("actualModel").asText());
        assertEquals("ev-1", itemB.path("evidenceIds").get(0).asText());

        // 类别过滤仅返回本租户记录
        MvcResult byCategory = getCall(OBSERVABILITY_BASE + "/audit", tenant,
                "category", AuditService.CATEGORY_TOOL_DECISION);
        assertEquals(200, byCategory.getResponse().getStatus());
        JsonNode byCategoryBody = json(byCategory);
        assertEquals(1, byCategoryBody.path("total").asInt());
        assertEquals(recA.id(), byCategoryBody.path("items").get(0).path("auditId").asText());

        MvcResult emptyFilter = getCall(OBSERVABILITY_BASE + "/audit", tenant,
                "category", AuditService.CATEGORY_TOOL_DECISION, "traceId", traceB);
        assertEquals(200, emptyFilter.getResponse().getStatus());
        assertEquals(0, json(emptyFilter).path("total").asInt());

        // limit 截断保留最新
        MvcResult limited = getCall(OBSERVABILITY_BASE + "/audit", tenant, "limit", "1");
        assertEquals(200, limited.getResponse().getStatus());
        JsonNode limitedBody = json(limited);
        assertEquals(2, limitedBody.path("total").asInt());
        assertEquals(1, limitedBody.path("items").size());
        assertEquals(recB.id(), limitedBody.path("items").get(0).path("auditId").asText());

        // 其他租户普通角色不可见
        MvcResult otherNormal = getCall(OBSERVABILITY_BASE + "/audit", otherTenant, "traceId", traceA);
        assertEquals(200, otherNormal.getResponse().getStatus());
        assertEquals(0, json(otherNormal).path("total").asInt());

        // 平台审计角色跨租户可读并留痕
        MvcResult auditor = getCallAs(OBSERVABILITY_BASE + "/audit", otherTenant, "auditor-audit-1",
                "PLATFORM_AUDITOR", "traceId", traceA);
        assertEquals(200, auditor.getResponse().getStatus());
        JsonNode auditorBody = json(auditor);
        assertEquals(1, auditorBody.path("total").asInt());
        assertEquals(recA.id(), auditorBody.path("items").get(0).path("auditId").asText());
        boolean crossTenantAudited = auditService.findAll().stream()
                .anyMatch(record -> AuditService.CATEGORY_CROSS_TENANT_ACCESS.equals(record.category())
                        && otherTenant.equals(record.tenantId())
                        && "auditor-audit-1".equals(record.userId())
                        && "observability.audit.query".equals(record.detail().get("action"))
                        && traceA.equals(record.detail().get("traceId"))
                        && "auditor-audit-1".equals(record.detail().get("auditor"))
                        && record.detail().get("accessedTenants") instanceof List<?> accessed
                        && accessed.contains(tenant));
        assertTrue(crossTenantAudited, "平台审计角色跨租户查询审计应写入 CROSS_TENANT_ACCESS 审计");

        // 参数校验
        MvcResult zeroLimit = getCall(OBSERVABILITY_BASE + "/audit", tenant, "limit", "0");
        assertEquals(400, zeroLimit.getResponse().getStatus());
        assertError(zeroLimit, 40001, "VALIDATION_ERROR");
        MvcResult hugeLimit = getCall(OBSERVABILITY_BASE + "/audit", tenant, "limit", "5000");
        assertEquals(400, hugeLimit.getResponse().getStatus());
        assertError(hugeLimit, 40001, "VALIDATION_ERROR");
    }

    @Test
    void alertsRuleEvaluationAndNotificationsLifecycle() throws Exception {
        String tenant = uniqueTenant("alerts");
        String otherTenant = uniqueTenant("alerts-other");

        MvcResult initial = getCall(OBSERVABILITY_BASE + "/alerts", tenant);
        assertEquals(200, initial.getResponse().getStatus());
        JsonNode initialBody = json(initial);
        assertEquals(5, initialBody.path("rules").size(), "应返回 5 条默认告警规则");
        JsonNode modelErrorRule = findByField(initialBody.path("rules"), "name", "model-error-rate");
        assertNotNull(modelErrorRule);
        assertEquals("MODEL_ERROR_RATE", modelErrorRule.path("metric").asText());
        assertEquals(0.2d, modelErrorRule.path("threshold").asDouble(), 1e-6);
        assertEquals(3, modelErrorRule.path("breachSamples").asInt());
        assertEquals(2, modelErrorRule.path("healthySamples").asInt());
        assertEquals("CRITICAL", modelErrorRule.path("severity").asText());
        assertEquals("RECORDING", modelErrorRule.path("channel").asText());
        JsonNode heartbeatRule = findByField(initialBody.path("rules"), "name", "heartbeat-lost");
        assertNotNull(heartbeatRule);
        assertEquals("HEARTBEAT_LOSS", heartbeatRule.path("metric").asText());
        assertEquals(0.0d, heartbeatRule.path("threshold").asDouble(), 1e-6);
        assertEquals(1, heartbeatRule.path("breachSamples").asInt());
        assertEquals(1, heartbeatRule.path("healthySamples").asInt());
        assertEquals("WARNING", heartbeatRule.path("severity").asText());
        assertEquals("RECORDING", heartbeatRule.path("channel").asText());
        assertEquals(0, initialBody.path("active").size());
        assertEquals(0, initialBody.path("history").size());

        // 模型错误率 1.0 超过阈值 0.2，连续 3 次评估后触发
        metricsService.recordModelCall(tenant, "report-gen", "report-text", 100L, 10L, 5L, true, false, false);
        for (int i = 0; i < 2; i++) {
            MvcResult pendingEval = postCall(OBSERVABILITY_BASE + "/alerts/evaluate", tenant);
            assertEquals(200, pendingEval.getResponse().getStatus());
            JsonNode pendingBody = json(pendingEval);
            assertEquals(tenant, pendingBody.path("tenantId").asText());
            assertEquals(0, pendingBody.path("changed").size());
            assertEquals(0, pendingBody.path("active").size());
        }

        MvcResult firingEval = postCall(OBSERVABILITY_BASE + "/alerts/evaluate", tenant);
        assertEquals(200, firingEval.getResponse().getStatus());
        JsonNode firingBody = json(firingEval);
        assertTrue(firingBody.path("evaluatedAtMillis").asLong() > 0L);
        assertEquals(1, firingBody.path("changed").size());
        assertEquals(1, firingBody.path("active").size());
        JsonNode firing = firingBody.path("changed").get(0);
        String alertId = firing.path("alertId").asText();
        assertFalse(alertId.isBlank());
        assertEquals("model-error-rate", firing.path("ruleName").asText());
        assertEquals("MODEL_ERROR_RATE", firing.path("metric").asText());
        assertEquals(tenant, firing.path("tenantId").asText());
        assertEquals("tenant:" + tenant + "/model-gateway", firing.path("resource").asText());
        assertTrue(firing.path("message").asText().contains("模型调用错误率升高"));
        assertEquals(0.2d, firing.path("threshold").asDouble(), 1e-6);
        assertEquals(1.0d, firing.path("observedValue").asDouble(), 1e-6);
        assertTrue(firing.path("triggeredAtMillis").asLong() > 0L);
        assertTrue(firing.path("resolvedAtMillis").isMissingNode(), "触发中的告警不应包含 resolvedAtMillis");
        assertEquals("FIRING", firing.path("status").asText());
        assertEquals(1, firing.path("notifications").size());
        JsonNode notification = firing.path("notifications").get(0);
        assertEquals("platform-ops", notification.path("receiver").asText());
        assertTrue(notification.path("message").asText().contains("告警触发"));
        assertTrue(notification.path("message").asText().contains("model-error-rate"));
        assertTrue(notification.path("sentAtMillis").asLong() > 0L);
        assertEquals(alertId, firingBody.path("active").get(0).path("alertId").asText());

        MvcResult listAfterFiring = getCall(OBSERVABILITY_BASE + "/alerts", tenant);
        assertEquals(200, listAfterFiring.getResponse().getStatus());
        JsonNode listFiringBody = json(listAfterFiring);
        assertEquals(1, listFiringBody.path("active").size());
        assertEquals(alertId, listFiringBody.path("active").get(0).path("alertId").asText());
        assertEquals("FIRING", listFiringBody.path("active").get(0).path("status").asText());
        assertEquals(1, listFiringBody.path("active").get(0).path("notifications").size());
        assertEquals(1, listFiringBody.path("history").size());
        assertEquals(alertId, listFiringBody.path("history").get(0).path("alertId").asText());

        // 再记录 4 次健康调用：1 错误 / 5 调用 = 0.2 不高于阈值，连续 2 次评估后恢复
        for (int i = 0; i < 4; i++) {
            metricsService.recordModelCall(tenant, "report-gen", "report-text", 100L, 10L, 5L, false, false, false);
        }
        MvcResult firstHealthyEval = postCall(OBSERVABILITY_BASE + "/alerts/evaluate", tenant);
        assertEquals(200, firstHealthyEval.getResponse().getStatus());
        JsonNode firstHealthyBody = json(firstHealthyEval);
        assertEquals(0, firstHealthyBody.path("changed").size(), "健康样本数未达阈值时不应恢复");
        assertEquals(1, firstHealthyBody.path("active").size());

        MvcResult resolvedEval = postCall(OBSERVABILITY_BASE + "/alerts/evaluate", tenant);
        assertEquals(200, resolvedEval.getResponse().getStatus());
        JsonNode resolvedBody = json(resolvedEval);
        assertEquals(1, resolvedBody.path("changed").size());
        assertEquals(0, resolvedBody.path("active").size());
        JsonNode resolved = resolvedBody.path("changed").get(0);
        assertEquals(alertId, resolved.path("alertId").asText());
        assertEquals("RESOLVED", resolved.path("status").asText());
        assertTrue(resolved.path("resolvedAtMillis").isNumber());
        assertTrue(resolved.path("resolvedAtMillis").asLong() > 0L);
        assertEquals(2, resolved.path("notifications").size());
        assertTrue(resolved.path("notifications").get(1).path("message").asText().contains("告警恢复"));
        assertEquals("platform-ops", resolved.path("notifications").get(1).path("receiver").asText());

        MvcResult listAfterResolved = getCall(OBSERVABILITY_BASE + "/alerts", tenant);
        assertEquals(200, listAfterResolved.getResponse().getStatus());
        JsonNode historyBody = json(listAfterResolved);
        assertEquals(0, historyBody.path("active").size());
        assertEquals(1, historyBody.path("history").size());
        assertEquals("RESOLVED", historyBody.path("history").get(0).path("status").asText());
        assertEquals(2, historyBody.path("history").get(0).path("notifications").size());

        // 其他租户不可见告警记录
        MvcResult otherAlerts = getCall(OBSERVABILITY_BASE + "/alerts", otherTenant);
        assertEquals(200, otherAlerts.getResponse().getStatus());
        JsonNode otherAlertsBody = json(otherAlerts);
        assertEquals(5, otherAlertsBody.path("rules").size());
        assertEquals(0, otherAlertsBody.path("active").size());
        assertEquals(0, otherAlertsBody.path("history").size());

        // 参数校验
        MvcResult reversed = postCall(OBSERVABILITY_BASE + "/alerts/evaluate", tenant,
                "from", Instant.now().toString(), "to", Instant.now().minusSeconds(60).toString());
        assertEquals(400, reversed.getResponse().getStatus());
        assertError(reversed, 40001, "VALIDATION_ERROR");
    }

    // ------------------------------------------------------------------ F-03 运行时上报

    @Test
    void runtimeFlowsReportQueueHeartbeatQuotaAndSseMetrics() throws Exception {
        String tenant = uniqueTenant("metrics-flow");
        String otherTenant = uniqueTenant("metrics-flow-other");
        agentCatalog.enableForTenant(tenant, AgentCatalog.REPORT_GEN);

        // 1. 队列指标：会话命令入队即由 SessionScheduler 上报队列长度
        MvcResult create = postJson("/api/console/sessions", tenant, "trace-metrics-flow",
                Map.of("agentId", AgentCatalog.REPORT_GEN));
        assertEquals(200, create.getResponse().getStatus());
        String sessionId = json(create).path("sessionId").asText();
        MvcResult submit = postJson("/api/console/sessions/" + sessionId + "/commands", tenant, "trace-metrics-flow",
                Map.of("input", "生成季度经营报告"));
        assertEquals(200, submit.getResponse().getStatus());
        assertTrue(sessionScheduler.awaitIdle(sessionId, Duration.ofSeconds(20)), "会话命令应执行完成");

        // 2. 心跳丢失：调度器强制结束超时执行并上报 heartbeat lost + forceEnd
        MvcResult loss = postJson("/api/console/sessions/" + sessionId + "/simulate-heartbeat-loss",
                tenant, "trace-metrics-flow", null);
        assertEquals(200, loss.getResponse().getStatus());
        assertEquals(RecoveryEvent.TYPE_HEARTBEAT_LOST_FORCE_END,
                json(loss).path("recoveryEvent").path("type").asText());

        MvcResult snapshotAfterLoss = getCall(OBSERVABILITY_BASE + "/metrics/snapshot", tenant);
        assertEquals(200, snapshotAfterLoss.getResponse().getStatus());
        JsonNode afterLoss = json(snapshotAfterLoss);
        assertTrue(afterLoss.path("maxQueueLength").asLong() >= 1, "会话命令入队应上报队列长度: " + afterLoss);
        assertEquals(1, afterLoss.path("heartbeatLosts").asLong(), "心跳丢失应上报 heartbeatLosts");
        assertEquals(1, afterLoss.path("forceEnds").asLong(), "心跳丢失强制结束应上报 forceEnd");

        // 心跳丢失真实指标驱动 heartbeat-lost 告警触发
        MvcResult evaluate = postCall(OBSERVABILITY_BASE + "/alerts/evaluate", tenant);
        assertEquals(200, evaluate.getResponse().getStatus());
        JsonNode evalBody = json(evaluate);
        assertNotNull(findByField(evalBody.path("active"), "ruleName", "heartbeat-lost"),
                "心跳丢失应触发 heartbeat-lost 告警: " + evalBody);

        // 3. 手动强制结束：只上报 forceEnd，不计心跳丢失
        String runningId = synthesizeRunningExecution(sessionId, tenant, "控制台强制结束回归");
        MvcResult forceEnd = postJson("/api/console/sessions/" + sessionId + "/force-end", tenant,
                "trace-metrics-flow", Map.of("executionId", runningId, "reason", "回归测试强制结束"));
        assertEquals(200, forceEnd.getResponse().getStatus());
        JsonNode afterForceEnd = json(getCall(OBSERVABILITY_BASE + "/metrics/snapshot", tenant));
        assertEquals(1, afterForceEnd.path("heartbeatLosts").asLong(), "手动强制结束不应计入心跳丢失");
        assertEquals(2, afterForceEnd.path("forceEnds").asLong(), "手动强制结束应上报 forceEnd");

        // 4. 配额利用率：控制台 LLM 对话经网关配额扣减后上报
        MvcResult keyResult = postJson("/api/console/llm/keys", tenant, "trace-metrics-flow",
                Map.of("allowedLogicalModels", List.of("report-gen")));
        assertEquals(200, keyResult.getResponse().getStatus());
        String keyId = json(keyResult).path("keyId").asText();
        MvcResult chat = postJson("/api/console/llm/chat", tenant, "trace-metrics-flow", Map.of(
                "keyId", keyId,
                "logicalModel", "report-gen",
                "messages", List.of(Map.of("role", "user", "content", "请生成季度经营报告"))));
        assertEquals(200, chat.getResponse().getStatus());
        JsonNode afterChat = json(getCall(OBSERVABILITY_BASE + "/metrics/snapshot", tenant));
        double quotaUtilization = afterChat.path("maxQuotaUtilization").asDouble();
        assertTrue(quotaUtilization > 0.0d && quotaUtilization <= 1.0d,
                "LLM 调用后应上报配额利用率: " + afterChat);

        // 5. SSE 连接指标：实时订阅建立后计数 +1，终态事件结束后归零
        String streamExecutionId = "exec-sse-metrics-" + uniqueSuffix();
        MvcResult streamResult = mockMvc.perform(MockMvcRequestBuilders.get("/api/protocol/sse/" + streamExecutionId)
                .header(TraceFilter.HEADER_TENANT_ID, tenant)).andReturn();
        assertTrue(streamResult.getRequest().isAsyncStarted(), "实时 SSE 订阅应保持异步连接");
        JsonNode duringStream = json(getCall(OBSERVABILITY_BASE + "/metrics/snapshot", tenant));
        assertEquals(1, duringStream.path("sseConnections").asInt(), "SSE 订阅建立后连接计数应为 1");
        JsonNode otherSnapshot = json(getCall(OBSERVABILITY_BASE + "/metrics/snapshot", otherTenant));
        assertEquals(0, otherSnapshot.path("sseConnections").asInt(), "SSE 连接计数按租户隔离");
        MvcResult tenantConnections = getCall("/api/console/protocol/sse/connections", tenant);
        assertEquals(200, tenantConnections.getResponse().getStatus());
        assertEquals(1, json(tenantConnections).path("tenantConnections").asInt(), "协议连接统计应同步为 1");

        executionEventStream.publish(AgentEvent.builder()
                .executionId(streamExecutionId)
                .tenantId(tenant)
                .agentId(AgentCatalog.REPORT_GEN)
                .traceId("trace-sse-metrics")
                .type(AgentEventType.EXECUTION_FINISHED)
                .payload("status", "COMPLETED")
                .build());
        streamResult.getAsyncResult(5000L);
        MvcResult dispatched = mockMvc.perform(asyncDispatch(streamResult)).andReturn();
        assertEquals(200, dispatched.getResponse().getStatus());
        JsonNode afterStream = json(getCall(OBSERVABILITY_BASE + "/metrics/snapshot", tenant));
        assertEquals(0, afterStream.path("sseConnections").asInt(), "SSE 连接结束后计数应归零");
        executionEventStream.clear(streamExecutionId);
    }

    // ------------------------------------------------------------------ F-02 结构化日志运行时写入

    @Test
    void runtimeAgentExecutionWritesStructuredLogsQueryableByTrace() throws Exception {
        String tenant = uniqueTenant("logs-flow");
        String otherTenant = uniqueTenant("logs-flow-other");
        agentCatalog.enableForTenant(tenant, AgentCatalog.REPORT_GEN);
        String traceId = "trace-logs-flow-" + uniqueSuffix();
        String executionId = "exec-logs-flow-" + uniqueSuffix();

        // 真实执行 report-gen：Agent Loop 各阶段自动写入结构化日志
        MvcResult submit = postJson("/api/console/agents/executions", tenant, traceId, Map.of(
                "agentId", AgentCatalog.REPORT_GEN,
                "input", "多轮自主执行：生成季度经营报告",
                "executionId", executionId,
                "maxIterations", 6,
                "tokenBudget", 4096,
                "timeoutMs", 15000));
        assertEquals(200, submit.getResponse().getStatus());
        assertEquals("COMPLETED", json(submit).path("status").asText());

        // 按 traceId 查询：返回该执行产生的多条组件结构化日志
        MvcResult byTrace = getCall(OBSERVABILITY_BASE + "/logs", tenant, "traceId", traceId);
        assertEquals(200, byTrace.getResponse().getStatus());
        JsonNode byTraceBody = json(byTrace);
        assertTrue(byTraceBody.path("total").asInt() >= 5, "应返回该执行各阶段结构化日志: " + byTraceBody);
        Set<String> eventTypes = new HashSet<>();
        for (JsonNode item : byTraceBody.path("items")) {
            assertEquals(traceId, item.path("traceId").asText());
            assertEquals(tenant, item.path("tenantId").asText());
            assertEquals("agent-loop", item.path("component").asText());
            JsonNode fields = item.path("fields");
            eventTypes.add(fields.path("eventType").asText());
            assertEquals(executionId, fields.path("executionId").asText());
            assertEquals(AgentCatalog.REPORT_GEN, fields.path("agentId").asText());
            for (String sensitiveKey : List.of("input", "arguments", "content", "conclusion",
                    "evidence", "metadata")) {
                assertFalse(fields.has(sensitiveKey), "结构化日志不应包含敏感负载字段: " + sensitiveKey);
            }
            assertFalse(item.path("message").asText().contains("多轮自主执行"),
                    "日志消息不应包含原始输入内容");
        }
        assertTrue(eventTypes.containsAll(List.of("EXECUTION_STARTED", "PLANNING", "MODEL_REQUEST",
                "TOOL_CALL", "TOOL_RESULT", "CONCLUSION", "EXECUTION_FINISHED")), "事件阶段应完整: " + eventTypes);

        // 组件与级别过滤：成功执行的全部阶段日志均为 INFO 级别
        MvcResult filtered = getCall(OBSERVABILITY_BASE + "/logs", tenant,
                "traceId", traceId, "component", "agent-loop", "level", "INFO");
        assertEquals(200, filtered.getResponse().getStatus());
        assertEquals(byTraceBody.path("total").asInt(), json(filtered).path("total").asInt(),
                "成功执行的全部阶段日志均应为 INFO 级别");

        // trace 详情 logs 字段非空且与按 trace 查询一致
        MvcResult detail = getCall(OBSERVABILITY_BASE + "/traces/" + traceId, tenant);
        assertEquals(200, detail.getResponse().getStatus());
        JsonNode detailLogs = json(detail).path("logs");
        assertEquals(byTraceBody.path("total").asInt(), detailLogs.size(), "trace 详情日志应与按 trace 查询一致");
        assertEquals("agent-loop", detailLogs.get(0).path("component").asText());
        assertEquals(executionId, detailLogs.get(0).path("fields").path("executionId").asText());

        // 租户隔离：其他租户列表不可见，普通角色跨租户按 traceId 查询 403，平台审计角色可读并留痕
        JsonNode otherLogs = json(getCall(OBSERVABILITY_BASE + "/logs", otherTenant));
        assertEquals(0, otherLogs.path("total").asInt());
        MvcResult forbidden = getCall(OBSERVABILITY_BASE + "/logs", otherTenant, "traceId", traceId);
        assertEquals(403, forbidden.getResponse().getStatus());
        assertError(forbidden, 40301, "FORBIDDEN");
        MvcResult auditor = getCallAs(OBSERVABILITY_BASE + "/logs", otherTenant, "auditor-logs-flow",
                "PLATFORM_AUDITOR", "traceId", traceId);
        assertEquals(200, auditor.getResponse().getStatus());
        assertEquals(byTraceBody.path("total").asInt(), json(auditor).path("total").asInt());
    }

    // ------------------------------------------------------------------ 辅助方法

    private String synthesizeRunningExecution(String sessionId, String tenant, String input) {
        String executionId = "cmd-run-" + uniqueSuffix();
        SessionCommand command = new SessionCommand(executionId, sessionId, tenant, "console-user",
                AgentCatalog.REPORT_GEN, input, "trace-run-" + uniqueSuffix(), Instant.now(), 1);
        sessionRegistry.activate(command);
        sessionRegistry.prepareExecution(command);
        sessionRegistry.transitionExecution(executionId, ExecutionStatus.RUNNING);
        return executionId;
    }

    private MvcResult postJson(String path, String tenantId, String traceId, Object body) throws Exception {
        MockHttpServletRequestBuilder builder = MockMvcRequestBuilders.post(path)
                .header(TraceFilter.HEADER_TENANT_ID, tenantId)
                .header(TraceFilter.HEADER_USER_ID, "console-user")
                .contentType(MediaType.APPLICATION_JSON);
        if (traceId != null) {
            builder.header(TraceFilter.HEADER_TRACE_ID, traceId);
        }
        if (body != null) {
            builder.content(objectMapper.writeValueAsString(body));
        }
        return mockMvc.perform(builder).andReturn();
    }

    private MvcResult getCall(String path, String tenantId, String... params) throws Exception {
        return getCallAs(path, tenantId, "console-user", null, params);
    }

    private MvcResult getCallAs(String path, String tenantId, String userId, String role,
                                String... params) throws Exception {
        MockHttpServletRequestBuilder builder = MockMvcRequestBuilders.get(path)
                .header(TraceFilter.HEADER_TENANT_ID, tenantId)
                .header(TraceFilter.HEADER_USER_ID, userId == null ? "console-user" : userId);
        if (role != null) {
            builder.header("X-Role", role);
        }
        for (int i = 0; i + 1 < params.length; i += 2) {
            builder.param(params[i], params[i + 1]);
        }
        return mockMvc.perform(builder).andReturn();
    }

    private MvcResult postCall(String path, String tenantId, String... params) throws Exception {
        MockHttpServletRequestBuilder builder = MockMvcRequestBuilders.post(path)
                .header(TraceFilter.HEADER_TENANT_ID, tenantId)
                .header(TraceFilter.HEADER_USER_ID, "console-user");
        for (int i = 0; i + 1 < params.length; i += 2) {
            builder.param(params[i], params[i + 1]);
        }
        return mockMvc.perform(builder).andReturn();
    }

    private String raw(MvcResult result) throws Exception {
        return result.getResponse().getContentAsString(StandardCharsets.UTF_8);
    }

    private JsonNode json(MvcResult result) throws Exception {
        return objectMapper.readTree(raw(result));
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

    private static String uniqueTenant(String prefix) {
        return prefix + "-" + uniqueSuffix();
    }

    private static String uniqueSuffix() {
        return UUID.randomUUID().toString().substring(0, 8);
    }
}
