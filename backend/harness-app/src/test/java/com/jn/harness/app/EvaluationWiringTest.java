package com.jn.harness.app;

import com.jn.harness.app.config.AgentRuntimeConfiguration;
import com.jn.harness.common.event.EventBus;
import com.jn.harness.evaluation.dataset.EvaluationDatasetService;
import com.jn.harness.evaluation.model.ChangePublishedEvent;
import com.jn.harness.evaluation.model.ChangeType;
import com.jn.harness.evaluation.model.EvalCase;
import com.jn.harness.evaluation.model.EvalDataset;
import com.jn.harness.evaluation.model.EvalTask;
import com.jn.harness.evaluation.model.EvalTaskStatus;
import com.jn.harness.evaluation.model.EvalTrigger;
import com.jn.harness.evaluation.model.EvaluationHistory;
import com.jn.harness.evaluation.model.EvaluationLayer;
import com.jn.harness.evaluation.model.EvaluationMetricNames;
import com.jn.harness.evaluation.model.EvaluationReport;
import com.jn.harness.evaluation.model.RegressionMapping;
import com.jn.harness.evaluation.model.RetrievedContext;
import com.jn.harness.evaluation.port.RagRetriever;
import com.jn.harness.evaluation.service.EvaluationHistoryService;
import com.jn.harness.evaluation.service.EvaluationTaskDispatcher;
import com.jn.harness.evaluation.service.EvaluationTaskService;
import com.jn.harness.evaluation.service.RegressionTriggerService;
import com.jn.harness.knowledge.ingest.DocumentIngestionPipeline;
import com.jn.harness.knowledge.ingest.DocumentIngestionRequest;
import com.jn.harness.knowledge.model.Classification;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 阶段 10 质量评测装配集成测试：
 * 验证应用上下文中 RAG 检索端口与 Agent 执行端口可驱动真实评测（确定性模型桩、知识检索），
 * 变更发布事件经事件总线与回归触发器自动创建关联评测任务并由本地队列异步执行，
 * 历史趋势查询与门禁阻断在装配环境下生效。
 */
@SpringBootTest(properties = {
        "harness.storage.local-dir=${java.io.tmpdir}/jn-harness-eval-wiring-${random.uuid}",
        "harness.storage.queue-dir=${java.io.tmpdir}/jn-harness-eval-wiring-${random.uuid}/queues"
})
@ActiveProfiles("local")
class EvaluationWiringTest {

    private static final String DEMO_TENANT = AgentRuntimeConfiguration.DEMO_TENANT;

    @Autowired
    private EvaluationDatasetService datasetService;

    @Autowired
    private EvaluationTaskService taskService;

    @Autowired
    private EvaluationTaskDispatcher dispatcher;

    @Autowired
    private RegressionTriggerService triggerService;

    @Autowired
    private EvaluationHistoryService historyService;

    @Autowired
    private RagRetriever ragRetriever;

    @Autowired
    private EventBus eventBus;

    @Autowired
    private DocumentIngestionPipeline ingestionPipeline;

    @Test
    void agentEvaluationRunsThroughRuntimeAndRecordsTraceAndHistory() {
        String suffix = uniqueSuffix();
        EvalDataset dataset = datasetService.createDataset(DEMO_TENANT, "报告生成装配评测集", "",
                EvaluationLayer.AGENT, "report-gen", List.of(
                        EvalCase.agent("report-wiring-case", "生成季度经营报告",
                                List.of("确定性模型桩"), Set.of())), "v1");
        EvalTask task = taskService.createManualTask(DEMO_TENANT, EvaluationLayer.AGENT,
                dataset.datasetId(), null, null);
        assertEquals("report-gen", task.agentId());
        assertEquals(EvalTaskStatus.PENDING, task.status());

        EvaluationReport report = taskService.runTask(DEMO_TENANT, task.taskId());
        assertEquals(1.0d, report.metrics().get(EvaluationMetricNames.AGENT_TASK_COMPLETION_RATE), 1e-9);
        assertEquals(1.0d, report.metrics().get(EvaluationMetricNames.TOOL_CALL_ACCURACY), 1e-9);
        assertEquals(1.0d, report.metrics().get(EvaluationMetricNames.CONCLUSION_QUALITY), 1e-9);
        assertEquals(1.0d, report.metrics().get(EvaluationMetricNames.CASE_PASS_RATE), 1e-9);
        assertTrue(report.passed());
        assertFalse(report.blocksRelease());
        assertTrue(report.baselineUpdated());
        assertEquals(1, report.caseResults().size());
        assertEquals("eval-" + task.taskId() + "-report-wiring-case",
                report.caseResults().get(0).executionId());
        assertEquals("trace-" + task.taskId(), report.caseResults().get(0).traceId());
        assertTrue(report.caseResults().get(0).actual().get("conclusion").toString().contains("确定性模型桩"),
                "Agent 评测结论应来自确定性模型桩");
        assertEquals(report.metrics().get(EvaluationMetricNames.CONCLUSION_QUALITY),
                taskService.findBaseline(DEMO_TENANT, EvaluationLayer.AGENT, dataset.datasetId(), "report-gen")
                        .orElseThrow().metrics().get(EvaluationMetricNames.CONCLUSION_QUALITY), 1e-9);

        EvaluationHistory history = historyService.query(DEMO_TENANT, EvaluationLayer.AGENT,
                "report-gen", dataset.datasetId(), null, null);
        assertEquals(1, history.tasks().size());
        assertEquals(task.taskId(), history.tasks().get(0).taskId());
        assertEquals(1, history.trends().get(EvaluationMetricNames.AGENT_TASK_COMPLETION_RATE).size());
        assertEquals(1.0d,
                history.trends().get(EvaluationMetricNames.CONCLUSION_QUALITY).get(0).value(), 1e-9);
        assertNotNull(suffix);
    }

