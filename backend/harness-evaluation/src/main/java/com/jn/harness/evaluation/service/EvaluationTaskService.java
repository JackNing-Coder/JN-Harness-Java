package com.jn.harness.evaluation.service;

import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.error.HarnessException;
import com.jn.harness.evaluation.dataset.EvaluationDatasetService;
import com.jn.harness.evaluation.evaluator.AgentEvaluator;
import com.jn.harness.evaluation.evaluator.LayerEvaluator;
import com.jn.harness.evaluation.evaluator.RagEvaluator;
import com.jn.harness.evaluation.model.CaseMetricResult;
import com.jn.harness.evaluation.model.DatasetVersion;
import com.jn.harness.evaluation.model.EvalDataset;
import com.jn.harness.evaluation.model.EvalTask;
import com.jn.harness.evaluation.model.EvalTaskStatus;
import com.jn.harness.evaluation.model.EvalTrigger;
import com.jn.harness.evaluation.model.EvaluationBaseline;
import com.jn.harness.evaluation.model.EvaluationLayer;
import com.jn.harness.evaluation.model.EvaluationOutcome;
import com.jn.harness.evaluation.model.EvaluationQueryFilter;
import com.jn.harness.evaluation.model.EvaluationReport;
import com.jn.harness.evaluation.model.GatePolicy;

import java.time.Clock;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

/**
 * 评测任务服务：创建任务并固定数据集版本、执行评测、生成报告并与基线对比门禁、
 * 维护基线以及提供任务/报告/阻断状态查询。
 */
public class EvaluationTaskService {

    private final EvaluationDatasetService datasetService;
    private final Map<EvaluationLayer, LayerEvaluator> evaluators = new ConcurrentHashMap<>();
    private final GatePolicy gatePolicy;
    private final Clock clock;

    private final Map<String, EvalTask> tasks = new ConcurrentHashMap<>();
    private final Map<String, EvaluationReport> reports = new ConcurrentHashMap<>();
    private final Map<String, String> reportIdByTask = new ConcurrentHashMap<>();
    private final Map<String, EvaluationBaseline> baselines = new ConcurrentHashMap<>();
    private final Map<String, Object> taskLocks = new ConcurrentHashMap<>();

    public EvaluationTaskService(EvaluationDatasetService datasetService,
                                 List<LayerEvaluator> evaluators,
                                 GatePolicy gatePolicy,
                                 Clock clock) {
        if (datasetService == null) {
            throw new IllegalArgumentException("datasetService 不能为空");
        }
        this.datasetService = datasetService;
        if (evaluators != null) {
            for (LayerEvaluator evaluator : evaluators) {
                if (evaluator != null && evaluator.layer() != null) {
                    this.evaluators.put(evaluator.layer(), evaluator);
                }
            }
        }
        this.gatePolicy = gatePolicy == null ? GatePolicy.defaults() : gatePolicy;
        this.clock = clock == null ? Clock.systemUTC() : clock;
    }

    public EvaluationTaskService(EvaluationDatasetService datasetService,
                                 RagEvaluator ragEvaluator,
                                 AgentEvaluator agentEvaluator,
                                 GatePolicy gatePolicy) {
        this(datasetService,
                java.util.Arrays.asList(ragEvaluator, agentEvaluator).stream().filter(e -> e != null).toList(),
                gatePolicy, Clock.systemUTC());
    }

