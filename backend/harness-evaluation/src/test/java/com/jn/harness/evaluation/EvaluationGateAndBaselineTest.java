package com.jn.harness.evaluation;

import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.error.HarnessException;
import com.jn.harness.evaluation.dataset.EvaluationDatasetService;
import com.jn.harness.evaluation.evaluator.RagEvaluator;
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

import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 10.5 评测报告与基线对比门禁：阈值阻断、达标更新基线、相对基线下降不更新基线、失败不覆盖基线。 */
class EvaluationGateAndBaselineTest {

    private static final RagRetriever GOOD_RETRIEVER = (tenantId, query, topK) -> switch (query) {
        case "差旅报销标准" -> List.of(
                new RetrievedContext("e1", "差旅制度", "差旅报销标准与住宿上限", 0.9),
                new RetrievedContext("e2", "差旅制度", "差旅报销额度说明", 0.7));
        case "年假申请" -> List.of(new RetrievedContext("e3", "假期制度", "年假申请流程与审批", 0.8));
        default -> List.of(new RetrievedContext("other", "其他制度", "无关内容", 0.2));
    };

    private static final RagRetriever DEGRADED_RETRIEVER = (tenantId, query, topK) -> switch (query) {
        case "差旅报销标准" -> List.of(
                new RetrievedContext("e1", "差旅制度", "差旅报销标准与住宿上限", 0.9),
                new RetrievedContext("e2", "差旅制度", "差旅报销额度说明", 0.7));
        case "年假申请" -> List.of(new RetrievedContext("other", "其他制度", "无关内容", 0.3));
        default -> List.of(new RetrievedContext("other", "其他制度", "无关内容", 0.2));
    };

    private static final RagRetriever MILD_DROP_RETRIEVER = (tenantId, query, topK) -> switch (query) {
        case "差旅报销标准" -> List.of(
                new RetrievedContext("e1", "差旅制度", "差旅报销标准与住宿上限", 0.9),
                new RetrievedContext("e2", "差旅制度", "差旅报销额度说明", 0.7));
        case "年假申请" -> List.of(new RetrievedContext("e3", "假期制度", "年假申请流程与审批", 0.5));
        default -> List.of(new RetrievedContext("other", "其他制度", "无关内容", 0.2));
    };

    private static final RagRetriever IMPROVED_RETRIEVER = (tenantId, query, topK) -> switch (query) {
        case "差旅报销标准" -> List.of(
                new RetrievedContext("e1", "差旅制度", "差旅报销标准与住宿上限", 0.95),
                new RetrievedContext("e2", "差旅制度", "差旅报销额度说明", 0.75));
        case "年假申请" -> List.of(new RetrievedContext("e3", "假期制度", "年假申请流程与审批", 0.85));
        default -> List.of(new RetrievedContext("other", "其他制度", "无关内容", 0.2));
    };

    private static final RagRetriever FAILING_RETRIEVER = (tenantId, query, topK) -> {
        throw new RuntimeException("检索服务不可用");
    };

    private static EvalDataset seedDataset(EvaluationDatasetService datasets) {
        return datasets.createDataset("tenant-a", "政策回归评测集", "门禁与基线验证", EvaluationLayer.RAG, null,
                List.of(
                        EvalCase.rag("rag-travel", "差旅报销标准", Set.of("e1", "e2"), List.of("差旅")),
                        EvalCase.rag("rag-leave", "年假申请", Set.of("e3"), List.of("年假"))), "v1");
    }

