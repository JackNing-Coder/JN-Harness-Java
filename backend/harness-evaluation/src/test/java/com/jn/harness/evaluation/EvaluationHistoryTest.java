package com.jn.harness.evaluation;

import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.error.HarnessException;
import com.jn.harness.evaluation.dataset.EvaluationDatasetService;
import com.jn.harness.evaluation.evaluator.AgentEvaluator;
import com.jn.harness.evaluation.evaluator.RagEvaluator;
import com.jn.harness.evaluation.model.AgentExecutionResult;
import com.jn.harness.evaluation.model.EvalCase;
import com.jn.harness.evaluation.model.EvalDataset;
import com.jn.harness.evaluation.model.EvalTask;
import com.jn.harness.evaluation.model.EvalTaskStatus;
import com.jn.harness.evaluation.model.EvalTrigger;
import com.jn.harness.evaluation.model.EvaluationBaseline;
import com.jn.harness.evaluation.model.EvaluationHistory;
import com.jn.harness.evaluation.model.EvaluationLayer;
import com.jn.harness.evaluation.model.EvaluationMetricNames;
import com.jn.harness.evaluation.model.EvaluationQueryFilter;
import com.jn.harness.evaluation.model.EvaluationReport;
import com.jn.harness.evaluation.model.GatePolicy;
import com.jn.harness.evaluation.model.MetricPoint;
import com.jn.harness.evaluation.model.RetrievedContext;
import com.jn.harness.evaluation.port.AgentExecutionPort;
import com.jn.harness.evaluation.port.RagRetriever;
import com.jn.harness.evaluation.service.EvaluationHistoryService;
import com.jn.harness.evaluation.service.EvaluationTaskService;
import com.jn.harness.evaluation.support.MutableClock;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 10.6 评测任务追踪与历史趋势查询：时间排序、按层/Agent/数据集过滤、失败任务不产生趋势点且不覆盖基线。 */
class EvaluationHistoryTest {

    private static final RagRetriever GOOD_RETRIEVER = (tenantId, query, topK) -> switch (query) {
        case "差旅报销标准" -> List.of(new RetrievedContext("e1", "差旅制度", "差旅报销标准与住宿上限", 0.9));
        case "年假申请" -> List.of(new RetrievedContext("e3", "假期制度", "年假申请流程与审批", 0.9));
        default -> List.of(new RetrievedContext("other", "其他制度", "无关内容", 0.2));
    };

    private static final RagRetriever FAILING_RETRIEVER = (tenantId, query, topK) -> {
        throw new RuntimeException("检索依赖异常");
    };

    private static final RagRetriever MILD_DROP_RETRIEVER = (tenantId, query, topK) -> switch (query) {
        case "差旅报销标准" -> List.of(new RetrievedContext("e1", "差旅制度", "差旅报销标准与住宿上限", 0.9));
        case "年假申请" -> List.of(new RetrievedContext("e3", "假期制度", "年假申请流程与审批", 0.5));
        default -> List.of(new RetrievedContext("other", "其他制度", "无关内容", 0.2));
    };

    private static final RagRetriever GOOD_PLUS_RETRIEVER = (tenantId, query, topK) -> switch (query) {
        case "差旅报销标准" -> List.of(new RetrievedContext("e1", "差旅制度", "差旅报销标准与住宿上限", 0.95));
        case "年假申请" -> List.of(new RetrievedContext("e3", "假期制度", "年假申请流程与审批", 0.95));
        default -> List.of(new RetrievedContext("other", "其他制度", "无关内容", 0.2));
    };

    private static final AgentExecutionPort AGENT_PORT = request -> AgentExecutionResult.success(
            "已生成日报内容", request.executionId(), request.traceId(), List.of("report_generate"));

