package com.jn.harness.evaluation.service;

import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.error.HarnessException;
import com.jn.harness.common.event.EventBus;
import com.jn.harness.evaluation.dataset.EvaluationDatasetService;
import com.jn.harness.evaluation.model.ChangePublishedEvent;
import com.jn.harness.evaluation.model.ChangeType;
import com.jn.harness.evaluation.model.EvalDataset;
import com.jn.harness.evaluation.model.EvalTask;
import com.jn.harness.evaluation.model.EvalTrigger;
import com.jn.harness.evaluation.model.EvaluationLayer;
import com.jn.harness.evaluation.model.RegressionMapping;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 回归触发器：订阅变更发布事件，按映射将 RAG 配置变更触发 RAG 层回归、
 * 提示词/工具/模型路由变更触发对应 Agent 的 Agent 层回归，
 * 创建的回归任务关联变更标识并提交本地异步队列执行。
 */
public class RegressionTriggerService {

    private static final Logger log = LoggerFactory.getLogger(RegressionTriggerService.class);

    private final EvaluationDatasetService datasetService;
    private final EvaluationTaskService taskService;
    private final EvaluationTaskDispatcher dispatcher;
    private final Map<String, RegressionMapping> mappings = new LinkedHashMap<>();

    public RegressionTriggerService(EvaluationDatasetService datasetService,
                                    EvaluationTaskService taskService) {
        this(datasetService, taskService, null);
    }

    public RegressionTriggerService(EvaluationDatasetService datasetService,
                                    EvaluationTaskService taskService,
                                    EvaluationTaskDispatcher dispatcher) {
        if (datasetService == null || taskService == null) {
            throw new IllegalArgumentException("datasetService 与 taskService 不能为空");
        }
        this.datasetService = datasetService;
        this.taskService = taskService;
        this.dispatcher = dispatcher;
    }

