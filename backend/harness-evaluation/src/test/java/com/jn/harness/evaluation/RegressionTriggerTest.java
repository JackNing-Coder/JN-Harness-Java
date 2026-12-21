package com.jn.harness.evaluation;

import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.error.HarnessException;
import com.jn.harness.common.event.DomainEvent;
import com.jn.harness.common.event.LocalEventBus;
import com.jn.harness.evaluation.dataset.EvaluationDatasetService;
import com.jn.harness.evaluation.evaluator.AgentEvaluator;
import com.jn.harness.evaluation.evaluator.RagEvaluator;
import com.jn.harness.evaluation.model.AgentExecutionResult;
import com.jn.harness.evaluation.model.ChangePublishedEvent;
import com.jn.harness.evaluation.model.ChangeType;
import com.jn.harness.evaluation.model.EvalCase;
import com.jn.harness.evaluation.model.EvalDataset;
import com.jn.harness.evaluation.model.EvalTask;
import com.jn.harness.evaluation.model.EvalTaskStatus;
import com.jn.harness.evaluation.model.EvalTrigger;
import com.jn.harness.evaluation.model.EvaluationLayer;
import com.jn.harness.evaluation.model.EvaluationReport;
import com.jn.harness.evaluation.model.GatePolicy;
import com.jn.harness.evaluation.model.RegressionMapping;
import com.jn.harness.evaluation.model.RetrievedContext;
import com.jn.harness.evaluation.port.AgentExecutionPort;
import com.jn.harness.evaluation.port.RagRetriever;
import com.jn.harness.evaluation.service.EvaluationTaskDispatcher;
import com.jn.harness.evaluation.service.EvaluationTaskService;
import com.jn.harness.evaluation.service.RegressionTriggerService;
import com.jn.harness.evaluation.support.MutableClock;
import com.jn.harness.infra.local.LocalQueueStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 10.4 变更发布事件与回归触发器映射：变更自动创建关联评测任务并经本地队列异步执行。 */
class RegressionTriggerTest {

    private static final RagRetriever RAG_RETRIEVER = (tenantId, query, topK) ->
            List.of(new RetrievedContext("policy-1", "制度", "差旅报销标准 制度内容", 0.9));

    private static final AgentExecutionPort AGENT_PORT = request -> AgentExecutionResult.success(
            "已完成报告，结论含关键要点", request.executionId(), request.traceId(), List.of("report_generate"));

