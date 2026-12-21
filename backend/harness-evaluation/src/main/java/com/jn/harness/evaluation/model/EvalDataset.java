package com.jn.harness.evaluation.model;

import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.error.HarnessException;

import java.util.Map;

/** 评测数据集元数据：按租户与评测层隔离，记录当前最新版本号与启停状态。 */
public record EvalDataset(
        String datasetId,
        String tenantId,
        String name,
        String description,
        EvaluationLayer layer,
        String targetAgentId,
        DatasetStatus status,
        int latestVersion,
        long createdAtMillis,
        long updatedAtMillis) {

    public EvalDataset {
        if (datasetId == null || datasetId.isBlank()) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "评测数据集缺少标识",
                    Map.<String, Object>of("field", "datasetId"));
        }
        if (tenantId == null || tenantId.isBlank()) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "评测数据集缺少租户标识",
                    Map.<String, Object>of("field", "tenantId"));
        }
        if (name == null || name.isBlank()) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "评测数据集缺少名称",
                    Map.<String, Object>of("field", "name"));
        }
        if (layer == null) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "评测数据集缺少评测层",
                    Map.<String, Object>of("field", "layer"));
        }
        description = description == null ? "" : description;
        targetAgentId = targetAgentId == null || targetAgentId.isBlank() ? null : targetAgentId;
        status = status == null ? DatasetStatus.ENABLED : status;
        if (latestVersion < 1) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "评测数据集版本号非法",
                    Map.<String, Object>of("field", "latestVersion", "latestVersion", latestVersion));
        }
    }

    public boolean enabled() {
        return status == DatasetStatus.ENABLED;
    }

    public EvalDataset withStatus(DatasetStatus newStatus, long updatedAt) {
        return new EvalDataset(datasetId, tenantId, name, description, layer, targetAgentId,
                newStatus, latestVersion, createdAtMillis, updatedAt);
    }

    public EvalDataset withMetadata(String newName, String newDescription, String newTargetAgentId, long updatedAt) {
        return new EvalDataset(datasetId, tenantId, newName, newDescription, layer, newTargetAgentId,
                status, latestVersion, createdAtMillis, updatedAt);
    }

    public EvalDataset withVersion(int newLatestVersion, long updatedAt) {
        return new EvalDataset(datasetId, tenantId, name, description, layer, targetAgentId,
                status, newLatestVersion, createdAtMillis, updatedAt);
    }
}
