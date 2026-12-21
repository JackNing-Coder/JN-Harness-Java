package com.jn.harness.evaluation;

import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.error.HarnessException;
import com.jn.harness.evaluation.dataset.EvaluationDatasetService;
import com.jn.harness.evaluation.evaluator.AgentEvaluator;
import com.jn.harness.evaluation.model.AgentExecutionResult;
import com.jn.harness.evaluation.model.CaseMetricResult;
import com.jn.harness.evaluation.model.EvalCase;
import com.jn.harness.evaluation.model.EvalDataset;
import com.jn.harness.evaluation.model.EvalTask;
import com.jn.harness.evaluation.model.EvalTrigger;
import com.jn.harness.evaluation.model.EvaluationLayer;
import com.jn.harness.evaluation.model.EvaluationMetricNames;
import com.jn.harness.evaluation.model.EvaluationReport;
import com.jn.harness.evaluation.model.GatePolicy;
import com.jn.harness.evaluation.port.AgentExecutionPort;
import com.jn.harness.evaluation.service.EvaluationTaskService;
import com.jn.harness.evaluation.support.MutableClock;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 10.3 Agent 层评测执行器与指标：端到端完成率、工具调用正确性、结论质量与失败用例标记。 */
class AgentEvaluatorTest {

    private static final AgentExecutionPort STUB_PORT = request -> switch (request.input()) {
        case "生成月度经营报告" -> AgentExecutionResult.success("已完成月度报告生成",
                request.executionId(), request.traceId(), List.of("report_generate"));
        case "生成风险简报" -> AgentExecutionResult.success("已输出风险简报",
                request.executionId(), request.traceId(), List.of("report_generate"));
        case "查询指标趋势" -> AgentExecutionResult.success("未满足期望输出",
                request.executionId(), request.traceId(), List.of());
        case "触发工具拒绝的任务" -> AgentExecutionResult.failure("TOOL_REJECTED", "触发策略拒绝",
                request.executionId(), request.traceId(), List.of());
        default -> AgentExecutionResult.failure("INTERNAL_ERROR", "未知用例",
                request.executionId(), request.traceId(), List.of());
    };

    @Test
    void outputsCompletionRateToolAccuracyConclusionQualityAndMarksFailedCases() {
        MutableClock clock = MutableClock.at(1_700_000_000_000L);
        EvaluationDatasetService datasets = new EvaluationDatasetService(clock);
        EvalDataset dataset = datasets.createDataset("tenant-a", "报告生成评测集", "端到端任务评测",
                EvaluationLayer.AGENT, "report-gen", List.of(
                        EvalCase.agent("report-a1", "生成月度经营报告", List.of("月度报告"), Set.of("report_generate")),
                        EvalCase.agent("report-a2", "生成风险简报", List.of("风险简报"), Set.of("report_generate")),
                        EvalCase.agent("report-a3", "查询指标趋势", List.of("趋势"), Set.of("metric_query")),
                        EvalCase.agent("report-a4", "触发工具拒绝的任务", List.of(), Set.of())), "v1");
        EvaluationTaskService tasks = new EvaluationTaskService(datasets, null, new AgentEvaluator(STUB_PORT),
                GatePolicy.defaults());
        EvalTask task = tasks.createManualTask("tenant-a", EvaluationLayer.AGENT, dataset.datasetId(), null, null);
        assertEquals("report-gen", task.agentId());
        assertEquals(1, task.datasetVersion());

        EvaluationReport report = tasks.runTask("tenant-a", task.taskId());
        assertEquals(0.75d, report.metrics().get(EvaluationMetricNames.AGENT_TASK_COMPLETION_RATE), 1e-9);
        assertEquals(0.75d, report.metrics().get(EvaluationMetricNames.TOOL_CALL_ACCURACY), 1e-9);
        assertEquals(0.5d, report.metrics().get(EvaluationMetricNames.CONCLUSION_QUALITY), 1e-9);
        assertEquals(0.5d, report.metrics().get(EvaluationMetricNames.CASE_PASS_RATE), 1e-9);
        assertEquals(4, report.caseResults().size());
        // 结论质量 0.5 低于默认门禁阈值 0.6
        assertFalse(report.passed());
        assertTrue(report.blocksRelease());
        assertFalse(report.baselineUpdated());
        assertEquals(List.of("report-a3", "report-a4"), report.failedCaseIds());
        assertTrue(report.conclusion().contains("阻断发布"));

        Map<String, CaseMetricResult> byId = report.caseResults().stream()
                .collect(Collectors.toMap(CaseMetricResult::caseId, Function.identity()));
        CaseMetricResult passedCase = byId.get("report-a1");
        assertTrue(passedCase.passed());
        assertNull(passedCase.failureReason());
        assertEquals("生成月度经营报告", passedCase.input());
        assertEquals("eval-" + task.taskId() + "-report-a1", passedCase.executionId());
        assertEquals("trace-" + task.taskId(), passedCase.traceId());
        assertEquals(List.of("report_generate"), passedCase.toolsInvoked());
        assertTrue(passedCase.actual().get("conclusion").toString().contains("月度报告"));
        assertTrue(passedCase.expected().get("keywords").equals(List.of("月度报告")));
        assertTrue(passedCase.expected().get("tools").equals(List.of("report_generate")));
        assertTrue(passedCase.decisionBasis().contains("执行状态=COMPLETED"));
        assertTrue(passedCase.decisionBasis().contains("结论质量 1.0000"));
        assertTrue(passedCase.decisionBasis().contains("工具调用正确性 1.0000"));
        assertEquals(1.0d, passedCase.metrics().get(EvaluationMetricNames.CASE_TASK_COMPLETED), 1e-9);
        assertEquals(1.0d, passedCase.metrics().get(EvaluationMetricNames.CASE_TOOL_CALL_ACCURACY), 1e-9);
        assertEquals(1.0d, passedCase.metrics().get(EvaluationMetricNames.CASE_CONCLUSION_QUALITY), 1e-9);

        CaseMetricResult incompleteCase = byId.get("report-a3");
        assertFalse(incompleteCase.passed());
        assertNotNull(incompleteCase.executionId());
        assertNotNull(incompleteCase.traceId());
        assertTrue(incompleteCase.toolsInvoked().isEmpty());
        assertNotNull(incompleteCase.failureReason());
        assertTrue(incompleteCase.failureReason().contains("缺失关键词: 趋势"));
        assertTrue(incompleteCase.failureReason().contains("未调用期望工具: metric_query"));
        assertTrue(incompleteCase.decisionBasis().contains("期望关键词 1 项，命中 0 项"));
        assertTrue(incompleteCase.decisionBasis().contains("期望工具 1 项，命中 0 项"));
        assertEquals(0.0d, incompleteCase.metrics().get(EvaluationMetricNames.CASE_CONCLUSION_QUALITY), 1e-9);
        assertEquals(0.0d, incompleteCase.metrics().get(EvaluationMetricNames.CASE_TOOL_CALL_ACCURACY), 1e-9);
        assertEquals(1.0d, incompleteCase.metrics().get(EvaluationMetricNames.CASE_TASK_COMPLETED), 1e-9);

        CaseMetricResult failedExecution = byId.get("report-a4");
        assertFalse(failedExecution.passed());
        assertEquals("触发工具拒绝的任务", failedExecution.input());
        assertNotNull(failedExecution.failureReason());
        assertTrue(failedExecution.failureReason().contains("执行未成功"));
        assertTrue(failedExecution.failureReason().contains("TOOL_REJECTED"));
        assertTrue(failedExecution.failureReason().contains("触发策略拒绝"));
        assertEquals("TOOL_REJECTED", failedExecution.actual().get("errorCode"));
        assertEquals("触发策略拒绝", failedExecution.actual().get("errorMessage"));
        assertEquals(Boolean.FALSE, failedExecution.actual().get("succeeded"));
        assertEquals(0.0d, failedExecution.metrics().get(EvaluationMetricNames.CASE_TASK_COMPLETED), 1e-9);
        assertTrue(failedExecution.decisionBasis().contains("执行状态=FAILED"));
    }

