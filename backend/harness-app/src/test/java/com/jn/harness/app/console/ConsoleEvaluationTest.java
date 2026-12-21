package com.jn.harness.app.console;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.jn.harness.agent.catalog.AgentCatalog;
import com.jn.harness.app.web.TraceFilter;
import com.jn.harness.evaluation.model.EvalTask;
import com.jn.harness.evaluation.model.EvaluationLayer;
import com.jn.harness.evaluation.model.EvaluationMetricNames;
import com.jn.harness.evaluation.service.EvaluationTaskService;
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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 质量评测控制台集成测试：覆盖手动 RAG/Agent 任务报告字段、基线查询、重跑与趋势点排序、
 * 概览统计、回归映射注册与变更触发门禁，以及未知/跨租户资源 404 与参数校验错误。
 */
@SpringBootTest(properties = {
        "harness.storage.queue-dir=${java.io.tmpdir}/jn-harness-console-eval-${random.uuid}/queues"
})
@AutoConfigureMockMvc
@ActiveProfiles("local")
class ConsoleEvaluationTest {

    private static final String EVALUATION_BASE = "/api/console/evaluation";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private AgentCatalog agentCatalog;

    @Autowired
    private EvaluationTaskService evaluationTaskService;

    // ------------------------------------------------------------------ 7.1 手动 Agent 任务、基线、重跑与趋势

