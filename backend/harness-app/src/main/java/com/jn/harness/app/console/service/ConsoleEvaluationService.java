package com.jn.harness.app.console.service;

import com.jn.harness.app.console.dto.ConsoleListDto;
import com.jn.harness.app.console.dto.EvaluationBaselineDto;
import com.jn.harness.app.console.dto.EvaluationCaseRequest;
import com.jn.harness.app.console.dto.EvaluationChangeDto;
import com.jn.harness.app.console.dto.EvaluationDatasetCreateRequest;
import com.jn.harness.app.console.dto.EvaluationDatasetDto;
import com.jn.harness.app.console.dto.EvaluationGateDto;
import com.jn.harness.app.console.dto.EvaluationOverviewDto;
import com.jn.harness.app.console.dto.EvaluationReportDto;
import com.jn.harness.app.console.dto.EvaluationTaskCreateRequest;
import com.jn.harness.app.console.dto.EvaluationTaskDto;
import com.jn.harness.app.console.dto.EvaluationTrendsDto;
import com.jn.harness.app.console.dto.MetricPointDto;
import com.jn.harness.app.console.dto.RegressionMappingCreateRequest;
import com.jn.harness.app.console.dto.RegressionMappingDto;
import com.jn.harness.app.console.dto.RegressionTriggerRequest;
import com.jn.harness.app.console.dto.RegressionTriggerResultDto;
import com.jn.harness.app.console.web.ConsoleRequestContext;
import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.error.HarnessException;
import com.jn.harness.common.event.EventBus;
import com.jn.harness.evaluation.dataset.EvaluationDatasetService;
import com.jn.harness.evaluation.model.ChangePublishedEvent;
import com.jn.harness.evaluation.model.ChangeType;
import com.jn.harness.evaluation.model.DatasetVersion;
import com.jn.harness.evaluation.model.EvalCase;
import com.jn.harness.evaluation.model.EvalDataset;
import com.jn.harness.evaluation.model.EvalTask;
import com.jn.harness.evaluation.model.EvalTaskStatus;
import com.jn.harness.evaluation.model.EvaluationHistory;
import com.jn.harness.evaluation.model.EvaluationLayer;
import com.jn.harness.evaluation.model.EvaluationQueryFilter;
import com.jn.harness.evaluation.model.EvaluationReport;
import com.jn.harness.evaluation.model.MetricPoint;
import com.jn.harness.evaluation.model.RegressionMapping;
import com.jn.harness.evaluation.service.EvaluationHistoryService;
import com.jn.harness.evaluation.service.EvaluationTaskDispatcher;
import com.jn.harness.evaluation.service.EvaluationTaskService;
import com.jn.harness.evaluation.service.RegressionTriggerService;
import com.jn.harness.observability.audit.AuditService;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * 质量评测控制台服务：封装数据集版本化管理、手动评测任务提交与等待、报告与门禁查询、
 * 基线查询、历史趋势聚合与变更回归相关统计。
 * 所有查询以当前请求租户为边界；领域层跨租户 FORBIDDEN 统一映射为控制台 NOT_FOUND。
 */
@Service
public class ConsoleEvaluationService {

    private static final String CONSOLE_AGENT_ID = "console-evaluation";
    private static final Duration WAIT_TIMEOUT = Duration.ofSeconds(5);
    private static final Duration REGRESSION_WAIT_TIMEOUT = Duration.ofSeconds(10);
    private static final long REGRESSION_POLL_INTERVAL_MILLIS = 20L;

    private static final String ACTION_DATASET_CREATE = "evaluation.dataset.create";
    private static final String ACTION_TASK_CREATE = "evaluation.task.create";
    private static final String ACTION_TASK_RERUN = "evaluation.task.rerun";
    private static final String ACTION_MAPPING_CREATE = "evaluation.regression.mapping.create";
    private static final String ACTION_REGRESSION_TRIGGER = "evaluation.regression.trigger";

    private final EvaluationDatasetService datasetService;
    private final EvaluationTaskService taskService;
    private final EvaluationTaskDispatcher dispatcher;
    private final EvaluationHistoryService historyService;
    private final RegressionTriggerService regressionTriggerService;
    private final EventBus eventBus;
    private final AuditService auditService;