    @Test
    void validatesAgentRequirementLayerAndTenantIsolation() {
        MutableClock clock = MutableClock.at(1_700_000_000_000L);
        EvaluationDatasetService datasets = new EvaluationDatasetService(clock);
        EvalDataset noAgentDataset = datasets.createDataset("tenant-a", "无目标 Agent 数据集", "",
                EvaluationLayer.AGENT, null, List.of(
                        EvalCase.agent("a1", "任务", List.of("结论"), Set.of())), null);
        EvalDataset agentDataset = datasets.createDataset("tenant-a", "报告评测集", "",
                EvaluationLayer.AGENT, "report-gen", List.of(
                        EvalCase.agent("a1", "任务", List.of("结论"), Set.of())), null);
        EvalDataset ragDataset = datasets.createDataset("tenant-a", "政策评测集", "",
                EvaluationLayer.RAG, null, List.of(
                        EvalCase.rag("r1", "问题", Set.of("ev-1"), List.of())), null);
        EvaluationTaskService tasks = new EvaluationTaskService(datasets, null, new AgentEvaluator(STUB_PORT),
                GatePolicy.defaults());

        assertErrorCode(ErrorCode.VALIDATION_ERROR, () -> tasks.createManualTask("tenant-a",
                EvaluationLayer.AGENT, noAgentDataset.datasetId(), null, null));
        assertErrorCode(ErrorCode.VALIDATION_ERROR, () -> tasks.createManualTask("tenant-a",
                EvaluationLayer.RAG, agentDataset.datasetId(), null, null));
        assertErrorCode(ErrorCode.VALIDATION_ERROR, () -> tasks.createTask("tenant-a",
                EvaluationLayer.AGENT, agentDataset.datasetId(), 1, null, null, EvalTrigger.CHANGE_REGRESSION));
        assertErrorCode(ErrorCode.VALIDATION_ERROR, () -> tasks.createManualTask("tenant-a",
                EvaluationLayer.AGENT, ragDataset.datasetId(), null, "report-gen"));

        EvalTask task = tasks.createManualTask("tenant-a", EvaluationLayer.AGENT,
                agentDataset.datasetId(), 1, "report-gen");
        assertErrorCode(ErrorCode.NOT_FOUND, () -> tasks.findTask("tenant-a", "missing-task"));
        assertErrorCode(ErrorCode.FORBIDDEN, () -> tasks.findTask("tenant-b", task.taskId()));
        assertErrorCode(ErrorCode.VALIDATION_ERROR, () -> tasks.findTask(" ", task.taskId()));
        HarnessException ex = assertThrows(HarnessException.class,
                () -> tasks.reportForTask("tenant-a", task.taskId()));
        assertEquals(ErrorCode.NOT_FOUND, ex.errorCode());
    }

    private static void assertErrorCode(ErrorCode expected, Executable executable) {
        HarnessException ex = assertThrows(HarnessException.class, executable);
        assertEquals(expected, ex.errorCode());
    }
}