    @Test
    void ragRetrieverAdapterMapsKnowledgeEvidencesAndEvaluatesRecall() {
        String tenant = "eval-rag-tenant-" + uniqueSuffix();
        String documentId = "eval-policy-" + uniqueSuffix();
        ingestionPipeline.ingest(DocumentIngestionRequest.of(tenant, "travel-policy.md",
                        "差旅报销标准：住宿上限为每晚五百元，报销需提供发票并按规定审批。")
                .withDocumentId(documentId)
                .withClassification(Classification.INTERNAL));

        List<RetrievedContext> contexts = ragRetriever.retrieve(tenant, "差旅报销标准", 5);
        assertFalse(contexts.isEmpty(), "入库文档应被统一检索召回");
        RetrievedContext first = contexts.get(0);
        assertTrue(first.contextId().startsWith("vec:"), "向量证据标识应保留 vec: 前缀: " + first.contextId());
        assertTrue(first.snippet().contains("差旅报销标准"), "召回片段应包含文档内容: " + first.snippet());
        assertTrue(first.score() >= 0.0d && first.score() <= 1.0d, "相关性分数应被限定在 0-1: " + first.score());
        assertFalse(first.source().isBlank());

        EvalDataset dataset = datasetService.createDataset(tenant, "政策召回装配评测集", "",
                EvaluationLayer.RAG, null, List.of(
                        EvalCase.rag("policy-wiring-case", "差旅报销标准",
                                Set.of(first.contextId()), List.of("差旅", "报销"))), "v1");
        EvalTask task = taskService.createManualTask(tenant, EvaluationLayer.RAG, dataset.datasetId(),
                null, null);
        EvaluationReport report = taskService.runTask(tenant, task.taskId());
        assertEquals(1.0d, report.metrics().get(EvaluationMetricNames.RAG_RECALL_ACCURACY), 1e-9);
        assertEquals(1.0d, report.metrics().get(EvaluationMetricNames.CASE_PASS_RATE), 1e-9);
        assertEquals(first.score(), report.metrics().get(EvaluationMetricNames.CONTEXT_RELEVANCE), 1e-9);
        assertTrue(report.passed());
        assertTrue(report.baselineUpdated());
        assertTrue(report.failedCaseIds().isEmpty());
        assertTrue(report.caseResults().get(0).actual().get("evidenceIds").toString().contains(first.contextId()));
    }