    @Test
    void blocksReleaseOnThresholdViolationAndRecordsReportForChange() {
        MutableClock clock = MutableClock.at(1_700_000_000_000L);
        EvaluationDatasetService datasets = new EvaluationDatasetService(clock);
        EvalDataset dataset = seedDataset(datasets);
        EvaluationTaskService tasks = new EvaluationTaskService(datasets, List.of(new RagEvaluator(GOOD_RETRIEVER)),
                GatePolicy.defaults(), clock);

        EvalTask baselineTask = tasks.createManualTask("tenant-a", EvaluationLayer.RAG, dataset.datasetId(),
                null, null);
        EvaluationReport baselineReport = tasks.runTask("tenant-a", baselineTask.taskId());
        assertTrue(baselineReport.passed());
        assertFalse(baselineReport.blocksRelease());
        assertTrue(baselineReport.baselineUpdated());
        assertNull(baselineReport.baselineTaskId());
        assertTrue(baselineReport.baselineMetrics().isEmpty());
        assertEquals(0.8d, baselineReport.metrics().get(EvaluationMetricNames.CONTEXT_RELEVANCE), 1e-9);

        clock.advance(1000L);
        tasks.registerEvaluator(new RagEvaluator(DEGRADED_RETRIEVER));
        EvalTask degradedTask = tasks.createTask("tenant-a", EvaluationLayer.RAG, dataset.datasetId(), null,
                null, "chg-rag-bad", EvalTrigger.CHANGE_REGRESSION);
        EvaluationReport degraded = tasks.runTask("tenant-a", degradedTask.taskId());

        // 召回准确率 0.5 低于门禁阈值 0.7 → 门禁不通过并阻断发布
        assertEquals(0.5d, degraded.metrics().get(EvaluationMetricNames.RAG_RECALL_ACCURACY), 1e-9);
        assertEquals(0.55d, degraded.metrics().get(EvaluationMetricNames.CONTEXT_RELEVANCE), 1e-9);
        assertFalse(degraded.passed());
        assertTrue(degraded.blocksRelease());
        assertFalse(degraded.baselineUpdated());
        assertTrue(degraded.regressed());
        assertEquals(baselineTask.taskId(), degraded.baselineTaskId());
        assertEquals(baselineReport.metrics(), degraded.baselineMetrics());
        assertEquals(-0.5d, degraded.metricDeltas().get(EvaluationMetricNames.RAG_RECALL_ACCURACY), 1e-9);
        assertEquals(-0.25d, degraded.metricDeltas().get(EvaluationMetricNames.CONTEXT_RELEVANCE), 1e-9);
        assertEquals(-0.5d, degraded.metricDeltas().get(EvaluationMetricNames.CASE_PASS_RATE), 1e-9);
        assertEquals(List.of("rag-leave"), degraded.failedCaseIds());
        assertTrue(degraded.conclusion().contains("评测不通过"));
        assertTrue(degraded.conclusion().contains("阻断发布"));
        assertTrue(degraded.conclusion().contains("rag_recall_accuracy<0.7"));
        assertTrue(degraded.conclusion().contains("相对基线下降指标"));
        assertTrue(degraded.conclusion().contains("rag-leave"));
        assertFalse(degraded.conclusion().contains("已更新基线"));

        // 关联变更的阻断状态与报告可查询
        assertTrue(tasks.isReleaseBlocked("tenant-a", "chg-rag-bad"));
        assertFalse(tasks.isReleaseBlocked("tenant-b", "chg-rag-bad"));
        List<EvaluationReport> reports = tasks.reportsForChange("tenant-a", "chg-rag-bad");
        assertEquals(1, reports.size());
        assertEquals(degraded.reportId(), reports.get(0).reportId());
        assertEquals("chg-rag-bad", reports.get(0).changeId());
        assertEquals(degraded.reportId(), tasks.reportForTask("tenant-a", degradedTask.taskId()).reportId());
        assertEquals(degraded.reportId(), tasks.report("tenant-a", degraded.reportId()).reportId());
        assertTrue(tasks.reportsForChange("tenant-b", "chg-rag-bad").isEmpty());

        // 失败报告不覆盖基线
        EvaluationBaseline baseline = tasks.findBaseline("tenant-a", EvaluationLayer.RAG,
                dataset.datasetId(), null).orElseThrow();
        assertEquals(baselineTask.taskId(), baseline.taskId());
        assertEquals(baselineReport.metrics(), baseline.metrics());
        assertEquals(1, baseline.datasetVersion());
    }