    @Test
    void manualAgentTaskReportBaselineRerunAndTrends() throws Exception {
        String tenant = uniqueTenant("eval-agent");
        String otherTenant = uniqueTenant("eval-other");
        agentCatalog.enableForTenant(tenant, AgentCatalog.REPORT_GEN);

        Map<String, Object> datasetBody = new LinkedHashMap<>();
        datasetBody.put("name", "控制台 Agent 评测集");
        datasetBody.put("description", "手动评测、基线与趋势验证");
        datasetBody.put("layer", "AGENT");
        datasetBody.put("targetAgentId", AgentCatalog.REPORT_GEN);
        datasetBody.put("cases", List.of(Map.of(
                "caseId", "agent-case-1",
                "input", "生成季度经营报告",
                "expectedKeywords", List.of("确定性模型桩"),
                "expectedTools", List.of())));
        datasetBody.put("note", "v1");
        MvcResult datasetResult = postJson(EVALUATION_BASE + "/datasets", tenant, null, datasetBody);
        assertEquals(200, datasetResult.getResponse().getStatus());
        JsonNode dataset = json(datasetResult);
        String datasetId = dataset.path("datasetId").asText();
        assertFalse(datasetId.isBlank(), "创建数据集应返回 datasetId");
        assertEquals(tenant, dataset.path("tenantId").asText());
        assertEquals("AGENT", dataset.path("layer").asText());
        assertEquals("ENABLED", dataset.path("status").asText());
        assertEquals(1, dataset.path("latestVersion").asInt());
        assertEquals(1, dataset.path("caseCount").asInt());
        assertEquals("agent-case-1", dataset.path("cases").get(0).path("caseId").asText());
        assertTrue(dataset.path("cases").get(0).path("enabled").asBoolean());
        assertEquals("确定性模型桩",
                dataset.path("cases").get(0).path("expectedKeywords").get(0).asText());

        MvcResult listResult = getCall(EVALUATION_BASE + "/datasets", tenant);
        assertEquals(200, listResult.getResponse().getStatus());
        JsonNode datasetList = json(listResult);
        assertEquals(1, datasetList.path("total").asInt());
        assertNotNull(findByField(datasetList.path("items"), "datasetId", datasetId));

        MvcResult otherList = getCall(EVALUATION_BASE + "/datasets", otherTenant);
        assertEquals(200, otherList.getResponse().getStatus());
        assertEquals(0, json(otherList).path("total").asInt());
        assertNull(findByField(json(otherList).path("items"), "datasetId", datasetId),
                "其他租户数据集列表不应包含该数据集");

        // 手动创建 Agent 评测任务：提交异步队列并在 5 秒内等待完成
        MvcResult createTaskResult = postJson(EVALUATION_BASE + "/tasks", tenant, null,
                Map.of("layer", "AGENT", "datasetId", datasetId, "agentId", AgentCatalog.REPORT_GEN));
        assertEquals(200, createTaskResult.getResponse().getStatus());
        JsonNode task = json(createTaskResult);
        String taskId = task.path("taskId").asText();
        assertFalse(taskId.isBlank(), "创建任务应返回 taskId");
        assertEquals(tenant, task.path("tenantId").asText());
        assertEquals("AGENT", task.path("layer").asText());
        assertEquals(datasetId, task.path("datasetId").asText());
        assertEquals(1, task.path("datasetVersion").asInt());
        assertEquals(AgentCatalog.REPORT_GEN, task.path("agentId").asText());
        assertEquals("MANUAL", task.path("trigger").asText());
        assertEquals("COMPLETED", task.path("status").asText());
        assertEquals(1.0d, task.path("metrics").path(EvaluationMetricNames.AGENT_TASK_COMPLETION_RATE).asDouble(), 1e-9);
        assertEquals(1.0d, task.path("metrics").path(EvaluationMetricNames.CONCLUSION_QUALITY).asDouble(), 1e-9);
        assertEquals(1.0d, task.path("metrics").path(EvaluationMetricNames.CASE_PASS_RATE).asDouble(), 1e-9);
        String firstReportId = task.path("reportId").asText();
        assertFalse(firstReportId.isBlank());
        assertTrue(task.path("startedAtMillis").isNumber());
        assertTrue(task.path("finishedAtMillis").isNumber());
        assertTrue(task.path("durationMillis").isNumber());
        assertTrue(task.path("changeId").isMissingNode(), "手动任务不应关联变更");

        MvcResult detailResult = getCall(EVALUATION_BASE + "/tasks/" + taskId, tenant);
        assertEquals(200, detailResult.getResponse().getStatus());
        JsonNode detail = json(detailResult);
        assertEquals(taskId, detail.path("taskId").asText());
        assertEquals("COMPLETED", detail.path("status").asText());
        assertEquals(firstReportId, detail.path("reportId").asText());

        MvcResult filteredTasks = getCall(EVALUATION_BASE + "/tasks", tenant,
                "layer", "AGENT", "datasetId", datasetId, "agentId", AgentCatalog.REPORT_GEN);
        assertEquals(200, filteredTasks.getResponse().getStatus());
        JsonNode tasks = json(filteredTasks);
        assertEquals(1, tasks.path("total").asInt());
        assertNotNull(findByField(tasks.path("items"), "taskId", taskId));

        MvcResult otherLayerTasks = getCall(EVALUATION_BASE + "/tasks", tenant,
                "layer", "RAG", "datasetId", datasetId);
        assertEquals(200, otherLayerTasks.getResponse().getStatus());
        assertEquals(0, json(otherLayerTasks).path("total").asInt());

        // 报告字段：门禁通过、更新基线、未回退、指标与逐用例结果完整
        MvcResult reportResult = getCall(EVALUATION_BASE + "/tasks/" + taskId + "/report", tenant);
        assertEquals(200, reportResult.getResponse().getStatus());
        JsonNode report = json(reportResult);
        assertEquals(firstReportId, report.path("reportId").asText());
        assertEquals(taskId, report.path("taskId").asText());
        assertEquals("AGENT", report.path("layer").asText());
        assertEquals(datasetId, report.path("datasetId").asText());
        assertEquals(1, report.path("datasetVersion").asInt());
        assertEquals(AgentCatalog.REPORT_GEN, report.path("agentId").asText());
        assertTrue(report.path("passed").asBoolean());
        assertFalse(report.path("blocksRelease").asBoolean());
        assertTrue(report.path("baselineUpdated").asBoolean());
        assertFalse(report.path("regressed").asBoolean());
        assertFalse(report.path("conclusion").asText().isBlank());
        assertTrue(report.path("generatedAtMillis").isNumber());
        assertEquals(1.0d, report.path("metrics").path(EvaluationMetricNames.AGENT_TASK_COMPLETION_RATE).asDouble(), 1e-9);
        assertEquals(1.0d, report.path("metrics").path(EvaluationMetricNames.CONCLUSION_QUALITY).asDouble(), 1e-9);
        assertTrue(report.path("baselineTaskId").isMissingNode(), "首次达标任务无历史基线");
        assertTrue(report.path("baselineMetrics").isObject());
        assertEquals(0, report.path("baselineMetrics").size());
        assertTrue(report.path("metricDeltas").isObject());
        assertEquals(0, report.path("metricDeltas").size());
        JsonNode caseResults = report.path("caseResults");
        assertTrue(caseResults.isArray());
        assertEquals(1, caseResults.size());
        JsonNode caseResult = caseResults.get(0);
        assertEquals("agent-case-1", caseResult.path("caseId").asText());
        assertTrue(caseResult.path("passed").asBoolean());
        assertTrue(caseResult.path("actual").path("succeeded").asBoolean());
        assertTrue(caseResult.path("actual").path("conclusion").asText().contains("确定性模型桩"));
        assertEquals("eval-" + taskId + "-agent-case-1", caseResult.path("executionId").asText());
        assertEquals("trace-" + taskId, caseResult.path("traceId").asText());
        assertTrue(caseResult.path("toolsInvoked").isArray());
        assertFalse(caseResult.path("decisionBasis").asText().isBlank());
        assertTrue(caseResult.path("failureReason").isMissingNode());
        assertEquals(1.0d, caseResult.path("metrics").path("case_conclusion_quality").asDouble(), 1e-9);

        // 基线查询：按评测层 + 数据集 + Agent 命中最新达标快照
        MvcResult baselineResult = getCall(EVALUATION_BASE + "/baselines", tenant,
                "layer", "AGENT", "datasetId", datasetId, "agentId", AgentCatalog.REPORT_GEN);
        assertEquals(200, baselineResult.getResponse().getStatus());
        JsonNode baseline = json(baselineResult);
        assertFalse(baseline.path("baselineId").asText().isBlank());
        assertEquals(tenant, baseline.path("tenantId").asText());
        assertEquals("AGENT", baseline.path("layer").asText());
        assertEquals(datasetId, baseline.path("datasetId").asText());
        assertEquals(AgentCatalog.REPORT_GEN, baseline.path("agentId").asText());
        assertEquals(1, baseline.path("datasetVersion").asInt());
        assertEquals(taskId, baseline.path("taskId").asText());
        assertTrue(baseline.path("createdAtMillis").isNumber());
        assertEquals(1.0d, baseline.path("metrics").path(EvaluationMetricNames.CONCLUSION_QUALITY).asDouble(), 1e-9);

        // 重跑：沿用原数据集版本生成新任务，报告相对基线对比
        MvcResult rerunResult = postJson(EVALUATION_BASE + "/tasks/" + taskId + "/rerun", tenant, null, null);
        assertEquals(200, rerunResult.getResponse().getStatus());
        JsonNode rerunTask = json(rerunResult);
        String rerunTaskId = rerunTask.path("taskId").asText();
        assertFalse(rerunTaskId.isBlank());
        assertFalse(taskId.equals(rerunTaskId), "重跑应生成新任务");
        assertEquals("RERUN", rerunTask.path("trigger").asText());
        assertEquals("COMPLETED", rerunTask.path("status").asText());
        assertEquals(datasetId, rerunTask.path("datasetId").asText());
        assertEquals(1, rerunTask.path("datasetVersion").asInt());
        assertEquals(AgentCatalog.REPORT_GEN, rerunTask.path("agentId").asText());

        MvcResult rerunReportResult = getCall(EVALUATION_BASE + "/tasks/" + rerunTaskId + "/report", tenant);
        assertEquals(200, rerunReportResult.getResponse().getStatus());
        JsonNode rerunReport = json(rerunReportResult);
        assertTrue(rerunReport.path("passed").asBoolean());
        assertFalse(rerunReport.path("regressed").asBoolean());
        assertEquals(taskId, rerunReport.path("baselineTaskId").asText());
        assertEquals(1.0d, rerunReport.path("baselineMetrics")
                .path(EvaluationMetricNames.CONCLUSION_QUALITY).asDouble(), 1e-9);
        assertEquals(0.0d, rerunReport.path("metricDeltas")
                .path(EvaluationMetricNames.CONCLUSION_QUALITY).asDouble(), 1e-9);

        MvcResult baselineAfterRerun = getCall(EVALUATION_BASE + "/baselines", tenant,
                "layer", "AGENT", "datasetId", datasetId, "agentId", AgentCatalog.REPORT_GEN);
        assertEquals(200, baselineAfterRerun.getResponse().getStatus());
        assertEquals(rerunTaskId, json(baselineAfterRerun).path("taskId").asText(),
                "重跑达标后基线应更新为最新任务");

        // 历史趋势：任务按时间升序，各指标趋势点按时间排序且覆盖两次任务
        MvcResult trendsResult = getCall(EVALUATION_BASE + "/history/trends", tenant,
                "layer", "AGENT", "agentId", AgentCatalog.REPORT_GEN, "datasetId", datasetId);
        assertEquals(200, trendsResult.getResponse().getStatus());
        JsonNode trendsBody = json(trendsResult);
        JsonNode trendTasks = trendsBody.path("tasks");
        assertEquals(2, trendTasks.size());
        long previousTaskCreatedAt = -1L;
        for (JsonNode item : trendTasks) {
            long createdAt = item.path("createdAtMillis").asLong();
            assertTrue(createdAt >= previousTaskCreatedAt, "任务列表应按创建时间升序");
            previousTaskCreatedAt = createdAt;
        }
        JsonNode trends = trendsBody.path("trends");
        for (String metric : List.of(EvaluationMetricNames.CASE_PASS_RATE,
                EvaluationMetricNames.AGENT_TASK_COMPLETION_RATE,
                EvaluationMetricNames.TOOL_CALL_ACCURACY,
                EvaluationMetricNames.CONCLUSION_QUALITY)) {
            JsonNode points = trends.path(metric);
            assertTrue(points.isArray(), "趋势应包含指标: " + metric);
            assertEquals(2, points.size(), "趋势点应覆盖两次完成任务: " + metric);
            long previousTimestamp = -1L;
            for (JsonNode point : points) {
                long timestamp = point.path("timestampMillis").asLong();
                assertTrue(timestamp > 0L);
                assertTrue(timestamp >= previousTimestamp, "趋势点应按时间升序: " + metric);
                previousTimestamp = timestamp;
                assertFalse(point.path("taskId").asText().isBlank());
                assertEquals(1.0d, point.path("value").asDouble(), 1e-9);
            }
        }
    }

