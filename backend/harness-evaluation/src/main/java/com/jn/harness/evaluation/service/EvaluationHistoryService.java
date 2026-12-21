package com.jn.harness.evaluation.service;

import com.jn.harness.evaluation.model.EvalTask;
import com.jn.harness.evaluation.model.EvalTaskStatus;
import com.jn.harness.evaluation.model.EvaluationHistory;
import com.jn.harness.evaluation.model.EvaluationLayer;
import com.jn.harness.evaluation.model.EvaluationQueryFilter;
import com.jn.harness.evaluation.model.MetricPoint;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 评测历史与趋势查询服务：按评测层、Agent、数据集与时间范围返回时间排序的任务列表，
 * 并聚合已完成任务的逐指标变化趋势（失败任务保留在列表中但不产生趋势点）。
 */
public class EvaluationHistoryService {

    private final EvaluationTaskService taskService;

    public EvaluationHistoryService(EvaluationTaskService taskService) {
        if (taskService == null) {
            throw new IllegalArgumentException("taskService 不能为空");
        }
        this.taskService = taskService;
    }

    public EvaluationHistory query(EvaluationQueryFilter filter) {
        List<EvalTask> tasks = taskService.queryTasks(filter);
        Map<String, List<MetricPoint>> trends = new LinkedHashMap<>();
        for (EvalTask task : tasks) {
            if (task.status() != EvalTaskStatus.COMPLETED || task.metrics().isEmpty()) {
                continue;
            }
            for (Map.Entry<String, Double> entry : task.metrics().entrySet()) {
                trends.computeIfAbsent(entry.getKey(), key -> new ArrayList<>())
                        .add(new MetricPoint(task.createdAtMillis(), task.taskId(), entry.getValue()));
            }
        }
        Map<String, List<MetricPoint>> ordered = new LinkedHashMap<>();
        trends.forEach((metric, points) -> ordered.put(metric, List.copyOf(points)));
        return new EvaluationHistory(tasks, ordered);
    }

    public EvaluationHistory query(String tenantId, EvaluationLayer layer, String agentId,
                                   String datasetId, Long fromMillis, Long toMillis) {
        return query(new EvaluationQueryFilter(tenantId, layer, agentId, datasetId, fromMillis, toMillis));
    }

    public EvaluationHistory historyForAgent(String tenantId, String agentId, Long fromMillis, Long toMillis) {
        return query(new EvaluationQueryFilter(tenantId, null, agentId, null, fromMillis, toMillis));
    }

    public EvaluationHistory historyForLayer(String tenantId, EvaluationLayer layer) {
        return query(new EvaluationQueryFilter(tenantId, layer, null, null, null, null));
    }
}
