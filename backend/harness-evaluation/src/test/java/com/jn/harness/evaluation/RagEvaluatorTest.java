package com.jn.harness.evaluation;

import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.error.HarnessException;
import com.jn.harness.evaluation.dataset.EvaluationDatasetService;
import com.jn.harness.evaluation.evaluator.RagEvaluator;
import com.jn.harness.evaluation.model.CaseMetricResult;
import com.jn.harness.evaluation.model.DatasetVersion;
import com.jn.harness.evaluation.model.EvalCase;
import com.jn.harness.evaluation.model.EvalDataset;
import com.jn.harness.evaluation.model.EvalTask;
import com.jn.harness.evaluation.model.EvalTaskStatus;
import com.jn.harness.evaluation.model.EvalTrigger;
import com.jn.harness.evaluation.model.EvaluationBaseline;
import com.jn.harness.evaluation.model.EvaluationLayer;
import com.jn.harness.evaluation.model.EvaluationMetricNames;
import com.jn.harness.evaluation.model.EvaluationReport;
import com.jn.harness.evaluation.model.GatePolicy;
import com.jn.harness.evaluation.model.RetrievedContext;
import com.jn.harness.evaluation.port.RagRetriever;
import com.jn.harness.evaluation.service.EvaluationTaskService;
import com.jn.harness.evaluation.support.MutableClock;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 10.2 RAG 层评测执行器与指标：召回准确率、上下文相关性、逐用例明细与相对基线下降定位。 */
class RagEvaluatorTest {

    private static final RagRetriever GOOD_RETRIEVER = (tenantId, query, topK) -> switch (query) {
        case "差旅报销标准是什么" -> List.of(
                new RetrievedContext("policy-hotel", "差旅制度", "差旅报销标准与住宿上限", 0.9),
                new RetrievedContext("policy-meal", "福利制度", "报销额度与餐补说明", 0.7));
        case "年假怎么申请" -> List.of(
                new RetrievedContext("policy-leave", "假期制度", "年假申请流程与审批", 0.6));
        default -> List.of(new RetrievedContext("policy-other", "其他制度", "无关内容", 0.2));
    };

    private static final RagRetriever DEGRADED_RETRIEVER = (tenantId, query, topK) -> switch (query) {
        case "差旅报销标准是什么" -> List.of(
                new RetrievedContext("policy-hotel", "差旅制度", "差旅报销标准与住宿上限", 0.9),
                new RetrievedContext("policy-meal", "福利制度", "报销额度与餐补说明", 0.7));
        default -> List.of(new RetrievedContext("policy-other", "其他制度", "无关内容", 0.2));
    };

    private static EvalDataset seedDataset(EvaluationDatasetService datasets) {
        return datasets.createDataset("tenant-a", "政策问答评测集", "政策与测评项召回评测",
                EvaluationLayer.RAG, null, List.of(
                        EvalCase.rag("policy-travel", "差旅报销标准是什么",
                                Set.of("policy-hotel", "policy-meal"), List.of("差旅", "报销")),
                        EvalCase.rag("policy-leave", "年假怎么申请",
                                Set.of("policy-leave"), List.of("年假"))), "v1");
    }

