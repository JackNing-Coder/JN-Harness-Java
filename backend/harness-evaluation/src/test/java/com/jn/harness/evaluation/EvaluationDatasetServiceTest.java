package com.jn.harness.evaluation;

import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.error.HarnessException;
import com.jn.harness.evaluation.dataset.EvaluationDatasetService;
import com.jn.harness.evaluation.evaluator.RagEvaluator;
import com.jn.harness.evaluation.model.CaseMetricResult;
import com.jn.harness.evaluation.model.DatasetStatus;
import com.jn.harness.evaluation.model.DatasetVersion;
import com.jn.harness.evaluation.model.EvalCase;
import com.jn.harness.evaluation.model.EvalDataset;
import com.jn.harness.evaluation.model.EvalTask;
import com.jn.harness.evaluation.model.EvalTrigger;
import com.jn.harness.evaluation.model.EvaluationLayer;
import com.jn.harness.evaluation.model.EvaluationMetricNames;
import com.jn.harness.evaluation.model.EvaluationReport;
import com.jn.harness.evaluation.model.GatePolicy;
import com.jn.harness.evaluation.model.RetrievedContext;
import com.jn.harness.evaluation.port.RagRetriever;
import com.jn.harness.evaluation.service.EvaluationTaskService;
import com.jn.harness.evaluation.support.MutableClock;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 10.1 评测数据集与用例版本化管理：创建、更新、启停、查询与评测任务固定版本重跑复现。 */
class EvaluationDatasetServiceTest {

    @Test
    void createUpdateQueryAndVersionSnapshotsStayImmutable() {
        MutableClock clock = MutableClock.at(1_700_000_000_000L);
        EvaluationDatasetService service = new EvaluationDatasetService(clock);
        EvalDataset dataset = service.createDataset("tenant-a", "政策问答数据集", "RAG 评测集",
                EvaluationLayer.RAG, null, List.of(
                        EvalCase.rag("case-1", "差旅报销标准", Set.of("policy-a"), List.of("差旅")),
                        EvalCase.rag("case-2", "年假申请", Set.of("policy-b"), List.of("年假"))), "初始版本");

        assertTrue(dataset.datasetId().startsWith("eval-ds-"));
        assertEquals(1, dataset.latestVersion());
        assertEquals(DatasetStatus.ENABLED, dataset.status());
        assertTrue(dataset.enabled());
        assertEquals(1, service.listDatasets("tenant-a").size());
        assertTrue(service.listDatasets("tenant-b").isEmpty());
        DatasetVersion v1 = service.getVersion("tenant-a", dataset.datasetId(), 1);
        assertEquals(List.of("case-1", "case-2"), v1.cases().stream().map(EvalCase::caseId).toList());
        assertEquals("初始版本", v1.note());
        assertEquals(1_700_000_000_000L, v1.createdAtMillis());

        clock.advance(1000L);
        DatasetVersion v2 = service.updateCases("tenant-a", dataset.datasetId(), List.of(
                EvalCase.rag("case-1", "差旅报销标准（更新）", Set.of("policy-a"), List.of("差旅")),
                EvalCase.rag("case-2", "年假申请", Set.of("policy-b"), List.of("年假")),
                EvalCase.rag("case-3", "加班餐补", Set.of("policy-c"), List.of("餐补"))), "新增加班用例");
        assertEquals(2, v2.version());
        assertEquals(3, v2.cases().size());
        assertEquals("新增加班用例", v2.note());

        // 旧版本快照不可变
        DatasetVersion v1Again = service.getVersion("tenant-a", dataset.datasetId(), 1);
        assertEquals(2, v1Again.cases().size());
        assertEquals("差旅报销标准", v1Again.cases().get(0).input());
        assertEquals(2, service.getDataset("tenant-a", dataset.datasetId()).latestVersion());
        assertEquals(2, service.latestVersion("tenant-a", dataset.datasetId()).version());
        assertEquals(List.of(1, 2), service.listVersions("tenant-a", dataset.datasetId()).stream()
                .map(DatasetVersion::version).toList());

        DatasetVersion v3 = service.addOrUpdateCase("tenant-a", dataset.datasetId(),
                EvalCase.rag("case-2", "年假申请（更新）", Set.of("policy-b"), List.of("年假", "审批")), null);
        assertEquals(3, v3.version());
        assertEquals("年假申请（更新）", v3.findCase("case-2").orElseThrow().input());
        DatasetVersion v4 = service.addOrUpdateCase("tenant-a", dataset.datasetId(),
                EvalCase.rag("case-4", "差旅住宿上限", Set.of("policy-d"), List.of("住宿")), "新增住宿用例");
        assertEquals(4, v4.version());
        assertEquals(4, v4.cases().size());

        DatasetVersion v5 = service.setCaseEnabled("tenant-a", dataset.datasetId(), "case-4", false, null);
        assertEquals(5, v5.version());
        assertFalse(v5.findCase("case-4").orElseThrow().enabled());
        assertEquals(3, v5.enabledCases().size());
        assertEquals(5, service.setCaseEnabled("tenant-a", dataset.datasetId(), "case-4", false, null).version());
        DatasetVersion v6 = service.setCaseEnabled("tenant-a", dataset.datasetId(), "case-4", true, null);
        assertEquals(6, v6.version());
        assertTrue(v6.findCase("case-4").orElseThrow().enabled());
        assertEquals(6, service.getDataset("tenant-a", dataset.datasetId()).latestVersion());

        EvalDataset renamed = service.updateMetadata("tenant-a", dataset.datasetId(),
                "政策问答数据集V2", "描述更新", null);
        assertEquals("政策问答数据集V2", renamed.name());
        assertEquals("描述更新", renamed.description());
        assertEquals(6, renamed.latestVersion());

        EvalDataset disabled = service.disableDataset("tenant-a", dataset.datasetId());
        assertEquals(DatasetStatus.DISABLED, disabled.status());
        assertFalse(disabled.enabled());
        EvalDataset enabled = service.enableDataset("tenant-a", dataset.datasetId());
        assertEquals(DatasetStatus.ENABLED, enabled.status());
        assertTrue(enabled.enabled());
    }