    /** 替换指定层的评测执行器（例如检索配置或模型路由变更后切换执行器）。 */
    public synchronized void registerEvaluator(LayerEvaluator evaluator) {
        if (evaluator == null || evaluator.layer() == null) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "评测执行器缺少评测层",
                    Map.<String, Object>of("field", "evaluator"));
        }
        this.evaluators.put(evaluator.layer(), evaluator);
    }

    /** 创建评测任务并固定引用的数据集版本（未指定版本时取最新版本）。 */
    public synchronized EvalTask createTask(String tenantId, EvaluationLayer layer, String datasetId,
                                           Integer datasetVersion, String agentId, String changeId,
                                           EvalTrigger trigger) {
        if (tenantId == null || tenantId.isBlank()) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "评测任务缺少租户标识",
                    Map.<String, Object>of("field", "tenantId"));
        }
        if (layer == null) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "评测任务缺少评测层",
                    Map.<String, Object>of("field", "layer"));
        }
        EvalDataset dataset = datasetService.getDataset(tenantId, datasetId);
        if (dataset.layer() != layer) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "评测数据集与评测层不匹配",
                    Map.<String, Object>of("datasetId", datasetId, "datasetLayer", dataset.layer().name(),
                            "layer", layer.name()));
        }
        if (!dataset.enabled()) {
            throw new HarnessException(ErrorCode.CONFLICT, "评测数据集已停用",
                    Map.<String, Object>of("datasetId", datasetId));
        }
        int resolvedVersion = datasetVersion == null ? dataset.latestVersion() : datasetVersion;
        DatasetVersion snapshot = datasetService.getVersion(tenantId, datasetId, resolvedVersion);
        if (snapshot.enabledCases().isEmpty()) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "评测数据集版本没有启用的用例",
                    Map.<String, Object>of("datasetId", datasetId, "version", resolvedVersion));
        }
        String resolvedAgentId = agentId == null || agentId.isBlank() ? dataset.targetAgentId() : agentId;
        if (layer == EvaluationLayer.AGENT && (resolvedAgentId == null || resolvedAgentId.isBlank())) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "Agent 评测任务缺少 Agent 标识",
                    Map.<String, Object>of("field", "agentId"));
        }
        if (layer == EvaluationLayer.RAG) {
            resolvedAgentId = null;
        }
        EvalTrigger effectiveTrigger = trigger == null ? EvalTrigger.MANUAL : trigger;
        String resolvedChangeId = changeId == null || changeId.isBlank() ? null : changeId;
        if (effectiveTrigger == EvalTrigger.CHANGE_REGRESSION && resolvedChangeId == null) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "变更回归评测任务缺少关联变更标识",
                    Map.<String, Object>of("field", "changeId"));
        }
        long now = clock.millis();
        String taskId = "eval-task-" + UUID.randomUUID();
        EvalTask task = EvalTask.pending(taskId, tenantId, layer, datasetId, resolvedVersion,
                resolvedAgentId, resolvedChangeId, effectiveTrigger, now);
        tasks.put(taskId, task);
        return task;
    }

    /** 手动创建评测任务。 */
    public EvalTask createManualTask(String tenantId, EvaluationLayer layer, String datasetId,
                                     Integer datasetVersion, String agentId) {
        return createTask(tenantId, layer, datasetId, datasetVersion, agentId, null, EvalTrigger.MANUAL);
    }

    /** 重跑历史任务：沿用原任务固定的数据集版本与 Agent，生成新的重跑任务。 */
    public synchronized EvalTask rerunTask(String tenantId, String taskId) {
        EvalTask original = findTask(tenantId, taskId);
        EvalDataset dataset = datasetService.getDataset(tenantId, original.datasetId());
        if (dataset.layer() != original.layer()) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "评测数据集与评测层不匹配",
                    Map.<String, Object>of("datasetId", original.datasetId(),
                            "datasetLayer", dataset.layer().name(), "layer", original.layer().name()));
        }
        DatasetVersion snapshot = datasetService.getVersion(tenantId, original.datasetId(),
                original.datasetVersion());
        if (snapshot.enabledCases().isEmpty()) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "评测数据集版本没有启用的用例",
                    Map.<String, Object>of("datasetId", original.datasetId(),
                            "version", original.datasetVersion()));
        }
        long now = clock.millis();
        String newTaskId = "eval-task-" + UUID.randomUUID();
        EvalTask task = EvalTask.pending(newTaskId, tenantId, original.layer(), original.datasetId(),
                original.datasetVersion(), original.agentId(), original.changeId(), EvalTrigger.RERUN, now);
        tasks.put(newTaskId, task);
        return task;
    }

    /**
     * 执行评测任务（幂等：终态任务直接返回）。评测异常时任务标记为 FAILED 并记录失败阶段与原因，
     * 不生成报告、不覆盖基线。
     */
    public EvalTask executeTask(String taskId) {
        if (taskId == null || taskId.isBlank()) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "评测任务缺少任务标识",
                    Map.<String, Object>of("field", "taskId"));
        }
        Object lock = taskLocks.computeIfAbsent(taskId, key -> new Object());
        synchronized (lock) {
            EvalTask task = tasks.get(taskId);
            if (task == null) {
                throw new HarnessException(ErrorCode.NOT_FOUND, "评测任务不存在",
                        Map.<String, Object>of("taskId", taskId));
            }
            if (task.status().terminal()) {
                return task;
            }
            long start = clock.millis();
            EvalTask running = task.withRunning(start);
            tasks.put(taskId, running);
            LayerEvaluator evaluator = evaluators.get(task.layer());
            if (evaluator == null) {
                long finished = clock.millis();
                String stage = task.layer().name() + "_EVALUATION";
                EvalTask failed = running.withFailed(stage, "缺少评测层执行器: " + task.layer().name(),
                        finished, Math.max(0L, finished - start));
                tasks.put(taskId, failed);
                return failed;
            }
            try {
                DatasetVersion snapshot = datasetService.getVersion(task.tenantId(), task.datasetId(),
                        task.datasetVersion());
                EvaluationOutcome outcome = evaluator.evaluate(task, snapshot);
                long finished = clock.millis();
                long duration = Math.max(0L, finished - start);
                EvaluationReport report = buildReport(task, outcome, finished);
                reports.put(report.reportId(), report);
                reportIdByTask.put(taskId, report.reportId());
                EvalTask completed = running.withCompleted(report.metrics(), report.reportId(), finished, duration);
                tasks.put(taskId, completed);
                return completed;
            } catch (RuntimeException ex) {
                long finished = clock.millis();
                long duration = Math.max(0L, finished - start);
                String stage = task.layer().name() + "_EVALUATION";
                String reason = ex.getMessage() == null || ex.getMessage().isBlank()
                        ? ex.getClass().getSimpleName() : ex.getMessage();
                EvalTask failed = running.withFailed(stage, reason, finished, duration);
                tasks.put(taskId, failed);
                return failed;
            }
        }
    }

    /** 同步执行评测任务并返回评测报告；任务失败时抛出异常并携带失败阶段与原因。 */
    public EvaluationReport runTask(String tenantId, String taskId) {
        EvalTask task = findTask(tenantId, taskId);
        EvalTask executed = executeTask(task.taskId());
        if (executed.status() != EvalTaskStatus.COMPLETED) {
            throw new HarnessException(ErrorCode.INTERNAL_ERROR,
                    "评测任务执行失败: " + (executed.failureReason() == null ? executed.status().name() : executed.failureReason()),
                    Map.<String, Object>of("taskId", taskId,
                            "failureStage", String.valueOf(executed.failureStage()),
                            "failureReason", String.valueOf(executed.failureReason())));
        }
        return reportForTask(tenantId, taskId);
    }

    public EvalTask findTask(String tenantId, String taskId) {
        if (tenantId == null || tenantId.isBlank()) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "评测任务查询缺少租户标识",
                    Map.<String, Object>of("field", "tenantId"));
        }
        if (taskId == null || taskId.isBlank()) {
            throw new HarnessException(ErrorCode.NOT_FOUND, "评测任务不存在",
                    Map.<String, Object>of("taskId", ""));
        }
        EvalTask task = tasks.get(taskId);
        if (task == null) {
            throw new HarnessException(ErrorCode.NOT_FOUND, "评测任务不存在",
                    Map.<String, Object>of("taskId", taskId));
        }
        if (!task.tenantId().equals(tenantId)) {
            throw new HarnessException(ErrorCode.FORBIDDEN, "无权访问其他租户的评测任务",
                    Map.<String, Object>of("tenantId", tenantId, "taskId", taskId));
        }
        return task;
    }

    public EvaluationReport report(String tenantId, String reportId) {
        if (tenantId == null || tenantId.isBlank()) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "评测报告查询缺少租户标识",
                    Map.<String, Object>of("field", "tenantId"));
        }
        if (reportId == null || reportId.isBlank()) {
            throw new HarnessException(ErrorCode.NOT_FOUND, "评测报告不存在",
                    Map.<String, Object>of("reportId", ""));
        }
        EvaluationReport report = reports.get(reportId);
        if (report == null) {
            throw new HarnessException(ErrorCode.NOT_FOUND, "评测报告不存在",
                    Map.<String, Object>of("reportId", reportId));
        }
        if (!report.tenantId().equals(tenantId)) {
            throw new HarnessException(ErrorCode.FORBIDDEN, "无权访问其他租户的评测报告",
                    Map.<String, Object>of("tenantId", tenantId, "reportId", reportId));
        }
        return report;
    }

    public EvaluationReport reportForTask(String tenantId, String taskId) {
        EvalTask task = findTask(tenantId, taskId);
        String reportId = reportIdByTask.get(task.taskId());
        if (reportId == null) {
            throw new HarnessException(ErrorCode.NOT_FOUND, "评测任务报告不存在",
                    Map.<String, Object>of("taskId", taskId));
        }
        return report(tenantId, reportId);
    }

    public Optional<EvaluationBaseline> findBaseline(String tenantId, EvaluationLayer layer,
                                                     String datasetId, String agentId) {
        return Optional.ofNullable(baselines.get(baselineKey(tenantId, layer, datasetId, agentId)));
    }

    /** 指定变更是否因评测报告门禁不通过而被阻断发布。 */
    public boolean isReleaseBlocked(String tenantId, String changeId) {
        if (tenantId == null || tenantId.isBlank()) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "发布阻断查询缺少租户标识",
                    Map.<String, Object>of("field", "tenantId"));
        }
        if (changeId == null || changeId.isBlank()) {
            return false;
        }
        return reports.values().stream()
                .anyMatch(report -> report.tenantId().equals(tenantId)
                        && changeId.equals(report.changeId()) && report.blocksRelease());
    }

    /** 查询某个变更关联的全部评测报告（按生成时间升序）。 */
    public List<EvaluationReport> reportsForChange(String tenantId, String changeId) {
        if (tenantId == null || tenantId.isBlank()) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "评测报告查询缺少租户标识",
                    Map.<String, Object>of("field", "tenantId"));
        }
        if (changeId == null || changeId.isBlank()) {
            return List.of();
        }
        return reports.values().stream()
                .filter(report -> report.tenantId().equals(tenantId) && changeId.equals(report.changeId()))
                .sorted(Comparator.comparingLong(EvaluationReport::generatedAtMillis)
                        .thenComparing(EvaluationReport::reportId))
                .toList();
    }

    /** 按过滤条件查询评测任务，结果按任务创建时间升序（同时间按任务标识排序）。 */
    public List<EvalTask> queryTasks(EvaluationQueryFilter filter) {
        if (filter == null) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "评测查询过滤条件为空",
                    Map.<String, Object>of("field", "filter"));
        }
        return tasks.values().stream()
                .filter(task -> task.tenantId().equals(filter.tenantId()))
                .filter(task -> filter.layer() == null || task.layer() == filter.layer())
                .filter(task -> filter.agentId() == null || filter.agentId().equals(task.agentId()))
                .filter(task -> filter.datasetId() == null || filter.datasetId().equals(task.datasetId()))
                .filter(task -> filter.fromMillis() == null || task.createdAtMillis() >= filter.fromMillis())
                .filter(task -> filter.toMillis() == null || task.createdAtMillis() <= filter.toMillis())
                .sorted(Comparator.comparingLong(EvalTask::createdAtMillis).thenComparing(EvalTask::taskId))
                .toList();
    }

    /** 查询关联指定变更的全部评测任务（按创建时间升序）。 */
    public List<EvalTask> tasksForChange(String tenantId, String changeId) {
        if (tenantId == null || tenantId.isBlank()) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "评测任务查询缺少租户标识",
                    Map.<String, Object>of("field", "tenantId"));
        }
        if (changeId == null || changeId.isBlank()) {
            return List.of();
        }
        return tasks.values().stream()
                .filter(task -> task.tenantId().equals(tenantId) && changeId.equals(task.changeId()))
                .sorted(Comparator.comparingLong(EvalTask::createdAtMillis).thenComparing(EvalTask::taskId))
                .toList();
    }

    private synchronized EvaluationReport buildReport(EvalTask task, EvaluationOutcome outcome, long now) {
        Map<String, Double> metrics = outcome.metrics();
        String key = baselineKey(task.tenantId(), task.layer(), task.datasetId(), task.agentId());
        EvaluationBaseline baseline = baselines.get(key);
        String baselineTaskId = baseline == null ? null : baseline.taskId();
        Map<String, Double> baselineMetrics = baseline == null ? Map.of() : baseline.metrics();
        Map<String, Double> deltas = new LinkedHashMap<>();
        if (baseline != null) {
            for (Map.Entry<String, Double> entry : metrics.entrySet()) {
                Double baseValue = baseline.metrics().get(entry.getKey());
                if (baseValue != null) {
                    deltas.put(entry.getKey(), entry.getValue() - baseValue);
                }
            }
        }
        Map<String, Double> failedThresholds = gatePolicy.failedThresholds(task.layer(), metrics);
        boolean passed = failedThresholds.isEmpty();
        boolean regressed = deltas.values().stream().anyMatch(delta -> delta < -1e-9d);
        boolean baselineUpdated = false;
        if (passed && !regressed && gatePolicy.updateBaselineOnPass()) {
            String baselineId = "eval-base-" + UUID.randomUUID();
            EvaluationBaseline newBaseline = new EvaluationBaseline(baselineId, task.tenantId(), task.layer(),
                    task.datasetId(), task.agentId(), task.datasetVersion(), task.taskId(), metrics, now);
            baselines.put(key, newBaseline);
            baselineUpdated = true;
        }
        List<String> failedCaseIds = outcome.caseResults().stream()
                .filter(result -> !result.passed())
                .map(CaseMetricResult::caseId)
                .toList();
        StringBuilder conclusion = new StringBuilder();
        if (passed) {
            conclusion.append("评测通过：关键指标满足门禁阈值");
            if (!deltas.isEmpty() && !regressed) {
                conclusion.append("，且未低于基线");
            }
        } else {
            conclusion.append("评测不通过：关键指标低于门禁阈值，阻断发布[");
            conclusion.append(failedThresholds.entrySet().stream()
                    .map(e -> e.getKey() + "<" + e.getValue())
                    .collect(Collectors.joining(", ")));
            conclusion.append("]");
        }
        if (baseline != null && regressed) {
            List<String> regressedMetrics = new ArrayList<>();
            deltas.forEach((metric, delta) -> {
                if (delta < -1e-9d) {
                    regressedMetrics.add(metric + "(差值 " + String.format(Locale.ROOT, "%.4f", delta) + ")");
                }
            });
            conclusion.append("；相对基线下降指标: ").append(String.join(", ", regressedMetrics));
            if (passed) {
                conclusion.append("；因指标低于基线未更新基线");
            }
        }
        if (baselineUpdated) {
            conclusion.append("；已更新基线");
        }
        if (!failedCaseIds.isEmpty()) {
            conclusion.append("；失败用例: ").append(String.join(",", failedCaseIds));
        }
        String reportId = "eval-report-" + UUID.randomUUID();
        return new EvaluationReport(reportId, task.taskId(), task.tenantId(), task.layer(), task.datasetId(),
                task.datasetVersion(), task.agentId(), task.changeId(), metrics, baselineTaskId, baselineMetrics,
                deltas, outcome.caseResults(), passed, !passed, baselineUpdated, conclusion.toString(), now);
    }

    private static String baselineKey(String tenantId, EvaluationLayer layer, String datasetId, String agentId) {
        return tenantId + "|" + layer.name() + "|" + datasetId + "|" + (agentId == null ? "" : agentId);
    }
}