    // ------------------------------------------------------------------ 7.1 手动 RAG 任务门禁失败与概览统计

    @Test
    void manualRagTaskReportGateBlocksReleaseAndOverviewCounts() throws Exception {
        String tenant = uniqueTenant("eval-rag");

        MvcResult datasetResult = postJson(EVALUATION_BASE + "/datasets", tenant, null,
                Map.of("name", "控制台 RAG 评测集",
                        "description", "无对应证据时门禁阻断发布",
                        "layer", "RAG",
                        "cases", List.of(Map.of(
                                "caseId", "rag-case-1",
                                "input", "差旅报销标准",
                                "expectedEvidenceIds", List.of("vec:missing-evidence"),
                                "expectedKeywords", List.of("差旅"))),
                        "note", "v1"));
        assertEquals(200, datasetResult.getResponse().getStatus());
        JsonNode dataset = json(datasetResult);
        String datasetId = dataset.path("datasetId").asText();
        assertEquals("RAG", dataset.path("layer").asText());
        assertTrue(dataset.path("targetAgentId").isMissingNode());

        MvcResult createTaskResult = postJson(EVALUATION_BASE + "/tasks", tenant, null,
                Map.of("layer", "RAG", "datasetId", datasetId));
        assertEquals(200, createTaskResult.getResponse().getStatus());
        JsonNode task = json(createTaskResult);
        String taskId = task.path("taskId").asText();
        assertEquals("RAG", task.path("layer").asText());
        assertEquals("MANUAL", task.path("trigger").asText());
        assertEquals("COMPLETED", task.path("status").asText());
        assertTrue(task.path("agentId").isMissingNode(), "RAG 任务不应携带 Agent 标识");
        assertEquals(0.0d, task.path("metrics").path(EvaluationMetricNames.RAG_RECALL_ACCURACY).asDouble(), 1e-9);
        String reportId = task.path("reportId").asText();
        assertFalse(reportId.isBlank());

        MvcResult reportResult = getCall(EVALUATION_BASE + "/tasks/" + taskId + "/report", tenant);
        assertEquals(200, reportResult.getResponse().getStatus());
        JsonNode report = json(reportResult);
        assertFalse(report.path("passed").asBoolean());
        assertTrue(report.path("blocksRelease").asBoolean());
        assertFalse(report.path("baselineUpdated").asBoolean());
        assertFalse(report.path("regressed").asBoolean());
        assertTrue(report.path("conclusion").asText().contains("阻断发布"));
        assertEquals(0.0d, report.path("metrics").path(EvaluationMetricNames.RAG_RECALL_ACCURACY).asDouble(), 1e-9);
        assertEquals(0.0d, report.path("metrics").path(EvaluationMetricNames.CONTEXT_RELEVANCE).asDouble(), 1e-9);
        assertEquals(0.0d, report.path("metrics").path(EvaluationMetricNames.CASE_PASS_RATE).asDouble(), 1e-9);
        assertEquals(1, report.path("caseResults").size());
        JsonNode caseResult = report.path("caseResults").get(0);
        assertFalse(caseResult.path("passed").asBoolean());
        assertTrue(caseResult.path("failureReason").asText().contains("未召回期望证据"));
        assertTrue(caseResult.path("failureReason").asText().contains("未命中期望关键词"));
        assertFalse(caseResult.path("decisionBasis").asText().isBlank());
        assertEquals("vec:missing-evidence",
                caseResult.path("expected").path("evidenceIds").get(0).asText());

        // 未达标不写基线：查询返回 404
        MvcResult baselineResult = getCall(EVALUATION_BASE + "/baselines", tenant,
                "layer", "RAG", "datasetId", datasetId);
        assertEquals(404, baselineResult.getResponse().getStatus());
        assertError(baselineResult, 40400, "NOT_FOUND");

        MvcResult tasksResult = getCall(EVALUATION_BASE + "/tasks", tenant, "layer", "RAG", "datasetId", datasetId);
        assertEquals(200, tasksResult.getResponse().getStatus());
        assertEquals(1, json(tasksResult).path("total").asInt());

        MvcResult overviewResult = getCall(EVALUATION_BASE + "/overview", tenant);
        assertEquals(200, overviewResult.getResponse().getStatus());
        JsonNode overview = json(overviewResult);
        assertEquals(tenant, overview.path("tenantId").asText());
        assertEquals(1, overview.path("datasetCount").asInt());
        assertEquals(1, overview.path("enabledDatasetCount").asInt());
        assertEquals(1, overview.path("taskCount").asInt());
        assertEquals(1, overview.path("tasksByLayer").path("RAG").asInt());
        assertEquals(0, overview.path("tasksByLayer").path("AGENT").asInt());
        assertEquals(1, overview.path("tasksByStatus").path("COMPLETED").asInt());
        assertEquals(0, overview.path("regressionMappingCount").asInt());
        JsonNode latestGate = overview.path("latestGate");
        assertEquals(reportId, latestGate.path("reportId").asText());
        assertEquals(taskId, latestGate.path("taskId").asText());
        assertEquals("RAG", latestGate.path("layer").asText());
        assertFalse(latestGate.path("passed").asBoolean());
        assertTrue(latestGate.path("blocksRelease").asBoolean());
        assertFalse(latestGate.path("baselineUpdated").asBoolean());
    }