    @Test
    void validationTenantIsolationAndNotFound() {
        EvaluationDatasetService service = new EvaluationDatasetService(MutableClock.at(1_700_000_000_000L));
        EvalDataset dataset = service.createDataset("tenant-a", "知识库评测", "", EvaluationLayer.RAG, null,
                List.of(EvalCase.rag("c1", "问题", Set.of("ev-1"), List.of())), null);

        assertErrorCode(ErrorCode.VALIDATION_ERROR,
                () -> service.createDataset("tenant-a", "空用例", "", EvaluationLayer.RAG, null, List.of(), null));
        assertErrorCode(ErrorCode.VALIDATION_ERROR,
                () -> service.createDataset("tenant-a", "重复用例", "", EvaluationLayer.RAG, null, List.of(
                        EvalCase.rag("c1", "问题1", Set.of("ev-1"), List.of()),
                        EvalCase.rag("c1", "问题2", Set.of("ev-2"), List.of())), null));
        assertErrorCode(ErrorCode.FORBIDDEN, () -> service.getDataset("tenant-b", dataset.datasetId()));
        assertErrorCode(ErrorCode.NOT_FOUND, () -> service.getDataset("tenant-a", "missing-ds"));
        assertErrorCode(ErrorCode.NOT_FOUND, () -> service.getVersion("tenant-a", dataset.datasetId(), 99));
        assertErrorCode(ErrorCode.NOT_FOUND,
                () -> service.setCaseEnabled("tenant-a", dataset.datasetId(), "missing-case", false, null));
        assertErrorCode(ErrorCode.VALIDATION_ERROR,
                () -> service.setCaseEnabled("tenant-a", dataset.datasetId(), " ", false, null));
        assertErrorCode(ErrorCode.VALIDATION_ERROR,
                () -> service.updateCases("tenant-a", dataset.datasetId(), List.of(), null));
        assertErrorCode(ErrorCode.VALIDATION_ERROR,
                () -> service.addOrUpdateCase("tenant-a", dataset.datasetId(), null, null));
        assertErrorCode(ErrorCode.VALIDATION_ERROR, () -> EvalCase.rag("c1", " ", Set.of("ev-1"), List.of()));
        assertErrorCode(ErrorCode.VALIDATION_ERROR, () -> EvalCase.rag(" ", "问题", Set.of("ev-1"), List.of()));
    }