    @Test
    void passesButKeepsBaselineWhenMetricsDropBelowBaseline() {
        MutableClock clock = MutableClock.at(1_700_000_000_000L);
        EvaluationDatasetService datasets = new EvaluationDatasetService(clock);
        EvalDataset dataset = seedDataset(datasets);
        EvaluationTaskService tasks = new EvaluationTaskService(datasets, List.of(new RagEvaluator(GOOD_RETRIEVER)),
                GatePolicy.defaults(), clock);

        EvalTask baselineTask = tasks.createManualTask("tenant-a", EvaluationLayer.RAG, dataset.datasetId(),
                null, null);
        EvaluationReport baselineReport = tasks.runTask("tenant-a", baselineTask.taskId());
        assertTrue(baselineReport.baselineUpdated());

        // 上下文相关性 0.7 仍高于门禁阈值 0.5，但低于基线 0.8
        clock.advance(1000L);
        tasks.registerEvaluator(new RagEvaluator(MILD_DROP_RETRIEVER));
        EvalTask task = tasks.createTask("tenant-a", EvaluationLayer.RAG, dataset.datasetId(), null,
                null, "chg-rag-mild", EvalTrigger.CHANGE_REGRESSION);
        EvaluationReport report = tasks.runTask("tenant-a", task.taskId());

        assertEquals(1.0d, report.metrics().get(EvaluationMetricNames.RAG_RECALL_ACCURACY), 1e-9);
        assertEquals(0.65d, report.metrics().get(EvaluationMetricNames.CONTEXT_RELEVANCE), 1e-9);
        assertTrue(report.passed());
        assertFalse(report.blocksRelease());
        assertTrue(report.regressed());
        assertFalse(report.baselineUpdated());
        assertEquals(-0.15d, report.metricDeltas().get(EvaluationMetricNames.CONTEXT_RELEVANCE), 1e-9);
        assertEquals(0.0d, report.metricDeltas().get(EvaluationMetricNames.RAG_RECALL_ACCURACY), 1e-9);
        assertTrue(report.failedCaseIds().isEmpty());
        assertTrue(report.conclusion().contains("评测通过"));
        assertTrue(report.conclusion().contains("相对基线下降指标"));
        assertTrue(report.conclusion().contains("context_relevance(差值 -0.1500)"));
        assertTrue(report.conclusion().contains("因指标低于基线未更新基线"));
        assertFalse(report.conclusion().contains("已更新基线"));
        assertFalse(tasks.isReleaseBlocked("tenant-a", "chg-rag-mild"));

        EvaluationBaseline baseline = tasks.findBaseline("tenant-a", EvaluationLayer.RAG,
                dataset.datasetId(), null).orElseThrow();
        assertEquals(baselineTask.taskId(), baseline.taskId());
        assertEquals(0.8d, baseline.metrics().get(EvaluationMetricNames.CONTEXT_RELEVANCE), 1e-9);
    }