    public ConsoleEvaluationService(EvaluationDatasetService datasetService,
                                    EvaluationTaskService taskService,
                                    EvaluationTaskDispatcher dispatcher,
                                    EvaluationHistoryService historyService,
                                    RegressionTriggerService regressionTriggerService,
                                    EventBus eventBus,
                                    AuditService auditService) {
        this.datasetService = datasetService;
        this.taskService = taskService;
        this.dispatcher = dispatcher;
        this.historyService = historyService;
        this.regressionTriggerService = regressionTriggerService;
        this.eventBus = eventBus;
        this.auditService = auditService;
    }

    // ------------------------------------------------------------------ 概览

    public EvaluationOverviewDto overview(ConsoleRequestContext context) {
        String tenantId = context.tenantId();
        List<EvalDataset> datasets = datasetService.listDatasets(tenantId);
        int enabledCount = 0;
        for (EvalDataset dataset : datasets) {
            if (dataset.enabled()) {
                enabledCount++;
            }
        }
        List<EvalTask> tasks = taskService.queryTasks(EvaluationQueryFilter.forTenant(tenantId));
        Map<String, Integer> byLayer = new LinkedHashMap<>();
        for (EvaluationLayer layer : EvaluationLayer.values()) {
            byLayer.put(layer.name(), 0);
        }
        Map<String, Integer> byStatus = new LinkedHashMap<>();
        for (EvalTaskStatus status : EvalTaskStatus.values()) {
            byStatus.put(status.name(), 0);
        }
        for (EvalTask task : tasks) {
            if (task.layer() != null) {
                byLayer.merge(task.layer().name(), 1, Integer::sum);
            }
            if (task.status() != null) {
                byStatus.merge(task.status().name(), 1, Integer::sum);
            }
        }
        int mappingCount = regressionTriggerService.mappings(tenantId).size();
        return new EvaluationOverviewDto(tenantId, datasets.size(), enabledCount, tasks.size(),
                byLayer, byStatus, latestGate(tenantId, tasks), mappingCount);
    }

    private EvaluationGateDto latestGate(String tenantId, List<EvalTask> tasks) {
        EvaluationReport latest = null;
        for (EvalTask task : tasks) {
            if (!hasText(task.reportId())) {
                continue;
            }
            EvaluationReport report = taskService.report(tenantId, task.reportId());
            if (latest == null || report.generatedAtMillis() >= latest.generatedAtMillis()) {
                latest = report;
            }
        }
        return EvaluationGateDto.from(latest);
    }

    // ------------------------------------------------------------------ 数据集

    public ConsoleListDto<EvaluationDatasetDto> datasets(ConsoleRequestContext context) {
        List<EvalDataset> datasets = datasetService.listDatasets(context.tenantId());
        List<EvaluationDatasetDto> items = new ArrayList<>(datasets.size());
        for (EvalDataset dataset : datasets) {
            items.add(toDatasetDto(dataset));
        }
        return ConsoleListDto.of(items);
    }

    public EvaluationDatasetDto createDataset(ConsoleRequestContext context,
                                              EvaluationDatasetCreateRequest request) {
        if (request == null) {
            throw validation("request", "创建评测数据集请求不能为空");
        }
        EvaluationLayer layer = parseLayer(request.layer(), "layer");
        List<EvalCase> cases = toEvalCases(request.cases());
        EvalDataset created = datasetService.createDataset(context.tenantId(), request.name(),
                request.description(), layer, request.targetAgentId(), cases, request.note());
        EvaluationDatasetDto dto = toDatasetDto(created);
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("action", ACTION_DATASET_CREATE);
        detail.put("datasetId", dto.datasetId());
        detail.put("layer", dto.layer());
        detail.put("latestVersion", dto.latestVersion());
        detail.put("caseCount", dto.caseCount());
        context.audit(auditService, "console-eval-dataset-" + dto.datasetId(), CONSOLE_AGENT_ID,
                "控制台创建评测数据集: " + dto.name(), detail);
        return dto;
    }

    private EvaluationDatasetDto toDatasetDto(EvalDataset dataset) {
        DatasetVersion latest = datasetService.latestVersion(dataset.tenantId(), dataset.datasetId());
        return EvaluationDatasetDto.from(dataset, latest);
    }

    private static List<EvalCase> toEvalCases(List<EvaluationCaseRequest> requests) {
        if (requests == null) {
            return null;
        }
        List<EvalCase> cases = new ArrayList<>(requests.size());
        for (EvaluationCaseRequest item : requests) {
            if (item == null) {
                throw validation("cases", "评测用例不能为空");
            }
            cases.add(new EvalCase(
                    item.caseId(),
                    item.input(),
                    toElementSet(item.expectedEvidenceIds()),
                    toElementList(item.expectedKeywords()),
                    toElementSet(item.expectedTools()),
                    item.enabled() == null || item.enabled()));
        }
        return cases;
    }