    @Test
    void changePublishedEventsTriggerAsyncRegressionAndGateBlocksFailedRetrieval() {
        String suffix = uniqueSuffix();
        EvalDataset agentDataset = datasetService.createDataset(DEMO_TENANT, "提示词回归装配集-" + suffix, "",
                EvaluationLayer.AGENT, "report-gen", List.of(
                        EvalCase.agent("prompt-case", "生成客户风险简报",
                                List.of("确定性模型桩"), Set.of())), "v1");
        RegressionMapping agentMapping = triggerService.registerMapping(DEMO_TENANT, ChangeType.PROMPT,
                EvaluationLayer.AGENT, "report-gen", agentDataset.datasetId(), 1);
        assertTrue(agentMapping.enabled());

        String agentChangeId = "chg-prompt-wiring-" + suffix;
        eventBus.publish(ChangePublishedEvent.of(DEMO_TENANT, agentChangeId, ChangeType.PROMPT,
                "report-gen", "系统提示词更新").toDomainEvent());
        List<EvalTask> agentTasks = taskService.tasksForChange(DEMO_TENANT, agentChangeId);
        assertEquals(1, agentTasks.size(), "提示词变更应自动创建关联的 Agent 回归任务");
        EvalTask agentTask = agentTasks.get(0);
        assertEquals(EvaluationLayer.AGENT, agentTask.layer());
        assertEquals("report-gen", agentTask.agentId());
        assertEquals(EvalTrigger.CHANGE_REGRESSION, agentTask.trigger());
        assertEquals(1, agentTask.datasetVersion());
        EvalTask agentDone = dispatcher.awaitTask(DEMO_TENANT, agentTask.taskId(), Duration.ofSeconds(15));
        assertEquals(EvalTaskStatus.COMPLETED, agentDone.status(), "异步回归任务应执行完成");
        EvaluationReport agentReport = taskService.reportForTask(DEMO_TENANT, agentTask.taskId());
        assertEquals(agentChangeId, agentReport.changeId());
        assertTrue(agentReport.passed());
        assertTrue(agentReport.caseResults().get(0).actual().get("conclusion").toString().contains("确定性模型桩"));

        // RAG 配置变更触发 RAG 回归：知识库无对应证据导致召回为 0 → 门禁阻断发布且不建基线
        EvalDataset ragDataset = datasetService.createDataset(DEMO_TENANT, "检索回归装配集-" + suffix, "",
                EvaluationLayer.RAG, null, List.of(
                        EvalCase.rag("rag-wiring-case", "差旅报销标准",
                                Set.of("vec:missing-evidence"), List.of("差旅"))), "v1");
        triggerService.registerMapping(DEMO_TENANT, ChangeType.RAG_CONFIG,
                EvaluationLayer.RAG, null, ragDataset.datasetId(), null);
        String ragChangeId = "chg-rag-wiring-" + suffix;
        eventBus.publish(ChangePublishedEvent.of(DEMO_TENANT, ragChangeId, ChangeType.RAG_CONFIG,
                null, "召回参数调整").toDomainEvent());
        List<EvalTask> ragTasks = taskService.tasksForChange(DEMO_TENANT, ragChangeId);
        assertEquals(1, ragTasks.size(), "RAG 配置变更应自动创建关联的 RAG 回归任务");
        EvalTask ragDone = dispatcher.awaitTask(DEMO_TENANT, ragTasks.get(0).taskId(), Duration.ofSeconds(15));
        assertEquals(EvalTaskStatus.COMPLETED, ragDone.status());
        EvaluationReport ragReport = taskService.reportForTask(DEMO_TENANT, ragTasks.get(0).taskId());
        assertFalse(ragReport.passed());
        assertTrue(ragReport.blocksRelease());
        assertFalse(ragReport.baselineUpdated());
        assertTrue(ragReport.conclusion().contains("阻断发布"));
        assertEquals(List.of("rag-wiring-case"), ragReport.failedCaseIds());
        assertTrue(taskService.isReleaseBlocked(DEMO_TENANT, ragChangeId));
        assertEquals(1, taskService.reportsForChange(DEMO_TENANT, ragChangeId).size());
        assertTrue(taskService.findBaseline(DEMO_TENANT, EvaluationLayer.RAG, ragDataset.datasetId(), null)
                .isEmpty());

        dispatcher.awaitIdle(Duration.ofSeconds(15));
        assertTrue(dispatcher.processedCount() >= 2);
        EvaluationHistory ragHistory = historyService.query(DEMO_TENANT, EvaluationLayer.RAG,
                null, ragDataset.datasetId(), null, null);
        assertEquals(List.of(ragTasks.get(0).taskId()),
                ragHistory.tasks().stream().map(EvalTask::taskId).toList());
        assertEquals(1, ragHistory.trends().get(EvaluationMetricNames.RAG_RECALL_ACCURACY).size());
        assertEquals(0.0d,
                ragHistory.trends().get(EvaluationMetricNames.RAG_RECALL_ACCURACY).get(0).value(), 1e-9);
    }

    private static String uniqueSuffix() {
        return UUID.randomUUID().toString().replace("-", "").substring(0, 8);
    }
}