    @Test
    void publishesRagAndAgentChangesTriggersMappedRegressionAndExecutesAsync() {
        MutableClock clock = MutableClock.at(1_700_000_000_000L);
        EvaluationDatasetService datasets = new EvaluationDatasetService(clock);
        EvalDataset ragDataset = datasets.createDataset("tenant-a", "政策回归集", "",
                EvaluationLayer.RAG, null, List.of(
                        EvalCase.rag("rag-1", "差旅报销标准", Set.of("policy-1"), List.of("报销"))), "v1");
        clock.advance(1000L);
        datasets.updateCases("tenant-a", ragDataset.datasetId(), List.of(
                EvalCase.rag("rag-1", "差旅报销标准", Set.of("policy-1"), List.of("报销")),
                EvalCase.rag("rag-2", "补充用例", Set.of("policy-1"), List.of("差旅"))), "v2");
        EvalDataset agentDataset = datasets.createDataset("tenant-a", "报告生成回归集", "",
                EvaluationLayer.AGENT, "report-gen", List.of(
                        EvalCase.agent("agent-1", "生成经营报告", List.of("关键要点"), Set.of("report_generate"))), "v1");

        LocalEventBus eventBus = new LocalEventBus();
        EvaluationTaskService tasks = new EvaluationTaskService(datasets, new RagEvaluator(RAG_RETRIEVER),
                new AgentEvaluator(AGENT_PORT), GatePolicy.defaults());
        LocalQueueStore queueStore = new LocalQueueStore();
        EvaluationTaskDispatcher dispatcher = new EvaluationTaskDispatcher(queueStore, tasks);
        RegressionTriggerService trigger = new RegressionTriggerService(datasets, tasks, dispatcher);
        try {
            trigger.subscribe(eventBus);
            RegressionMapping ragMapping = trigger.registerMapping("tenant-a", ChangeType.RAG_CONFIG,
                    EvaluationLayer.RAG, null, ragDataset.datasetId(), 1);
            RegressionMapping promptMapping = trigger.registerMapping("tenant-a", ChangeType.PROMPT,
                    EvaluationLayer.AGENT, "report-gen", agentDataset.datasetId(), null);
            assertEquals(2, trigger.mappings("tenant-a").size());
            assertEquals(ragMapping.mappingId(), trigger.mappings("tenant-a").get(0).mappingId());
            assertTrue(promptMapping.enabled());

            // RAG 配置变更 → 自动创建 RAG 回归并关联变更标识，固定映射版本 v1（而非最新 v2）
            eventBus.publish(ChangePublishedEvent.of("tenant-a", "chg-rag-1", ChangeType.RAG_CONFIG,
                    null, "切分策略调整").toDomainEvent());
            List<EvalTask> ragTasks = tasks.tasksForChange("tenant-a", "chg-rag-1");
            assertEquals(1, ragTasks.size());
            EvalTask ragTask = ragTasks.get(0);
            assertEquals(EvaluationLayer.RAG, ragTask.layer());
            assertEquals(ragDataset.datasetId(), ragTask.datasetId());
            assertEquals(1, ragTask.datasetVersion());
            assertEquals(EvalTrigger.CHANGE_REGRESSION, ragTask.trigger());
            assertEquals("chg-rag-1", ragTask.changeId());
            assertNull(ragTask.agentId());
            EvalTask ragDone = dispatcher.awaitTask("tenant-a", ragTask.taskId(), Duration.ofSeconds(5));
            assertEquals(EvalTaskStatus.COMPLETED, ragDone.status());
            assertNotNull(ragDone.reportId());
            assertNotNull(ragDone.durationMillis());
            EvaluationReport ragReport = tasks.reportForTask("tenant-a", ragDone.taskId());
            assertEquals("chg-rag-1", ragReport.changeId());
            assertEquals(1, ragReport.datasetVersion());
            assertEquals(1, ragReport.caseResults().size());
            assertEquals("rag-1", ragReport.caseResults().get(0).caseId());
            assertTrue(ragReport.passed());

            // 提示词变更 → 自动创建对应 Agent 的 Agent 层回归并关联变更标识
            eventBus.publish(ChangePublishedEvent.of("tenant-a", "chg-prompt-1", ChangeType.PROMPT,
                    "report-gen", "系统提示词调整").toDomainEvent());
            List<EvalTask> agentTasks = tasks.tasksForChange("tenant-a", "chg-prompt-1");
            assertEquals(1, agentTasks.size());
            EvalTask agentTask = agentTasks.get(0);
            assertEquals(EvaluationLayer.AGENT, agentTask.layer());
            assertEquals("report-gen", agentTask.agentId());
            assertEquals(agentDataset.datasetId(), agentTask.datasetId());
            assertEquals(1, agentTask.datasetVersion());
            assertEquals(EvalTrigger.CHANGE_REGRESSION, agentTask.trigger());
            EvalTask agentDone = dispatcher.awaitTask("tenant-a", agentTask.taskId(), Duration.ofSeconds(5));
            assertEquals(EvalTaskStatus.COMPLETED, agentDone.status());
            EvaluationReport agentReport = tasks.reportForTask("tenant-a", agentDone.taskId());
            assertEquals("chg-prompt-1", agentReport.changeId());
            assertEquals("report-gen", agentReport.agentId());
            assertEquals(1, agentReport.caseResults().size());
            assertTrue(agentReport.passed());

            // 未配置映射的模型路由变更 → 回退匹配租户启用的同层数据集（按 Agent 过滤）
            eventBus.publish(ChangePublishedEvent.of("tenant-a", "chg-model-1", ChangeType.MODEL_ROUTE,
                    "report-gen", "模型路由切换").toDomainEvent());
            List<EvalTask> modelTasks = tasks.tasksForChange("tenant-a", "chg-model-1");
            assertEquals(1, modelTasks.size());
            assertEquals(EvaluationLayer.AGENT, modelTasks.get(0).layer());
            assertEquals("report-gen", modelTasks.get(0).agentId());
            assertEquals(EvalTaskStatus.COMPLETED,
                    dispatcher.awaitTask("tenant-a", modelTasks.get(0).taskId(), Duration.ofSeconds(5)).status());

            // 其他 Agent 的模型路由变更不匹配目标 Agent 的数据集，不创建任务
            eventBus.publish(ChangePublishedEvent.of("tenant-a", "chg-model-2", ChangeType.MODEL_ROUTE,
                    "rag-chat", "其他模型路由").toDomainEvent());
            assertTrue(tasks.tasksForChange("tenant-a", "chg-model-2").isEmpty());

            // 工具定义变更通过显式映射触发对应 Agent 回归
            trigger.registerMapping("tenant-a", ChangeType.TOOL_DEFINITION, EvaluationLayer.AGENT,
                    "report-gen", agentDataset.datasetId(), 1);
            eventBus.publish(ChangePublishedEvent.of("tenant-a", "chg-tool-1", ChangeType.TOOL_DEFINITION,
                    "report-gen", "工具定义更新").toDomainEvent());
            List<EvalTask> toolTasks = tasks.tasksForChange("tenant-a", "chg-tool-1");
            assertEquals(1, toolTasks.size());
            assertEquals("report-gen", toolTasks.get(0).agentId());
            assertEquals(EvalTaskStatus.COMPLETED,
                    dispatcher.awaitTask("tenant-a", toolTasks.get(0).taskId(), Duration.ofSeconds(5)).status());

            // 映射停用后不再触发回归（即使数据集仍启用）
            trigger.setMappingEnabled("tenant-a", promptMapping.mappingId(), false);
            eventBus.publish(ChangePublishedEvent.of("tenant-a", "chg-prompt-2", ChangeType.PROMPT,
                    "report-gen", "提示词再次调整").toDomainEvent());
            assertTrue(tasks.tasksForChange("tenant-a", "chg-prompt-2").isEmpty());

            // 跨租户变更事件不触发本租户映射
            eventBus.publish(ChangePublishedEvent.of("tenant-b", "chg-rag-b", ChangeType.RAG_CONFIG,
                    null, "其他租户").toDomainEvent());
            assertTrue(tasks.tasksForChange("tenant-b", "chg-rag-b").isEmpty());

            dispatcher.awaitIdle(Duration.ofSeconds(5));
            assertTrue(dispatcher.processedCount() >= 4);
        } finally {
            dispatcher.close();
        }
    }