    private static Set<String> toElementSet(List<String> values) {
        if (values == null || values.isEmpty()) {
            return Set.of();
        }
        Set<String> result = new LinkedHashSet<>();
        for (String value : values) {
            if (value == null) {
                throw validation("cases", "评测用例期望依据不能包含空值");
            }
            result.add(value);
        }
        return result;
    }

    private static List<String> toElementList(List<String> values) {
        if (values == null || values.isEmpty()) {
            return List.of();
        }
        List<String> result = new ArrayList<>(values.size());
        for (String value : values) {
            if (value == null) {
                throw validation("cases", "评测用例期望关键词不能包含空值");
            }
            result.add(value);
        }
        return result;
    }

    // ------------------------------------------------------------------ 任务与报告

    public ConsoleListDto<EvaluationTaskDto> tasks(ConsoleRequestContext context, String layerRaw,
                                                   String datasetId, String agentId) {
        EvaluationQueryFilter filter = new EvaluationQueryFilter(context.tenantId(),
                parseLayerNullable(layerRaw, "layer"), blankToNull(agentId), blankToNull(datasetId), null, null);
        List<EvaluationTaskDto> items = taskService.queryTasks(filter).stream()
                .map(EvaluationTaskDto::from)
                .toList();
        return ConsoleListDto.of(items);
    }

    public EvaluationTaskDto createTask(ConsoleRequestContext context, EvaluationTaskCreateRequest request) {
        if (request == null) {
            throw validation("request", "创建评测任务请求不能为空");
        }
        EvaluationLayer layer = parseLayer(request.layer(), "layer");
        String datasetId = requireText(request.datasetId(), "datasetId", "评测任务缺少数据集标识");
        EvalTask task;
        try {
            task = taskService.createManualTask(context.tenantId(), layer, datasetId,
                    request.datasetVersion(), blankToNull(request.agentId()));
        } catch (HarnessException ex) {
            throw translateForbidden(ex, "评测数据集", datasetId);
        }
        EvalTask result = submitAndAwait(context.tenantId(), task);
        auditTask(context, ACTION_TASK_CREATE, "控制台手动创建评测任务", result);
        return EvaluationTaskDto.from(result);
    }

    public EvaluationTaskDto task(ConsoleRequestContext context, String taskId) {
        return EvaluationTaskDto.from(requireTask(context, taskId));
    }

    public EvaluationReportDto report(ConsoleRequestContext context, String taskId) {
        EvalTask task = requireTask(context, taskId);
        return EvaluationReportDto.from(taskService.reportForTask(context.tenantId(), task.taskId()));
    }

    public EvaluationTaskDto rerunTask(ConsoleRequestContext context, String taskId) {
        String normalized = requireText(taskId, "taskId", "评测任务标识不能为空");
        EvalTask rerun;
        try {
            rerun = taskService.rerunTask(context.tenantId(), normalized);
        } catch (HarnessException ex) {
            throw translateForbidden(ex, "评测任务", normalized);
        }
        EvalTask result = submitAndAwait(context.tenantId(), rerun);
        auditTask(context, ACTION_TASK_RERUN, "控制台重跑评测任务", result);
        return EvaluationTaskDto.from(result);
    }

    private EvalTask submitAndAwait(String tenantId, EvalTask task) {
        dispatcher.submit(task.taskId());
        try {
            return dispatcher.awaitTask(tenantId, task.taskId(), WAIT_TIMEOUT);
        } catch (HarnessException ex) {
            if (ex.errorCode() == ErrorCode.TIMEOUT) {
                return taskService.findTask(tenantId, task.taskId());
            }
            throw ex;
        }
    }

    private void auditTask(ConsoleRequestContext context, String action, String summary, EvalTask task) {
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("action", action);
        detail.put("taskId", task.taskId());
        if (task.layer() != null) {
            detail.put("layer", task.layer().name());
        }
        detail.put("datasetId", task.datasetId());
        detail.put("datasetVersion", task.datasetVersion());
        if (task.agentId() != null) {
            detail.put("agentId", task.agentId());
        }
        if (task.trigger() != null) {
            detail.put("trigger", task.trigger().name());
        }
        if (task.status() != null) {
            detail.put("status", task.status().name());
        }
        if (task.reportId() != null) {
            detail.put("reportId", task.reportId());
        }
        context.audit(auditService, "console-eval-task-" + task.taskId(), CONSOLE_AGENT_ID,
                summary + ": " + task.taskId(), detail);
    }