    /** 注册变更类型到回归目标数据集（与可选固定版本/Agent）的映射。 */
    public synchronized RegressionMapping registerMapping(String tenantId, ChangeType changeType,
                                                          EvaluationLayer layer, String targetAgentId,
                                                          String datasetId, Integer datasetVersion) {
        if (tenantId == null || tenantId.isBlank()) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "回归映射缺少租户标识",
                    Map.<String, Object>of("field", "tenantId"));
        }
        if (changeType == null) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "回归映射缺少变更类型",
                    Map.<String, Object>of("field", "changeType"));
        }
        if (layer == null) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "回归映射缺少评测层",
                    Map.<String, Object>of("field", "layer"));
        }
        if (changeType.layer() != layer) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "变更类型与评测层不匹配",
                    Map.<String, Object>of("changeType", changeType.name(),
                            "expectedLayer", changeType.layer().name(), "layer", layer.name()));
        }
        EvalDataset dataset = datasetService.getDataset(tenantId, datasetId);
        if (dataset.layer() != layer) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "评测数据集与评测层不匹配",
                    Map.<String, Object>of("datasetId", datasetId,
                            "datasetLayer", dataset.layer().name(), "layer", layer.name()));
        }
        if (datasetVersion != null) {
            datasetService.getVersion(tenantId, datasetId, datasetVersion);
        }
        String resolvedAgentId = targetAgentId == null || targetAgentId.isBlank() ? null : targetAgentId;
        if (layer == EvaluationLayer.RAG && resolvedAgentId != null) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "RAG 回归映射不支持指定 Agent",
                    Map.<String, Object>of("field", "targetAgentId"));
        }
        String mappingId = "eval-map-" + UUID.randomUUID();
        RegressionMapping mapping = new RegressionMapping(mappingId, tenantId, changeType, layer,
                resolvedAgentId, datasetId, datasetVersion, true);
        mappings.put(mappingId, mapping);
        return mapping;
    }

    public synchronized List<RegressionMapping> mappings(String tenantId) {
        if (tenantId == null || tenantId.isBlank()) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "回归映射查询缺少租户标识",
                    Map.<String, Object>of("field", "tenantId"));
        }
        return mappings.values().stream()
                .filter(mapping -> mapping.tenantId().equals(tenantId))
                .toList();
    }

    public synchronized RegressionMapping setMappingEnabled(String tenantId, String mappingId, boolean enabled) {
        if (tenantId == null || tenantId.isBlank()) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "回归映射操作缺少租户标识",
                    Map.<String, Object>of("field", "tenantId"));
        }
        RegressionMapping mapping = mappings.get(mappingId);
        if (mapping == null) {
            throw new HarnessException(ErrorCode.NOT_FOUND, "回归触发映射不存在",
                    Map.<String, Object>of("mappingId", String.valueOf(mappingId)));
        }
        if (!mapping.tenantId().equals(tenantId)) {
            throw new HarnessException(ErrorCode.FORBIDDEN, "无权操作其他租户的回归触发映射",
                    Map.<String, Object>of("tenantId", tenantId, "mappingId", mappingId));
        }
        RegressionMapping updated = mapping.withEnabled(enabled);
        mappings.put(mappingId, updated);
        return updated;
    }

    /** 订阅事件总线上的变更发布事件；订阅者异常被隔离不影响发布方。 */
    public void subscribe(EventBus eventBus) {
        if (eventBus == null) {
            throw new IllegalArgumentException("eventBus 不能为空");
        }
        eventBus.subscribe(ChangePublishedEvent.EVENT_TYPE, event -> {
            try {
                onChangePublished(ChangePublishedEvent.fromDomainEvent(event));
            } catch (RuntimeException ex) {
                log.warn("处理变更发布事件失败 eventId={} error={}", event.eventId(), ex.getMessage());
            }
        });
    }

    /**
     * 处理变更发布事件：优先按显式映射确定回归数据集与固定版本；
     * 无匹配映射时回退到租户下启用的同层数据集（Agent 层按事件 Agent 匹配）。
     */
    public List<EvalTask> onChangePublished(ChangePublishedEvent event) {
        if (event == null) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "变更发布事件为空",
                    Map.<String, Object>of("field", "event"));
        }
        EvaluationLayer layer = event.changeType().layer();
        if (layer == EvaluationLayer.AGENT && event.agentId() == null) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "Agent 层变更缺少 Agent 标识",
                    Map.<String, Object>of("field", "agentId", "changeId", event.changeId()));
        }
        List<RegressionMapping> configured;
        List<RegressionMapping> matched;
        synchronized (this) {
            configured = mappings.values().stream()
                    .filter(mapping -> mapping.tenantId().equals(event.tenantId()))
                    .filter(mapping -> mapping.changeType() == event.changeType())
                    .filter(mapping -> mapping.layer() == layer)
                    .toList();
            matched = configured.stream()
                    .filter(RegressionMapping::enabled)
                    .filter(mapping -> mapping.targetAgentId() == null
                            || mapping.targetAgentId().equals(event.agentId()))
                    .toList();
        }
        List<Target> targets = new ArrayList<>();
        if (!configured.isEmpty()) {
            for (RegressionMapping mapping : matched) {
                String effectiveAgentId = layer == EvaluationLayer.AGENT
                        ? (mapping.targetAgentId() != null ? mapping.targetAgentId() : event.agentId())
                        : null;
                targets.add(new Target(mapping.datasetId(), mapping.datasetVersion(), effectiveAgentId));
            }
        } else {
            // 未配置任何同类型映射时，回退到租户下启用的同层数据集
            List<EvalDataset> datasets = datasetService.listDatasets(event.tenantId()).stream()
                    .filter(EvalDataset::enabled)
                    .filter(dataset -> dataset.layer() == layer)
                    .filter(dataset -> layer != EvaluationLayer.AGENT || dataset.targetAgentId() == null
                            || dataset.targetAgentId().equals(event.agentId()))
                    .toList();
            for (EvalDataset dataset : datasets) {
                String effectiveAgentId = layer == EvaluationLayer.AGENT ? event.agentId() : null;
                targets.add(new Target(dataset.datasetId(), null, effectiveAgentId));
            }
        }
        List<EvalTask> created = new ArrayList<>();
        for (Target target : targets) {
            EvalTask task;
            try {
                task = taskService.createTask(event.tenantId(), layer, target.datasetId(),
                        target.datasetVersion(), target.agentId(), event.changeId(),
                        EvalTrigger.CHANGE_REGRESSION);
            } catch (HarnessException ex) {
                if (ex.errorCode() == ErrorCode.CONFLICT) {
                    log.info("跳过停用数据集的回归评测 tenantId={} datasetId={} changeId={}",
                            event.tenantId(), target.datasetId(), event.changeId());
                    continue;
                }
                throw ex;
            }
            created.add(task);
            if (dispatcher != null) {
                dispatcher.submit(task.taskId());
            }
        }
        return created;
    }

    private record Target(String datasetId, Integer datasetVersion, String agentId) {
    }
}