    @Test
    void outputsRecallMetricsAndPerCaseDecisionDetails() {
        MutableClock clock = MutableClock.at(1_700_000_000_000L);
        EvaluationDatasetService datasets = new EvaluationDatasetService(clock);
        EvalDataset dataset = seedDataset(datasets);
        EvaluationTaskService tasks = new EvaluationTaskService(datasets, new RagEvaluator(GOOD_RETRIEVER),
                null, GatePolicy.defaults());
        EvalTask task = tasks.createManualTask("tenant-a", EvaluationLayer.RAG, dataset.datasetId(), null, null);
        EvaluationReport report = tasks.runTask("tenant-a", task.taskId());

        assertEquals(1.0d, report.metrics().get(EvaluationMetricNames.RAG_RECALL_ACCURACY), 1e-9);
        assertEquals(((0.9 + 0.7) / 2.0d + 0.6) / 2.0d, report.metrics().get(EvaluationMetricNames.CONTEXT_RELEVANCE), 1e-9);
        assertEquals(1.0d, report.metrics().get(EvaluationMetricNames.CASE_PASS_RATE), 1e-9);
        assertEquals(2, report.caseResults().size());
        assertTrue(report.passed());
        assertFalse(report.blocksRelease());
        assertTrue(report.baselineUpdated());

        CaseMetricResult travel = report.caseResults().get(0);
        assertEquals("policy-travel", travel.caseId());
        assertEquals("差旅报销标准是什么", travel.input());
        assertTrue(travel.passed());
        assertNull(travel.failureReason());
        assertEquals(List.of("policy-hotel", "policy-meal"), travel.expected().get("evidenceIds"));
        assertEquals(List.of("policy-hotel", "policy-meal"), travel.actual().get("evidenceIds"));
        assertEquals(List.of("policy-hotel", "policy-meal"), travel.actual().get("matchedEvidenceIds"));
        assertEquals(2, ((List<?>) travel.actual().get("snippets")).size());
        assertTrue(travel.decisionBasis().contains("期望证据 2 项"));
        assertTrue(travel.decisionBasis().contains("召回命中 2 项"));
        assertTrue(travel.decisionBasis().contains("期望关键词 2 项"));
        assertEquals(1.0d, travel.metrics().get(EvaluationMetricNames.CASE_RECALL_ACCURACY), 1e-9);
        assertEquals(0.8d, travel.metrics().get(EvaluationMetricNames.CASE_CONTEXT_RELEVANCE), 1e-9);

        CaseMetricResult leave = report.caseResults().get(1);
        assertEquals("policy-leave", leave.caseId());
        assertTrue(leave.passed());
        assertEquals(0.6d, leave.metrics().get(EvaluationMetricNames.CASE_CONTEXT_RELEVANCE), 1e-9);
        assertTrue(leave.decisionBasis().contains("期望关键词 1 项"));
    }

    @Test
    void detectsMetricDropAgainstBaselineAndLocatesFailedCase() {
        MutableClock clock = MutableClock.at(1_700_000_000_000L);
        EvaluationDatasetService datasets = new EvaluationDatasetService(clock);
        EvalDataset dataset = seedDataset(datasets);
        EvaluationTaskService tasks = new EvaluationTaskService(datasets, new RagEvaluator(GOOD_RETRIEVER),
                null, GatePolicy.defaults());

        EvalTask baselineTask = tasks.createManualTask("tenant-a", EvaluationLayer.RAG, dataset.datasetId(), null, null);
        EvaluationReport baselineReport = tasks.runTask("tenant-a", baselineTask.taskId());
        assertTrue(baselineReport.passed());
        assertTrue(baselineReport.baselineUpdated());

        // 模拟切分策略/召回参数变更导致部分用例未命中
        clock.advance(1000L);
        tasks.registerEvaluator(new RagEvaluator(DEGRADED_RETRIEVER));
        EvalTask degradedTask = tasks.createTask("tenant-a", EvaluationLayer.RAG, dataset.datasetId(), null,
                null, "chg-retrieval-1", EvalTrigger.CHANGE_REGRESSION);
        EvaluationReport degraded = tasks.runTask("tenant-a", degradedTask.taskId());

        assertEquals(0.5d, degraded.metrics().get(EvaluationMetricNames.RAG_RECALL_ACCURACY), 1e-9);
        assertEquals(0.5d, degraded.metrics().get(EvaluationMetricNames.CONTEXT_RELEVANCE), 1e-9);
        assertEquals(0.5d, degraded.metrics().get(EvaluationMetricNames.CASE_PASS_RATE), 1e-9);
        assertFalse(degraded.passed());
        assertTrue(degraded.blocksRelease());
        assertFalse(degraded.baselineUpdated());
        assertEquals(baselineTask.taskId(), degraded.baselineTaskId());
        assertEquals(baselineReport.metrics(), degraded.baselineMetrics());
        assertEquals(-0.5d, degraded.metricDeltas().get(EvaluationMetricNames.RAG_RECALL_ACCURACY), 1e-9);
        assertEquals(-0.5d, degraded.metricDeltas().get(EvaluationMetricNames.CASE_PASS_RATE), 1e-9);
        assertTrue(degraded.regressed());
        assertEquals(List.of("policy-leave"), degraded.failedCaseIds());
        assertTrue(degraded.conclusion().contains("阻断发布"));
        assertTrue(degraded.conclusion().contains("相对基线下降指标"));
        assertTrue(degraded.conclusion().contains("policy-leave"));

        CaseMetricResult failed = degraded.failedCases().get(0);
        assertEquals("policy-leave", failed.caseId());
        assertFalse(failed.passed());
        assertNotNull(failed.failureReason());
        assertTrue(failed.failureReason().contains("policy-leave"));
        assertTrue(failed.failureReason().contains("年假"));
        assertEquals(List.of("policy-leave"), failed.expected().get("evidenceIds"));
        assertEquals(List.of("policy-other"), failed.actual().get("evidenceIds"));
        assertEquals(0.0d, failed.metrics().get(EvaluationMetricNames.CASE_RECALL_ACCURACY), 1e-9);

        // 失败评测不覆盖基线
        EvaluationBaseline baseline = tasks.findBaseline("tenant-a", EvaluationLayer.RAG,
                dataset.datasetId(), null).orElseThrow();
        assertEquals(baselineTask.taskId(), baseline.taskId());
        assertEquals(baselineTask.taskId(), baselineReport.taskId());
        assertTrue(tasks.isReleaseBlocked("tenant-a", "chg-retrieval-1"));
    }