    @Test
    void updatesBaselineOnImprovedPassAndHonorsPolicyConfiguration() {
        MutableClock clock = MutableClock.at(1_700_000_000_000L);
        EvaluationDatasetService datasets = new EvaluationDatasetService(clock);
        EvalDataset dataset = seedDataset(datasets);
        EvaluationTaskService tasks = new EvaluationTaskService(datasets, List.of(new RagEvaluator(GOOD_RETRIEVER)),
                GatePolicy.defaults(), clock);

        EvalTask first = tasks.createManualTask("tenant-a", EvaluationLayer.RAG, dataset.datasetId(), null, null);
        EvaluationReport firstReport = tasks.runTask("tenant-a", first.taskId());
        assertTrue(firstReport.baselineUpdated());

        // 指标全面提升 → 通过且更新基线为新任务
        clock.advance(1000L);
        tasks.registerEvaluator(new RagEvaluator(IMPROVED_RETRIEVER));
        EvalTask second = tasks.createManualTask("tenant-a", EvaluationLayer.RAG, dataset.datasetId(), null, null);
        EvaluationReport secondReport = tasks.runTask("tenant-a", second.taskId());
        assertEquals(0.85d, secondReport.metrics().get(EvaluationMetricNames.CONTEXT_RELEVANCE), 1e-9);
        assertTrue(secondReport.passed());
        assertFalse(secondReport.blocksRelease());
        assertFalse(secondReport.regressed());
        assertTrue(secondReport.baselineUpdated());
        assertEquals(first.taskId(), secondReport.baselineTaskId());
        assertEquals(0.05d, secondReport.metricDeltas().get(EvaluationMetricNames.CONTEXT_RELEVANCE), 1e-9);
        assertTrue(secondReport.conclusion().contains("评测通过"));
        assertTrue(secondReport.conclusion().contains("已更新基线"));

        EvaluationBaseline updated = tasks.findBaseline("tenant-a", EvaluationLayer.RAG,
                dataset.datasetId(), null).orElseThrow();
        assertEquals(second.taskId(), updated.taskId());
        assertEquals(0.85d, updated.metrics().get(EvaluationMetricNames.CONTEXT_RELEVANCE), 1e-9);

        // 策略关闭达标更新基线：即使通过也不生成基线
        MutableClock noUpdateClock = MutableClock.at(1_700_000_000_000L);
        EvaluationDatasetService noUpdateDatasets = new EvaluationDatasetService(noUpdateClock);
        EvalDataset noUpdateDataset = seedDataset(noUpdateDatasets);
        Map<EvaluationLayer, Map<String, Double>> defaultThresholds = Map.of(EvaluationLayer.RAG,
                GatePolicy.defaults().thresholdsFor(EvaluationLayer.RAG));
        GatePolicy noUpdatePolicy = new GatePolicy(defaultThresholds, false);
        EvaluationTaskService noUpdateTasks = new EvaluationTaskService(noUpdateDatasets,
                List.of(new RagEvaluator(GOOD_RETRIEVER)), noUpdatePolicy, noUpdateClock);
        EvalTask noUpdateTask = noUpdateTasks.createManualTask("tenant-a", EvaluationLayer.RAG,
                noUpdateDataset.datasetId(), null, null);
        EvaluationReport noUpdateReport = noUpdateTasks.runTask("tenant-a", noUpdateTask.taskId());
        assertTrue(noUpdateReport.passed());
        assertFalse(noUpdateReport.baselineUpdated());
        assertTrue(noUpdateTasks.findBaseline("tenant-a", EvaluationLayer.RAG,
                noUpdateDataset.datasetId(), null).isEmpty());

        // 自定义更严格阈值：召回准确率 1.0 低于 1.01 → 阻断发布
        MutableClock strictClock = MutableClock.at(1_700_000_000_000L);
        EvaluationDatasetService strictDatasets = new EvaluationDatasetService(strictClock);
        EvalDataset strictDataset = seedDataset(strictDatasets);
        Map<String, Double> strictThresholds = Map.of(EvaluationMetricNames.RAG_RECALL_ACCURACY, 1.01d);
        Map<EvaluationLayer, Map<String, Double>> thresholds = new EnumMap<>(EvaluationLayer.class);
        thresholds.put(EvaluationLayer.RAG, strictThresholds);
        EvaluationTaskService strictTasks = new EvaluationTaskService(strictDatasets,
                List.of(new RagEvaluator(GOOD_RETRIEVER)), new GatePolicy(thresholds, true), strictClock);
        EvalTask strictTask = strictTasks.createTask("tenant-a", EvaluationLayer.RAG, strictDataset.datasetId(),
                null, null, "chg-strict", EvalTrigger.CHANGE_REGRESSION);
        EvaluationReport strictReport = strictTasks.runTask("tenant-a", strictTask.taskId());
        assertFalse(strictReport.passed());
        assertTrue(strictReport.blocksRelease());
        assertTrue(strictReport.conclusion().contains("rag_recall_accuracy<1.01"));
        assertTrue(strictTasks.isReleaseBlocked("tenant-a", "chg-strict"));
        assertTrue(strictTasks.findBaseline("tenant-a", EvaluationLayer.RAG, strictDataset.datasetId(), null)
                .isEmpty());
    }