    @Test
    void validatesMappingsAndIsolatesInvalidEvents() {
        MutableClock clock = MutableClock.at(1_700_000_000_000L);
        EvaluationDatasetService datasets = new EvaluationDatasetService(clock);
        RagRetriever retriever = (tenantId, query, topK) -> List.of(new RetrievedContext("policy-1", "制度",
                "差旅报销标准 制度内容", 0.9));
        EvalDataset ragDataset = datasets.createDataset("tenant-a", "RAG 集", "", EvaluationLayer.RAG, null,
                List.of(EvalCase.rag("r1", "问题", Set.of("policy-1"), List.of())), null);
        EvalDataset agentDataset = datasets.createDataset("tenant-a", "Agent 集", "", EvaluationLayer.AGENT,
                "report-gen", List.of(EvalCase.agent("a1", "任务", List.of("结论"), Set.of())), null);
        EvaluationTaskService tasks = new EvaluationTaskService(datasets, new RagEvaluator(retriever),
                null, GatePolicy.defaults());
        RegressionTriggerService trigger = new RegressionTriggerService(datasets, tasks);

        assertErrorCode(ErrorCode.VALIDATION_ERROR, () -> trigger.registerMapping("tenant-a",
                ChangeType.PROMPT, EvaluationLayer.RAG, null, ragDataset.datasetId(), null));
        assertErrorCode(ErrorCode.VALIDATION_ERROR, () -> trigger.registerMapping("tenant-a",
                ChangeType.PROMPT, EvaluationLayer.AGENT, null, ragDataset.datasetId(), null));
        assertErrorCode(ErrorCode.VALIDATION_ERROR, () -> trigger.registerMapping("tenant-a",
                ChangeType.RAG_CONFIG, EvaluationLayer.RAG, "report-gen", ragDataset.datasetId(), null));
        assertErrorCode(ErrorCode.NOT_FOUND, () -> trigger.registerMapping("tenant-a",
                ChangeType.RAG_CONFIG, EvaluationLayer.RAG, null, ragDataset.datasetId(), 9));
        assertErrorCode(ErrorCode.NOT_FOUND, () -> trigger.registerMapping("tenant-a",
                ChangeType.RAG_CONFIG, EvaluationLayer.RAG, null, "missing-dataset", null));
        assertErrorCode(ErrorCode.FORBIDDEN, () -> trigger.registerMapping("tenant-b",
                ChangeType.RAG_CONFIG, EvaluationLayer.RAG, null, ragDataset.datasetId(), null));

        RegressionMapping mapping = trigger.registerMapping("tenant-a", ChangeType.RAG_CONFIG,
                EvaluationLayer.RAG, null, ragDataset.datasetId(), null);
        assertErrorCode(ErrorCode.NOT_FOUND, () -> trigger.setMappingEnabled("tenant-a", "missing-map", false));
        assertErrorCode(ErrorCode.FORBIDDEN, () -> trigger.setMappingEnabled("tenant-b", mapping.mappingId(), false));
        assertErrorCode(ErrorCode.VALIDATION_ERROR, () -> trigger.mappings(" "));

        // Agent 层变更缺少 Agent 标识时拒绝创建回归
        HarnessException ex = assertThrows(HarnessException.class, () ->
                trigger.onChangePublished(ChangePublishedEvent.of("tenant-a", "chg-no-agent",
                        ChangeType.PROMPT, null, "缺少 Agent")));
        assertEquals(ErrorCode.VALIDATION_ERROR, ex.errorCode());
        assertEquals("agentId", ex.detail("field").orElse(null));

        // 非法事件载荷被事件总线订阅者隔离，不影响发布方且不产生任务
        LocalEventBus bus = new LocalEventBus();
        trigger.subscribe(bus);
        bus.publish(DomainEvent.of(ChangePublishedEvent.EVENT_TYPE, "tenant-a", "trace",
                Map.of("changeId", "chg-bad", "changeType", "UNKNOWN")));
        assertTrue(tasks.tasksForChange("tenant-a", "chg-bad").isEmpty());

        // 未装配异步分发器时任务保持 PENDING 等待执行
        bus.publish(ChangePublishedEvent.of("tenant-a", "chg-ok", ChangeType.RAG_CONFIG,
                null, "正常变更").toDomainEvent());
        List<EvalTask> created = tasks.tasksForChange("tenant-a", "chg-ok");
        assertEquals(1, created.size());
        assertEquals(EvalTaskStatus.PENDING, created.get(0).status());
        assertEquals(EvalTrigger.CHANGE_REGRESSION, created.get(0).trigger());
        assertEquals("chg-ok", created.get(0).changeId());
        assertTrue(agentDataset.enabled());
    }

    private static void assertErrorCode(ErrorCode expected, Executable executable) {
        HarnessException ex = assertThrows(HarnessException.class, executable);
        assertEquals(expected, ex.errorCode());
    }
}