    // ------------------------------------------------------------------ 7.1 未知资源 404、跨租户隔离与参数校验

    @Test
    void unknownOrCrossTenantResourcesAndValidationErrors() throws Exception {
        String tenant = uniqueTenant("eval-error");
        String otherTenant = uniqueTenant("eval-error-other");

        // 未知任务与报告统一 404
        for (String path : new String[]{"/tasks/missing-" + uniqueSuffix(),
                "/tasks/missing-" + uniqueSuffix() + "/report"}) {
            MvcResult missing = getCall(EVALUATION_BASE + path, tenant);
            assertEquals(404, missing.getResponse().getStatus(), "未知资源应返回 404: " + path);
            assertError(missing, 40400, "NOT_FOUND");
        }
        MvcResult missingRerun = postJson(EVALUATION_BASE + "/tasks/missing-" + uniqueSuffix() + "/rerun",
                tenant, null, null);
        assertEquals(404, missingRerun.getResponse().getStatus());
        assertError(missingRerun, 40400, "NOT_FOUND");

        // 参数校验：缺少请求体/字段、非法枚举、域内用例校验
        MvcResult emptyTaskBody = postJson(EVALUATION_BASE + "/tasks", tenant, null, Map.of());
        assertEquals(400, emptyTaskBody.getResponse().getStatus());
        assertError(emptyTaskBody, 40001, "VALIDATION_ERROR");

        MvcResult badLayer = postJson(EVALUATION_BASE + "/tasks", tenant, null,
                Map.of("layer", "UNKNOWN", "datasetId", "any"));
        assertEquals(400, badLayer.getResponse().getStatus());
        assertError(badLayer, 40001, "VALIDATION_ERROR");

        MvcResult missingDatasetTask = postJson(EVALUATION_BASE + "/tasks", tenant, null,
                Map.of("layer", "RAG", "datasetId", "missing-ds-" + uniqueSuffix()));
        assertEquals(404, missingDatasetTask.getResponse().getStatus());
        assertError(missingDatasetTask, 40400, "NOT_FOUND");

        MvcResult badDatasetLayer = postJson(EVALUATION_BASE + "/datasets", tenant, null,
                Map.of("name", "非法层", "layer", "UNKNOWN",
                        "cases", List.of(Map.of("caseId", "c1", "input", "问题"))));
        assertEquals(400, badDatasetLayer.getResponse().getStatus());
        assertError(badDatasetLayer, 40001, "VALIDATION_ERROR");

        MvcResult emptyCases = postJson(EVALUATION_BASE + "/datasets", tenant, null,
                Map.of("name", "空用例", "layer", "RAG", "cases", List.of()));
        assertEquals(400, emptyCases.getResponse().getStatus());
        assertError(emptyCases, 40001, "VALIDATION_ERROR");

        MvcResult badTaskLayerFilter = getCall(EVALUATION_BASE + "/tasks", tenant, "layer", "BOGUS");
        assertEquals(400, badTaskLayerFilter.getResponse().getStatus());
        assertError(badTaskLayerFilter, 40001, "VALIDATION_ERROR");

        MvcResult baselineMissingLayer = getCall(EVALUATION_BASE + "/baselines", tenant);
        assertEquals(400, baselineMissingLayer.getResponse().getStatus());
        assertError(baselineMissingLayer, 40001, "VALIDATION_ERROR");

        MvcResult baselineMissingDataset = getCall(EVALUATION_BASE + "/baselines", tenant, "layer", "RAG");
        assertEquals(400, baselineMissingDataset.getResponse().getStatus());
        assertError(baselineMissingDataset, 40001, "VALIDATION_ERROR");

        MvcResult baselineMissing = getCall(EVALUATION_BASE + "/baselines", tenant,
                "layer", "RAG", "datasetId", "ds-" + uniqueSuffix());
        assertEquals(404, baselineMissing.getResponse().getStatus());
        assertError(baselineMissing, 40400, "NOT_FOUND");

        // 租户隔离：另一租户不可创建引用本租户数据集的任务，也不可读取/重跑本租户任务
        MvcResult datasetResult = postJson(EVALUATION_BASE + "/datasets", tenant, null,
                Map.of("name", "隔离校验集", "layer", "RAG",
                        "cases", List.of(Map.of(
                                "caseId", "rag-iso-case",
                                "input", "差旅报销标准",
                                "expectedEvidenceIds", List.of("vec:missing-evidence"),
                                "expectedKeywords", List.of("差旅")))));
        assertEquals(200, datasetResult.getResponse().getStatus());
        String datasetId = json(datasetResult).path("datasetId").asText();

        MvcResult crossCreate = postJson(EVALUATION_BASE + "/tasks", otherTenant, null,
                Map.of("layer", "RAG", "datasetId", datasetId));
        assertEquals(404, crossCreate.getResponse().getStatus(), "跨租户引用数据集应隐藏为 404");
        assertError(crossCreate, 40400, "NOT_FOUND");

        MvcResult createdTask = postJson(EVALUATION_BASE + "/tasks", tenant, null,
                Map.of("layer", "RAG", "datasetId", datasetId));
        assertEquals(200, createdTask.getResponse().getStatus());
        String taskId = json(createdTask).path("taskId").asText();

        MvcResult crossTask = getCall(EVALUATION_BASE + "/tasks/" + taskId, otherTenant);
        assertEquals(404, crossTask.getResponse().getStatus());
        assertError(crossTask, 40400, "NOT_FOUND");

        MvcResult crossReport = getCall(EVALUATION_BASE + "/tasks/" + taskId + "/report", otherTenant);
        assertEquals(404, crossReport.getResponse().getStatus());
        assertError(crossReport, 40400, "NOT_FOUND");

        MvcResult crossRerun = postJson(EVALUATION_BASE + "/tasks/" + taskId + "/rerun", otherTenant, null, null);
        assertEquals(404, crossRerun.getResponse().getStatus());
        assertError(crossRerun, 40400, "NOT_FOUND");

        MvcResult otherTasks = getCall(EVALUATION_BASE + "/tasks", otherTenant);
        assertEquals(200, otherTasks.getResponse().getStatus());
        assertNull(findByField(json(otherTasks).path("items"), "taskId", taskId),
                "其他租户任务列表不应包含该任务");

        MvcResult otherTrends = getCall(EVALUATION_BASE + "/history/trends", otherTenant,
                "datasetId", datasetId);
        assertEquals(200, otherTrends.getResponse().getStatus());
        assertEquals(0, json(otherTrends).path("tasks").size());

        MvcResult emptyOverview = getCall(EVALUATION_BASE + "/overview", otherTenant);
        assertEquals(200, emptyOverview.getResponse().getStatus());
        JsonNode otherOverview = json(emptyOverview);
        assertEquals(0, otherOverview.path("datasetCount").asInt());
        assertEquals(0, otherOverview.path("taskCount").asInt());
        assertTrue(otherOverview.path("latestGate").isMissingNode(), "无评测任务时不应返回最近门禁结果");

        // 未提交执行的等待中任务无报告，报告查询返回 404
        EvalTask pending = evaluationTaskService.createManualTask(tenant, EvaluationLayer.RAG, datasetId, null, null);
        MvcResult pendingDetail = getCall(EVALUATION_BASE + "/tasks/" + pending.taskId(), tenant);
        assertEquals(200, pendingDetail.getResponse().getStatus());
        JsonNode pendingBody = json(pendingDetail);
        assertEquals("PENDING", pendingBody.path("status").asText());
        assertTrue(pendingBody.path("startedAtMillis").isMissingNode());
        assertTrue(pendingBody.path("reportId").isMissingNode());

        MvcResult pendingReport = getCall(EVALUATION_BASE + "/tasks/" + pending.taskId() + "/report", tenant);
        assertEquals(404, pendingReport.getResponse().getStatus());
        assertError(pendingReport, 40400, "NOT_FOUND");
    }