    @Test
    void dependencyFailureMarksTaskFailedWithoutTouchingBaseline() {
        MutableClock clock = MutableClock.at(1_700_000_000_000L);
        EvaluationDatasetService datasets = new EvaluationDatasetService(clock);
        EvalDataset dataset = seedDataset(datasets);
        EvaluationTaskService tasks = new EvaluationTaskService(datasets, List.of(new RagEvaluator(GOOD_RETRIEVER)),
                GatePolicy.defaults(), clock);

        EvalTask baselineTask = tasks.createManualTask("tenant-a", EvaluationLayer.RAG, dataset.datasetId(),
                null, null);
        EvaluationReport baselineReport = tasks.runTask("tenant-a", baselineTask.taskId());
        assertTrue(baselineReport.baselineUpdated());

        clock.advance(1000L);
        tasks.registerEvaluator(new RagEvaluator(FAILING_RETRIEVER));
        EvalTask task = tasks.createTask("tenant-a", EvaluationLayer.RAG, dataset.datasetId(), null,
                null, "chg-rag-error", EvalTrigger.CHANGE_REGRESSION);

        HarnessException ex = assertThrows(HarnessException.class,
                () -> tasks.runTask("tenant-a", task.taskId()));
        assertEquals(ErrorCode.INTERNAL_ERROR, ex.errorCode());
        assertEquals(task.taskId(), ex.detail("taskId").orElse(null));
        assertEquals("RAG_EVALUATION", ex.detail("failureStage").orElse(null));
        assertTrue(String.valueOf(ex.detail("failureReason").orElse("")).contains("检索服务不可用"));

        EvalTask failed = tasks.findTask("tenant-a", task.taskId());
        assertEquals(EvalTaskStatus.FAILED, failed.status());
        assertEquals("RAG_EVALUATION", failed.failureStage());
        assertNotNull(failed.failureReason());
        assertTrue(failed.failureReason().contains("检索服务不可用"));
        assertNull(failed.reportId());
        assertTrue(failed.metrics().isEmpty());
        assertNotNull(failed.startedAtMillis());
        assertNotNull(failed.finishedAtMillis());
        assertNotNull(failed.durationMillis());

        // 失败任务重复执行仍保持失败终态，不产生报告、不阻断、不改动基线
        EvalTask reExecuted = tasks.executeTask(task.taskId());
        assertEquals(EvalTaskStatus.FAILED, reExecuted.status());
        assertEquals("RAG_EVALUATION", reExecuted.failureStage());
        HarnessException reportMissing = assertThrows(HarnessException.class,
                () -> tasks.reportForTask("tenant-a", task.taskId()));
        assertEquals(ErrorCode.NOT_FOUND, reportMissing.errorCode());
        assertFalse(tasks.isReleaseBlocked("tenant-a", "chg-rag-error"));
        assertTrue(tasks.reportsForChange("tenant-a", "chg-rag-error").isEmpty());

        EvaluationBaseline baseline = tasks.findBaseline("tenant-a", EvaluationLayer.RAG,
                dataset.datasetId(), null).orElseThrow();
        assertEquals(baselineTask.taskId(), baseline.taskId());
        assertEquals(baselineReport.metrics(), baseline.metrics());
    }
}
