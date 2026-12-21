package com.jn.harness.evaluation.model;

import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.error.HarnessException;

import java.util.Map;

/** 评测任务历史查询过滤条件：按租户、评测层、Agent、数据集与时间范围筛选。 */
public record EvaluationQueryFilter(
        String tenantId,
        EvaluationLayer layer,
        String agentId,
        String datasetId,
        Long fromMillis,
        Long toMillis) {

    public EvaluationQueryFilter {
        if (tenantId == null || tenantId.isBlank()) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "评测查询缺少租户标识",
                    Map.<String, Object>of("field", "tenantId"));
        }
        agentId = agentId == null || agentId.isBlank() ? null : agentId;
        datasetId = datasetId == null || datasetId.isBlank() ? null : datasetId;
        if (fromMillis != null && toMillis != null && fromMillis > toMillis) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "评测查询时间范围非法",
                    Map.<String, Object>of("field", "fromMillis"));
        }
    }

    public static EvaluationQueryFilter forTenant(String tenantId) {
        return new EvaluationQueryFilter(tenantId, null, null, null, null, null);
    }

    public static EvaluationQueryFilter forLayer(String tenantId, EvaluationLayer layer) {
        return new EvaluationQueryFilter(tenantId, layer, null, null, null, null);
    }

    public EvaluationQueryFilter forAgent(String agentId) {
        return new EvaluationQueryFilter(tenantId, layer, agentId, datasetId, fromMillis, toMillis);
    }

    public EvaluationQueryFilter forDataset(String datasetId) {
        return new EvaluationQueryFilter(tenantId, layer, agentId, datasetId, fromMillis, toMillis);
    }

    public EvaluationQueryFilter between(Long from, Long to) {
        return new EvaluationQueryFilter(tenantId, layer, agentId, datasetId, from, to);
    }
}