    @Test
    void tracksTasksAndBuildsMetricTrendsExcludingFailedTaskPoints() {
        long t0 = 1_700_000_000_000L;
        long t1 = t0 + 1000L;
        long t2 = t0 + 2000L;
        long t3 = t0 + 3000L;
        long t4 = t0 + 4000L;
        long t5 = t0 + 5000L;
        MutableClock clock = MutableClock.at(t0);
        EvaluationDatasetService datasets = new EvaluationDatasetService(clock);
        EvalDataset ragDataset = datasets.createDataset("tenant-a", "历次政策评测集", "历史趋势验证",
                EvaluationLayer.RAG, null, List.of(
                        EvalCase.rag("rag-travel", "差旅报销标准", Set.of("e1"), List.of("差旅")),
                        EvalCase.rag("rag-leave", "年假申请", Set.of("e3"), List.of("年假"))), "v1");
        EvalDataset agentDataset = datasets.createDataset("tenant-a", "日报生成评测集", "",
                EvaluationLayer.AGENT, "report-gen", List.of(
                        EvalCase.agent("agent-a1", "生成日报", List.of("日报"), Set.of("report_generate"))), "v1");
        EvaluationTaskService tasks = new EvaluationTaskService(datasets,
                List.of(new RagEvaluator(GOOD_RETRIEVER), new AgentEvaluator(AGENT_PORT)),
                GatePolicy.defaults(), clock);
        EvaluationHistoryService historyService = new EvaluationHistoryService(tasks);

        // t0：首次达标评测，成为初始基线
        EvalTask task1 = tasks.createManualTask("tenant-a", EvaluationLayer.RAG, ragDataset.datasetId(),
                null, null);
        EvaluationReport report1 = tasks.runTask("tenant-a", task1.taskId());
        assertTrue(report1.baselineUpdated());
        assertEquals(t0, task1.createdAtMillis());
        assertEquals(0.9d, report1.metrics().get(EvaluationMetricNames.CONTEXT_RELEVANCE), 1e-9);

        // t1：评测依赖异常导致任务失败，不产生报告与趋势点，也不覆盖基线
        clock.advance(1000L);
        tasks.registerEvaluator(new RagEvaluator(FAILING_RETRIEVER));
        EvalTask task2 = tasks.createTask("tenant-a", EvaluationLayer.RAG, ragDataset.datasetId(), null,
                null, "chg-err", EvalTrigger.CHANGE_REGRESSION);
        EvalTask failed = tasks.executeTask(task2.taskId());
        assertEquals(EvalTaskStatus.FAILED, failed.status());
        assertEquals("RAG_EVALUATION", failed.failureStage());
        assertEquals(t1, task2.createdAtMillis());

        // t2：通过门禁但相关指标相对基线下降 0.2，不更新基线
        clock.advance(1000L);
        tasks.registerEvaluator(new RagEvaluator(MILD_DROP_RETRIEVER));
        EvalTask task3 = tasks.createTask("tenant-a", EvaluationLayer.RAG, ragDataset.datasetId(), null,
                null, "chg-drop", EvalTrigger.CHANGE_REGRESSION);
        EvaluationReport report3 = tasks.runTask("tenant-a", task3.taskId());
        assertTrue(report3.passed());
        assertFalse(report3.baselineUpdated());
        assertEquals(0.7d, report3.metrics().get(EvaluationMetricNames.CONTEXT_RELEVANCE), 1e-9);
        assertEquals(t2, task3.createdAtMillis());

        // t3：指标优于基线 0.05，更新基线为 task4
        clock.advance(1000L);
        tasks.registerEvaluator(new RagEvaluator(GOOD_PLUS_RETRIEVER));
        EvalTask task4 = tasks.createManualTask("tenant-a", EvaluationLayer.RAG, ragDataset.datasetId(),
                null, null);
        EvaluationReport report4 = tasks.runTask("tenant-a", task4.taskId());
        assertTrue(report4.passed());
        assertTrue(report4.baselineUpdated());
        assertEquals(0.95d, report4.metrics().get(EvaluationMetricNames.CONTEXT_RELEVANCE), 1e-9);
        assertEquals(t3, task4.createdAtMillis());

        // t4：Agent 层历史任务
        clock.advance(1000L);
        EvalTask task5 = tasks.createManualTask("tenant-a", EvaluationLayer.AGENT,
                agentDataset.datasetId(), null, null);
        EvaluationReport report5 = tasks.runTask("tenant-a", task5.taskId());
        assertTrue(report5.passed());
        assertEquals(t4, task5.createdAtMillis());
        assertEquals(1.0d, report5.metrics().get(EvaluationMetricNames.AGENT_TASK_COMPLETION_RATE), 1e-9);

        // t5：其他租户任务不进入本租户历史
        clock.advance(1000L);
        EvalDataset otherDataset = datasets.createDataset("tenant-b", "其他租户评测集", "",
                EvaluationLayer.RAG, null, List.of(
                        EvalCase.rag("b-1", "差旅报销标准", Set.of("e1"), List.of("差旅"))), "v1");
        EvalTask task6 = tasks.createManualTask("tenant-b", EvaluationLayer.RAG, otherDataset.datasetId(),
                null, null);
        tasks.runTask("tenant-b", task6.taskId());
        assertEquals(t5, task6.createdAtMillis());

        // 按租户 + 评测层查询：时间升序、包含失败任务、趋势仅含 3 个已完成任务点
        EvaluationHistory ragHistory = historyService.historyForLayer("tenant-a", EvaluationLayer.RAG);
        assertEquals(List.of(task1.taskId(), task2.taskId(), task3.taskId(), task4.taskId()),
                ragHistory.tasks().stream().map(EvalTask::taskId).toList());
        assertEquals(EvalTaskStatus.FAILED, ragHistory.tasks().get(1).status());
        assertEquals("chg-err", ragHistory.tasks().get(1).changeId());
        assertEquals(List.of(EvaluationMetricNames.CASE_PASS_RATE,
                        EvaluationMetricNames.RAG_RECALL_ACCURACY,
                        EvaluationMetricNames.CONTEXT_RELEVANCE),
                List.copyOf(ragHistory.trends().keySet()));

        List<MetricPoint> contextTrend = ragHistory.trends().get(EvaluationMetricNames.CONTEXT_RELEVANCE);
        assertEquals(3, contextTrend.size());
        assertEquals(List.of(t0, t2, t3), contextTrend.stream().map(MetricPoint::timestampMillis).toList());
        assertEquals(List.of(task1.taskId(), task3.taskId(), task4.taskId()),
                contextTrend.stream().map(MetricPoint::taskId).toList());
        assertEquals(0.9d, contextTrend.get(0).value(), 1e-9);
        assertEquals(0.7d, contextTrend.get(1).value(), 1e-9);
        assertEquals(0.95d, contextTrend.get(2).value(), 1e-9);
        assertTrue(ragHistory.trends().get(EvaluationMetricNames.RAG_RECALL_ACCURACY).stream()
                .allMatch(point -> Math.abs(point.value() - 1.0d) < 1e-9));
        assertEquals(3, ragHistory.trends().get(EvaluationMetricNames.RAG_RECALL_ACCURACY).size());
        assertEquals(3, ragHistory.trends().get(EvaluationMetricNames.CASE_PASS_RATE).size());
        assertTrue(contextTrend.stream().noneMatch(point -> point.taskId().equals(task2.taskId())));

        // 时间范围过滤 [t1, t2]：返回 task2（失败）与 task3，趋势仅保留 task3 的数据点
        EvaluationHistory windowed = historyService.query(new EvaluationQueryFilter("tenant-a",
                EvaluationLayer.RAG, null, null, t1, t2));
        assertEquals(List.of(task2.taskId(), task3.taskId()),
                windowed.tasks().stream().map(EvalTask::taskId).toList());
        List<MetricPoint> windowedContext = windowed.trends().get(EvaluationMetricNames.CONTEXT_RELEVANCE);
        assertEquals(1, windowedContext.size());
        assertEquals(task3.taskId(), windowedContext.get(0).taskId());
        assertEquals(t2, windowedContext.get(0).timestampMillis());
        assertEquals(0.7d, windowedContext.get(0).value(), 1e-9);
        assertEquals(1, windowed.trends().get(EvaluationMetricNames.RAG_RECALL_ACCURACY).size());

        // 按数据集过滤与按 Agent 过滤
        EvaluationHistory byDataset = historyService.query(new EvaluationQueryFilter("tenant-a",
                EvaluationLayer.RAG, null, ragDataset.datasetId(), null, null));
        assertEquals(4, byDataset.tasks().size());
        EvaluationHistory byAgent = historyService.historyForAgent("tenant-a", "report-gen", null, null);
        assertEquals(List.of(task5.taskId()), byAgent.tasks().stream().map(EvalTask::taskId).toList());
        assertEquals("report-gen", byAgent.tasks().get(0).agentId());
        assertEquals(EvaluationLayer.AGENT, byAgent.tasks().get(0).layer());
        assertFalse(byAgent.trends().containsKey(EvaluationMetricNames.CONTEXT_RELEVANCE));
        assertEquals(1, byAgent.trends().get(EvaluationMetricNames.AGENT_TASK_COMPLETION_RATE).size());
        assertEquals(1.0d, byAgent.trends().get(EvaluationMetricNames.TOOL_CALL_ACCURACY).get(0).value(), 1e-9);
        assertEquals(1.0d, byAgent.trends().get(EvaluationMetricNames.CONCLUSION_QUALITY).get(0).value(), 1e-9);

        // 租户隔离：tenant-a 全量历史不含 tenant-b 任务，反之亦然
        EvaluationHistory tenantAAll = historyService.query(EvaluationQueryFilter.forTenant("tenant-a"));
        assertEquals(5, tenantAAll.tasks().size());
        assertTrue(tenantAAll.tasks().stream().noneMatch(task -> task.tenantId().equals("tenant-b")));
        assertTrue(tenantAAll.tasks().stream().noneMatch(task -> task.taskId().equals(task6.taskId())));
        EvaluationHistory tenantBHistory = historyService.historyForLayer("tenant-b", EvaluationLayer.RAG);
        assertEquals(List.of(task6.taskId()), tenantBHistory.tasks().stream().map(EvalTask::taskId).toList());

        // 失败任务不覆盖基线，最终基线保持为最新通过且未下降的 task4
        EvaluationBaseline baseline = tasks.findBaseline("tenant-a", EvaluationLayer.RAG,
                ragDataset.datasetId(), null).orElseThrow();
        assertEquals(task4.taskId(), baseline.taskId());
        assertEquals(0.95d, baseline.metrics().get(EvaluationMetricNames.CONTEXT_RELEVANCE), 1e-9);
        // 基线按租户与数据集隔离：tenant-b 拥有自己的基线，与 tenant-a 无关
        EvaluationBaseline otherBaseline = tasks.findBaseline("tenant-b", EvaluationLayer.RAG,
                otherDataset.datasetId(), null).orElseThrow();
        assertEquals(task6.taskId(), otherBaseline.taskId());
        assertNull(tasks.findBaseline("tenant-b", EvaluationLayer.RAG, ragDataset.datasetId(), null).orElse(null));
    }