    // ------------------------------------------------------------------ 基线与趋势

    public EvaluationBaselineDto baseline(ConsoleRequestContext context, String layerRaw,
                                          String datasetIdRaw, String agentIdRaw) {
        EvaluationLayer layer = parseLayer(requireText(layerRaw, "layer", "基线查询缺少评测层"), "layer");
        String datasetId = requireText(datasetIdRaw, "datasetId", "基线查询缺少数据集标识");
        String agentId = blankToNull(agentIdRaw);
        return taskService.findBaseline(context.tenantId(), layer, datasetId, agentId)
                .map(EvaluationBaselineDto::from)
                .orElseThrow(() -> ConsoleRequestContext.notFound("评测基线", datasetId));
    }

    public EvaluationTrendsDto trends(ConsoleRequestContext context, String layerRaw,
                                      String agentId, String datasetId) {
        EvaluationQueryFilter filter = new EvaluationQueryFilter(context.tenantId(),
                parseLayerNullable(layerRaw, "layer"), blankToNull(agentId), blankToNull(datasetId), null, null);
        EvaluationHistory history = historyService.query(filter);
        List<EvaluationTaskDto> taskDtos = history.tasks().stream().map(EvaluationTaskDto::from).toList();
        Map<String, List<MetricPointDto>> trends = new LinkedHashMap<>();
        history.trends().forEach((metric, points) -> {
            List<MetricPointDto> dtos = new ArrayList<>(points.size());
            for (MetricPoint point : points) {
                dtos.add(MetricPointDto.from(point));
            }
            dtos.sort(Comparator.comparingLong(MetricPointDto::timestampMillis));
            trends.put(metric, dtos);
        });
        return new EvaluationTrendsDto(taskDtos, trends);
    }

    // ------------------------------------------------------------------ 回归映射与变更触发

    public ConsoleListDto<RegressionMappingDto> mappings(ConsoleRequestContext context) {
        List<RegressionMappingDto> items = regressionTriggerService.mappings(context.tenantId()).stream()
                .map(RegressionMappingDto::from)
                .toList();
        return ConsoleListDto.of(items);
    }

    public RegressionMappingDto registerMapping(ConsoleRequestContext context,
                                                RegressionMappingCreateRequest request) {
        if (request == null) {
            throw validation("request", "注册回归映射请求不能为空");
        }
        ChangeType changeType = parseChangeType(request.changeType(), "changeType");
        EvaluationLayer layer = parseLayer(request.layer(), "layer");
        String datasetId = requireText(request.datasetId(), "datasetId", "回归映射缺少数据集标识");
        RegressionMapping mapping;
        try {
            mapping = regressionTriggerService.registerMapping(context.tenantId(), changeType, layer,
                    blankToNull(request.targetAgentId()), datasetId, request.datasetVersion());
        } catch (HarnessException ex) {
            throw translateForbidden(ex, "评测数据集", datasetId);
        }
        RegressionMappingDto dto = RegressionMappingDto.from(mapping);
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("action", ACTION_MAPPING_CREATE);
        detail.put("mappingId", dto.mappingId());
        if (dto.changeType() != null) {
            detail.put("changeType", dto.changeType());
        }
        if (dto.layer() != null) {
            detail.put("layer", dto.layer());
        }
        if (dto.targetAgentId() != null) {
            detail.put("targetAgentId", dto.targetAgentId());
        }
        detail.put("datasetId", dto.datasetId());
        if (dto.datasetVersion() != null) {
            detail.put("datasetVersion", dto.datasetVersion());
        }
        detail.put("enabled", dto.enabled());
        context.audit(auditService, "console-eval-map-" + dto.mappingId(), CONSOLE_AGENT_ID,
                "控制台注册回归映射: " + dto.changeType() + " -> " + dto.layer(), detail);
        return dto;
    }