    @Test
    void invalidRagCaseWithoutExpectedEvidenceMarksTaskFailed() {
        MutableClock clock = MutableClock.at(1_700_000_000_000L);
        EvaluationDatasetService datasets = new EvaluationDatasetService(clock);
        EvalDataset dataset = datasets.createDataset("tenant-a", "非法 RAG 用例集", "",
                EvaluationLayer.RAG, null, List.of(
                        EvalCase.rag("bad-case", "没有期望依据的问题", Set.of(), List.of("关键词"))), null);
        EvaluationTaskService tasks = new EvaluationTaskService(datasets, new RagEvaluator(GOOD_RETRIEVER),
                null, GatePolicy.defaults());
        EvalTask task = tasks.createManualTask("tenant-a", EvaluationLayer.RAG, dataset.datasetId(), null, null);
        EvalTask executed = tasks.executeTask(task.taskId());
        assertEquals(EvalTaskStatus.FAILED, executed.status());
        assertEquals("RAG_EVALUATION", executed.failureStage());
        assertNotNull(executed.failureReason());
        assertTrue(executed.failureReason().contains("期望依据"));
        assertNull(executed.reportId());
        assertTrue(tasks.findBaseline("tenant-a", EvaluationLayer.RAG, dataset.datasetId(), null).isEmpty());
    }

    @Test
    void evaluatorDirectlyRejectsEmptyExpectedEvidence() {
        RagEvaluator evaluator = new RagEvaluator(GOOD_RETRIEVER);
        DatasetVersion version = new DatasetVersion("ds-1", "tenant-a", 1, EvaluationLayer.RAG, null,
                List.of(new EvalCase("bad-case", "问题", Set.of(), List.of(), Set.of(), true)), 1L, "");
        EvalTask task = EvalTask.pending("task-1", "tenant-a", EvaluationLayer.RAG, "ds-1", 1,
                null, null, EvalTrigger.MANUAL, 1L);
        HarnessException ex = assertThrows(HarnessException.class, () -> evaluator.evaluate(task, version));
        assertEquals(ErrorCode.VALIDATION_ERROR, ex.errorCode());
        assertEquals("bad-case", ex.detail("caseId").orElse(null));
        assertTrue(evaluator.evaluate(task, new DatasetVersion("ds-1", "tenant-a", 1, EvaluationLayer.RAG, null,
                List.of(EvalCase.rag("ok", "差旅报销标准是什么", Set.of("policy-hotel"), List.of("差旅"))),
                1L, "")).metrics().get(EvaluationMetricNames.RAG_RECALL_ACCURACY) > 0.0d);
        assertTrue(Map.of(EvaluationMetricNames.RAG_RECALL_ACCURACY, 1.0d).containsKey("rag_recall_accuracy"));
    }
}