    @Test
    void validatesHistoryQueryFilter() {
        MutableClock clock = MutableClock.at(1_700_000_000_000L);
        EvaluationDatasetService datasets = new EvaluationDatasetService(clock);
        EvalDataset dataset = datasets.createDataset("tenant-a", "空历史集", "", EvaluationLayer.RAG, null,
                List.of(EvalCase.rag("rag-1", "差旅报销标准", Set.of("e1"), List.of("差旅"))), "v1");
        EvaluationTaskService tasks = new EvaluationTaskService(datasets,
                List.of(new RagEvaluator(GOOD_RETRIEVER)), GatePolicy.defaults(), clock);
        EvaluationHistoryService historyService = new EvaluationHistoryService(tasks);

        EvaluationHistory empty = historyService.historyForLayer("tenant-a", EvaluationLayer.RAG);
        assertTrue(empty.tasks().isEmpty());
        assertTrue(empty.trends().isEmpty());

        HarnessException nullFilter = assertThrows(HarnessException.class,
                () -> historyService.query((EvaluationQueryFilter) null));
        assertEquals(ErrorCode.VALIDATION_ERROR, nullFilter.errorCode());
        HarnessException blankTenant = assertThrows(HarnessException.class,
                () -> new EvaluationQueryFilter(" ", EvaluationLayer.RAG, null, null, null, null));
        assertEquals(ErrorCode.VALIDATION_ERROR, blankTenant.errorCode());
        HarnessException invalidRange = assertThrows(HarnessException.class,
                () -> new EvaluationQueryFilter("tenant-a", EvaluationLayer.RAG, null, null, 2000L, 1000L));
        assertEquals(ErrorCode.VALIDATION_ERROR, invalidRange.errorCode());
        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> new EvaluationHistoryService(null)).getMessage().contains("taskService"));
        assertEquals(1, datasets.getDataset("tenant-a", dataset.datasetId()).latestVersion());
    }
}