    public RegressionTriggerResultDto triggerRegression(ConsoleRequestContext context,
                                                        RegressionTriggerRequest request) {
        if (request == null) {
            throw validation("request", "触发变更回归请求不能为空");
        }
        String tenantId = context.tenantId();
        ChangeType changeType = parseChangeType(request.changeType(), "changeType");
        String agentId = blankToNull(request.agentId());
        if (changeType.layer() == EvaluationLayer.AGENT && agentId == null) {
            throw validation("agentId", "Agent 层变更触发回归需要提供 agentId");
        }
        String changeId = hasText(request.changeId())
                ? request.changeId().trim()
                : "console-change-" + UUID.randomUUID();
        String summary = hasText(request.summary()) ? request.summary().trim() : "控制台触发变更回归";
        ChangePublishedEvent event = ChangePublishedEvent.of(tenantId, changeId, changeType, agentId, summary);
        eventBus.publish(event.toDomainEvent());
        awaitChangeTasks(tenantId, changeId);
        List<EvalTask> tasks = taskService.tasksForChange(tenantId, changeId);
        List<EvaluationReport> reports = taskService.reportsForChange(tenantId, changeId);
        boolean releaseBlocked = taskService.isReleaseBlocked(tenantId, changeId);
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("action", ACTION_REGRESSION_TRIGGER);
        detail.put("changeId", changeId);
        detail.put("changeType", changeType.name());
        if (agentId != null) {
            detail.put("agentId", agentId);
        }
        detail.put("taskCount", tasks.size());
        detail.put("reportCount", reports.size());
        detail.put("releaseBlocked", releaseBlocked);
        context.audit(auditService, "console-eval-change-" + changeId, CONSOLE_AGENT_ID,
                "控制台触发变更回归: " + changeId, detail);
        return new RegressionTriggerResultDto(changeId, changeType.name(), agentId, summary,
                tasks.stream().map(EvaluationTaskDto::from).toList(),
                reports.stream().map(EvaluationReportDto::from).toList(),
                releaseBlocked);
    }

    private void awaitChangeTasks(String tenantId, String changeId) {
        long deadline = System.nanoTime() + REGRESSION_WAIT_TIMEOUT.toNanos();
        while (true) {
            boolean pending = false;
            for (EvalTask task : taskService.tasksForChange(tenantId, changeId)) {
                if (task.status() == null || !task.status().terminal()) {
                    pending = true;
                    break;
                }
            }
            if (!pending || System.nanoTime() >= deadline) {
                return;
            }
            try {
                Thread.sleep(REGRESSION_POLL_INTERVAL_MILLIS);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    public EvaluationChangeDto change(ConsoleRequestContext context, String changeId) {
        String normalized = requireText(changeId, "changeId", "变更标识不能为空");
        String tenantId = context.tenantId();
        List<EvaluationTaskDto> tasks = taskService.tasksForChange(tenantId, normalized).stream()
                .map(EvaluationTaskDto::from)
                .toList();
        List<EvaluationReportDto> reports = taskService.reportsForChange(tenantId, normalized).stream()
                .map(EvaluationReportDto::from)
                .toList();
        return new EvaluationChangeDto(tenantId, normalized, tasks, reports,
                taskService.isReleaseBlocked(tenantId, normalized));
    }

    // ------------------------------------------------------------------ 辅助方法

    private EvalTask requireTask(ConsoleRequestContext context, String taskId) {
        String normalized = requireText(taskId, "taskId", "评测任务标识不能为空");
        try {
            return taskService.findTask(context.tenantId(), normalized);
        } catch (HarnessException ex) {
            throw translateForbidden(ex, "评测任务", normalized);
        }
    }

    private static EvaluationLayer parseLayer(String raw, String field) {
        if (raw == null || raw.isBlank()) {
            throw validation(field, "评测层不能为空");
        }
        try {
            return EvaluationLayer.valueOf(raw.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException ex) {
            throw validation(field, "不支持的评测层: " + raw);
        }
    }

    private static ChangeType parseChangeType(String raw, String field) {
        if (raw == null || raw.isBlank()) {
            throw validation(field, "变更类型不能为空");
        }
        try {
            return ChangeType.valueOf(raw.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException ex) {
            throw validation(field, "不支持的变更类型: " + raw);
        }
    }

    private static EvaluationLayer parseLayerNullable(String raw, String field) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        return parseLayer(raw, field);
    }

    private static HarnessException translateForbidden(HarnessException ex, String resourceName, String resourceId) {
        if (ex.errorCode() == ErrorCode.FORBIDDEN) {
            return ConsoleRequestContext.notFound(resourceName, resourceId);
        }
        return ex;
    }

    private static boolean hasText(String value) {
        return value != null && !value.isBlank();
    }

    private static String requireText(String value, String field, String message) {
        if (value == null || value.isBlank()) {
            throw validation(field, message);
        }
        return value.trim();
    }

    private static String blankToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private static HarnessException validation(String field, String message) {
        return new HarnessException(ErrorCode.VALIDATION_ERROR, message, Map.<String, Object>of("field", field));
    }
}