    // ------------------------------------------------------------------ 7.2 回归映射注册、变更触发与门禁查询

    @Test
    void promptChangeRegressionCreatesTaskReportAndChangeGate() throws Exception {
        String tenant = uniqueTenant("eval-reg");
        String otherTenant = uniqueTenant("eval-reg-other");
        agentCatalog.enableForTenant(tenant, AgentCatalog.REPORT_GEN);

        // Agent 层可达标数据集
        Map<String, Object> agentDatasetBody = new LinkedHashMap<>();
        agentDatasetBody.put("name", "回归 Agent 评测集");
        agentDatasetBody.put("description", "提示词变更回归达标验证");
        agentDatasetBody.put("layer", "AGENT");
        agentDatasetBody.put("targetAgentId", AgentCatalog.REPORT_GEN);
        agentDatasetBody.put("cases", List.of(Map.of(
                "caseId", "reg-agent-case-1",
                "input", "生成季度经营报告",
                "expectedKeywords", List.of("确定性模型桩"),
                "expectedTools", List.of())));
        agentDatasetBody.put("note", "v1");
        MvcResult agentDatasetResult = postJson(EVALUATION_BASE + "/datasets", tenant, null, agentDatasetBody);
        assertEquals(200, agentDatasetResult.getResponse().getStatus());
        String agentDatasetId = json(agentDatasetResult).path("datasetId").asText();
        assertFalse(agentDatasetId.isBlank());

        // RAG 层必失败数据集，用于验证回归门禁阻断发布
        MvcResult ragDatasetResult = postJson(EVALUATION_BASE + "/datasets", tenant, null,
                Map.of("name", "回归 RAG 评测集",
                        "layer", "RAG",
                        "cases", List.of(Map.of(
                                "caseId", "reg-rag-case-1",
                                "input", "差旅报销标准",
                                "expectedEvidenceIds", List.of("vec:missing-evidence"),
                                "expectedKeywords", List.of("差旅"))),
                        "note", "v1"));
        assertEquals(200, ragDatasetResult.getResponse().getStatus());
        String ragDatasetId = json(ragDatasetResult).path("datasetId").asText();

        // 注册 PROMPT -> AGENT 回归映射
        MvcResult mappingResult = postJson(EVALUATION_BASE + "/regression/mappings", tenant, null,
                Map.of("changeType", "PROMPT", "layer", "AGENT",
                        "targetAgentId", AgentCatalog.REPORT_GEN,
                        "datasetId", agentDatasetId, "datasetVersion", 1));
        assertEquals(200, mappingResult.getResponse().getStatus());
        JsonNode mapping = json(mappingResult);
        String mappingId = mapping.path("mappingId").asText();
        assertFalse(mappingId.isBlank());
        assertEquals(tenant, mapping.path("tenantId").asText());
        assertEquals("PROMPT", mapping.path("changeType").asText());
        assertEquals("AGENT", mapping.path("layer").asText());
        assertEquals(AgentCatalog.REPORT_GEN, mapping.path("targetAgentId").asText());
        assertEquals(agentDatasetId, mapping.path("datasetId").asText());
        assertEquals(1, mapping.path("datasetVersion").asInt());
        assertTrue(mapping.path("enabled").asBoolean());

        // 注册 RAG_CONFIG -> RAG 回归映射（不指定版本）
        MvcResult ragMappingResult = postJson(EVALUATION_BASE + "/regression/mappings", tenant, null,
                Map.of("changeType", "RAG_CONFIG", "layer", "RAG", "datasetId", ragDatasetId));
        assertEquals(200, ragMappingResult.getResponse().getStatus());
        JsonNode ragMapping = json(ragMappingResult);
        assertTrue(ragMapping.path("targetAgentId").isMissingNode(), "RAG 映射不应携带目标 Agent");
        assertTrue(ragMapping.path("datasetVersion").isMissingNode(), "未指定版本时固定版本为空");

        MvcResult mappingsResult = getCall(EVALUATION_BASE + "/regression/mappings", tenant);
        assertEquals(200, mappingsResult.getResponse().getStatus());
        JsonNode mappings = json(mappingsResult);
        assertEquals(2, mappings.path("total").asInt());
        assertNotNull(findByField(mappings.path("items"), "mappingId", mappingId));

        MvcResult otherMappings = getCall(EVALUATION_BASE + "/regression/mappings", otherTenant);
        assertEquals(200, otherMappings.getResponse().getStatus());
        assertEquals(0, json(otherMappings).path("total").asInt());
        assertNull(findByField(json(otherMappings).path("items"), "mappingId", mappingId),
                "其他租户回归映射列表不应包含该映射");

        MvcResult overviewAfterMapping = getCall(EVALUATION_BASE + "/overview", tenant);
        assertEquals(200, overviewAfterMapping.getResponse().getStatus());
        assertEquals(2, json(overviewAfterMapping).path("regressionMappingCount").asInt());

        // 发布 PROMPT 变更：经事件总线触发回归，自动生成关联任务并执行完成
        String promptChangeId = "chg-" + uniqueSuffix();
        MvcResult triggerResult = postJson(EVALUATION_BASE + "/regression/trigger", tenant, null,
                Map.of("changeId", promptChangeId, "changeType", "PROMPT",
                        "agentId", AgentCatalog.REPORT_GEN, "summary", "提示词变更"));
        assertEquals(200, triggerResult.getResponse().getStatus());
        JsonNode trigger = json(triggerResult);
        assertEquals(promptChangeId, trigger.path("changeId").asText());
        assertEquals("PROMPT", trigger.path("changeType").asText());
        assertEquals(AgentCatalog.REPORT_GEN, trigger.path("agentId").asText());
        assertEquals("提示词变更", trigger.path("summary").asText());
        assertFalse(trigger.path("isReleaseBlocked").asBoolean());
        JsonNode promptTasks = trigger.path("tasks");
        assertEquals(1, promptTasks.size());
        JsonNode promptTask = promptTasks.get(0);
        String promptTaskId = promptTask.path("taskId").asText();
        assertEquals("AGENT", promptTask.path("layer").asText());
        assertEquals(agentDatasetId, promptTask.path("datasetId").asText());
        assertEquals(1, promptTask.path("datasetVersion").asInt());
        assertEquals(AgentCatalog.REPORT_GEN, promptTask.path("agentId").asText());
        assertEquals("CHANGE_REGRESSION", promptTask.path("trigger").asText());
        assertEquals(promptChangeId, promptTask.path("changeId").asText());
        assertEquals("COMPLETED", promptTask.path("status").asText());
        assertFalse(promptTask.path("reportId").asText().isBlank());
        JsonNode promptReports = trigger.path("reports");
        assertEquals(1, promptReports.size());
        JsonNode promptReport = promptReports.get(0);
        assertEquals(promptTaskId, promptReport.path("taskId").asText());
        assertEquals(promptChangeId, promptReport.path("changeId").asText());
        assertTrue(promptReport.path("passed").asBoolean());
        assertFalse(promptReport.path("blocksRelease").asBoolean());
        assertEquals(1.0d, promptReport.path("metrics")
                .path(EvaluationMetricNames.CONCLUSION_QUALITY).asDouble(), 1e-9);

        MvcResult changeResult = getCall(EVALUATION_BASE + "/changes/" + promptChangeId, tenant);
        assertEquals(200, changeResult.getResponse().getStatus());
        JsonNode change = json(changeResult);
        assertEquals(tenant, change.path("tenantId").asText());
        assertEquals(promptChangeId, change.path("changeId").asText());
        assertFalse(change.path("isReleaseBlocked").asBoolean());
        assertEquals(1, change.path("tasks").size());
        assertEquals(promptTaskId, change.path("tasks").get(0).path("taskId").asText());
        assertEquals(1, change.path("reports").size());
        assertTrue(change.path("reports").get(0).path("passed").asBoolean());

        // 发布 RAG_CONFIG 变更：映射命中必失败数据集，回归报告阻断发布
        String ragChangeId = "chg-rag-" + uniqueSuffix();
        MvcResult ragTriggerResult = postJson(EVALUATION_BASE + "/regression/trigger", tenant, null,
                Map.of("changeId", ragChangeId, "changeType", "RAG_CONFIG", "summary", "召回参数调整"));
        assertEquals(200, ragTriggerResult.getResponse().getStatus());
        JsonNode ragTrigger = json(ragTriggerResult);
        assertEquals(ragChangeId, ragTrigger.path("changeId").asText());
        assertEquals("RAG_CONFIG", ragTrigger.path("changeType").asText());
        assertTrue(ragTrigger.path("agentId").isMissingNode(), "RAG 回归触发不应返回 agentId");
        assertTrue(ragTrigger.path("isReleaseBlocked").asBoolean());
        assertEquals(1, ragTrigger.path("tasks").size());
        JsonNode ragTask = ragTrigger.path("tasks").get(0);
        assertEquals("RAG", ragTask.path("layer").asText());
        assertEquals(ragDatasetId, ragTask.path("datasetId").asText());
        assertTrue(ragTask.path("agentId").isMissingNode(), "RAG 回归任务不应携带 Agent 标识");
        assertEquals("CHANGE_REGRESSION", ragTask.path("trigger").asText());
        assertEquals(ragChangeId, ragTask.path("changeId").asText());
        assertEquals("COMPLETED", ragTask.path("status").asText());
        assertEquals(1, ragTrigger.path("reports").size());
        JsonNode ragReport = ragTrigger.path("reports").get(0);
        assertEquals(ragChangeId, ragReport.path("changeId").asText());
        assertFalse(ragReport.path("passed").asBoolean());
        assertTrue(ragReport.path("blocksRelease").asBoolean());

        MvcResult ragChangeResult = getCall(EVALUATION_BASE + "/changes/" + ragChangeId, tenant);
        assertEquals(200, ragChangeResult.getResponse().getStatus());
        JsonNode ragChange = json(ragChangeResult);
        assertTrue(ragChange.path("isReleaseBlocked").asBoolean());
        assertEquals(1, ragChange.path("tasks").size());
        assertEquals(1, ragChange.path("reports").size());
        assertTrue(ragChange.path("reports").get(0).path("blocksRelease").asBoolean());

        // 未触发过的变更：返回空结果且不阻断
        MvcResult unknownChange = getCall(EVALUATION_BASE + "/changes/chg-unknown-" + uniqueSuffix(), tenant);
        assertEquals(200, unknownChange.getResponse().getStatus());
        JsonNode unknownChangeBody = json(unknownChange);
        assertEquals(0, unknownChangeBody.path("tasks").size());
        assertEquals(0, unknownChangeBody.path("reports").size());
        assertFalse(unknownChangeBody.path("isReleaseBlocked").asBoolean());

        // 跨租户隔离：其他租户看不到该变更的任务、报告，也不被阻断
        MvcResult otherChange = getCall(EVALUATION_BASE + "/changes/" + promptChangeId, otherTenant);
        assertEquals(200, otherChange.getResponse().getStatus());
        JsonNode otherChangeBody = json(otherChange);
        assertEquals(0, otherChangeBody.path("tasks").size());
        assertEquals(0, otherChangeBody.path("reports").size());
        assertFalse(otherChangeBody.path("isReleaseBlocked").asBoolean());

        // 参数校验、映射不匹配与跨租户资源隐藏
        MvcResult emptyMappingBody = postJson(EVALUATION_BASE + "/regression/mappings", tenant, null, Map.of());
        assertEquals(400, emptyMappingBody.getResponse().getStatus());
        assertError(emptyMappingBody, 40001, "VALIDATION_ERROR");

        MvcResult badChangeType = postJson(EVALUATION_BASE + "/regression/mappings", tenant, null,
                Map.of("changeType", "BOGUS", "layer", "AGENT", "datasetId", agentDatasetId));
        assertEquals(400, badChangeType.getResponse().getStatus());
        assertError(badChangeType, 40001, "VALIDATION_ERROR");

        MvcResult layerMismatch = postJson(EVALUATION_BASE + "/regression/mappings", tenant, null,
                Map.of("changeType", "PROMPT", "layer", "RAG", "datasetId", agentDatasetId));
        assertEquals(400, layerMismatch.getResponse().getStatus());
        assertError(layerMismatch, 40001, "VALIDATION_ERROR");

        MvcResult ragMappingWithAgent = postJson(EVALUATION_BASE + "/regression/mappings", tenant, null,
                Map.of("changeType", "RAG_CONFIG", "layer", "RAG",
                        "targetAgentId", AgentCatalog.REPORT_GEN, "datasetId", ragDatasetId));
        assertEquals(400, ragMappingWithAgent.getResponse().getStatus());
        assertError(ragMappingWithAgent, 40001, "VALIDATION_ERROR");

        MvcResult crossTenantMapping = postJson(EVALUATION_BASE + "/regression/mappings", otherTenant, null,
                Map.of("changeType", "PROMPT", "layer", "AGENT", "datasetId", agentDatasetId));
        assertEquals(404, crossTenantMapping.getResponse().getStatus(), "跨租户引用数据集注册映射应隐藏为 404");
        assertError(crossTenantMapping, 40400, "NOT_FOUND");

        MvcResult emptyTriggerBody = postJson(EVALUATION_BASE + "/regression/trigger", tenant, null, Map.of());
        assertEquals(400, emptyTriggerBody.getResponse().getStatus());
        assertError(emptyTriggerBody, 40001, "VALIDATION_ERROR");

        MvcResult badTriggerChangeType = postJson(EVALUATION_BASE + "/regression/trigger", tenant, null,
                Map.of("changeType", "UNKNOWN"));
        assertEquals(400, badTriggerChangeType.getResponse().getStatus());
        assertError(badTriggerChangeType, 40001, "VALIDATION_ERROR");

        MvcResult promptTriggerWithoutAgent = postJson(EVALUATION_BASE + "/regression/trigger", tenant, null,
                Map.of("changeType", "PROMPT"));
        assertEquals(400, promptTriggerWithoutAgent.getResponse().getStatus());
        assertError(promptTriggerWithoutAgent, 40001, "VALIDATION_ERROR");
    }

    // ------------------------------------------------------------------ 辅助方法

    private MvcResult getCall(String path, String tenantId, String... params) throws Exception {
        MockHttpServletRequestBuilder builder = MockMvcRequestBuilders.get(path)
                .header(TraceFilter.HEADER_TENANT_ID, tenantId)
                .header(TraceFilter.HEADER_USER_ID, "console-user");
        for (int i = 0; i + 1 < params.length; i += 2) {
            builder.param(params[i], params[i + 1]);
        }
        return mockMvc.perform(builder).andReturn();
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