    @Test
    void pinnedVersionRerunReproducesAfterDatasetUpdated() {
        MutableClock clock = MutableClock.at(1_700_000_000_000L);
        EvaluationDatasetService datasets = new EvaluationDatasetService(clock);
        RagRetriever retriever = (tenantId, query, topK) -> switch (query) {
            case "差旅报销标准" -> List.of(new RetrievedContext("policy-hotel", "差旅制度", "差旅报销标准与住宿上限", 0.95));
            case "年假申请" -> List.of(new RetrievedContext("policy-leave", "假期制度", "年假申请流程", 0.85));
            case "餐补标准" -> List.of(new RetrievedContext("policy-meal", "福利制度", "餐补标准说明", 0.8));
            default -> List.of(new RetrievedContext("policy-other", "其他", "其他内容", 0.4));
        };
        EvalDataset dataset = datasets.createDataset("tenant-a", "政策问答", "RAG 评测", EvaluationLayer.RAG, null,
                List.of(
                        EvalCase.rag("policy-hotel", "差旅报销标准", Set.of("policy-hotel"), List.of("差旅")),
                        EvalCase.rag("policy-leave", "年假申请", Set.of("policy-leave"), List.of("年假"))), "v1");
        EvaluationTaskService tasks = new EvaluationTaskService(datasets, new RagEvaluator(retriever), null,
                GatePolicy.defaults());

        EvalTask pinned = tasks.createTask("tenant-a", EvaluationLayer.RAG, dataset.datasetId(), 1,
                null, null, EvalTrigger.MANUAL);
        assertEquals(1, pinned.datasetVersion());
        EvaluationReport reportV1 = tasks.runTask("tenant-a", pinned.taskId());
        assertEquals(1, reportV1.datasetVersion());
        assertEquals(List.of("policy-hotel", "policy-leave"),
                reportV1.caseResults().stream().map(CaseMetricResult::caseId).toList());
        assertEquals(1.0d, reportV1.metrics().get(EvaluationMetricNames.RAG_RECALL_ACCURACY), 1e-9);
        assertTrue(reportV1.passed());
        assertTrue(reportV1.baselineUpdated());

        // 数据集更新为 v2（新增用例并在 v3 修改用例），原 v1 快照保持不变
        clock.advance(1000L);
        DatasetVersion v2 = datasets.updateCases("tenant-a", dataset.datasetId(), List.of(
                EvalCase.rag("policy-hotel", "差旅报销标准", Set.of("policy-hotel"), List.of("差旅")),
                EvalCase.rag("policy-leave", "年假申请", Set.of("policy-leave"), List.of("年假")),
                EvalCase.rag("policy-meal", "餐补标准", Set.of("policy-meal"), List.of("餐补"))), "v2 新增餐补");
        assertEquals(2, v2.version());
        clock.advance(1000L);
        datasets.setCaseEnabled("tenant-a", dataset.datasetId(), "policy-meal", false, "v3 停用餐补");

        // 显式引用固定版本 v1：即使最新版本已是 v3，仍使用 v1 用例且结果可复现
        EvalTask pinnedAgain = tasks.createTask("tenant-a", EvaluationLayer.RAG, dataset.datasetId(), 1,
                null, null, EvalTrigger.MANUAL);
        EvaluationReport reportPinAgain = tasks.runTask("tenant-a", pinnedAgain.taskId());
        assertEquals(1, reportPinAgain.datasetVersion());
        assertEquals(reportV1.caseResults().stream().map(CaseMetricResult::caseId).toList(),
                reportPinAgain.caseResults().stream().map(CaseMetricResult::caseId).toList());
        assertEquals(reportV1.metrics(), reportPinAgain.metrics());

        // 重跑历史任务沿用原固定版本 v1
        EvalTask rerun = tasks.rerunTask("tenant-a", pinned.taskId());
        assertNotEquals(pinned.taskId(), rerun.taskId());
        assertEquals(EvalTrigger.RERUN, rerun.trigger());
        assertEquals(1, rerun.datasetVersion());
        EvaluationReport reportRerun = tasks.runTask("tenant-a", rerun.taskId());
        assertEquals(1, reportRerun.datasetVersion());
        assertEquals(2, reportRerun.caseResults().size());
        assertEquals(reportV1.metrics(), reportRerun.metrics());
        for (int i = 0; i < reportRerun.caseResults().size(); i++) {
            CaseMetricResult expected = reportV1.caseResults().get(i);
            CaseMetricResult actual = reportRerun.caseResults().get(i);
            assertEquals(expected.caseId(), actual.caseId());
            assertEquals(expected.input(), actual.input());
            assertEquals(expected.expected(), actual.expected());
            assertEquals(expected.actual(), actual.actual());
            assertEquals(expected.metrics(), actual.metrics());
            assertEquals(expected.decisionBasis(), actual.decisionBasis());
        }

        assertErrorCode(ErrorCode.NOT_FOUND, () -> tasks.createTask("tenant-a", EvaluationLayer.RAG,
                dataset.datasetId(), 99, null, null, EvalTrigger.MANUAL));

        // 未指定版本时取当前最新版本 v3（启用的 v1 用例中 policy-meal 已停用）
        EvalTask latest = tasks.createManualTask("tenant-a", EvaluationLayer.RAG, dataset.datasetId(), null, null);
        assertEquals(3, latest.datasetVersion());

        // 停用数据集后拒绝新建任务，但历史任务重跑仍按固定版本复现
        datasets.disableDataset("tenant-a", dataset.datasetId());
        assertErrorCode(ErrorCode.CONFLICT, () -> tasks.createManualTask("tenant-a", EvaluationLayer.RAG,
                dataset.datasetId(), null, null));
        EvalTask rerunAfterDisable = tasks.rerunTask("tenant-a", pinned.taskId());
        EvaluationReport reportAfterDisable = tasks.runTask("tenant-a", rerunAfterDisable.taskId());
        assertEquals(1, reportAfterDisable.datasetVersion());
        assertEquals(reportV1.metrics(), reportAfterDisable.metrics());
        assertNotNull(reportAfterDisable.reportId());
    }

    private static void assertErrorCode(ErrorCode expected, Executable executable) {
        HarnessException ex = assertThrows(HarnessException.class, executable);
        assertEquals(expected, ex.errorCode());
    }
}
