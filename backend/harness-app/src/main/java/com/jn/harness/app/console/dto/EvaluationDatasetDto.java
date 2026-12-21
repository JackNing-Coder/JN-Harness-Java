package com.jn.harness.app.console.dto;

import com.jn.harness.evaluation.model.DatasetVersion;
import com.jn.harness.evaluation.model.EvalDataset;

import java.util.List;

/** 评测数据集视图：元数据、最新版本号与最新版本用例集合。 */
public record EvaluationDatasetDto(
        String datasetId,
        String tenantId,
        String name,
        String description,
        String layer,
        String targetAgentId,
        String status,
        int latestVersion,
        int caseCount,
        List<EvaluationCaseDto> cases,
        long createdAtMillis,
        long updatedAtMillis) {

    public EvaluationDatasetDto {
        cases = cases == null ? List.of() : List.copyOf(cases);
    }

    public static EvaluationDatasetDto from(EvalDataset dataset, DatasetVersion latestVersion) {
        if (dataset == null) {
            return null;
        }
        List<EvaluationCaseDto> caseDtos = latestVersion == null
                ? List.of()
                : latestVersion.cases().stream().map(EvaluationCaseDto::from).toList();
        return new EvaluationDatasetDto(
                dataset.datasetId(),
                dataset.tenantId(),
                dataset.name(),
                dataset.description(),
                dataset.layer() == null ? null : dataset.layer().name(),
                dataset.targetAgentId(),
                dataset.status() == null ? null : dataset.status().name(),
                dataset.latestVersion(),
                caseDtos.size(),
                caseDtos,
                dataset.createdAtMillis(),
                dataset.updatedAtMillis());
    }
}
