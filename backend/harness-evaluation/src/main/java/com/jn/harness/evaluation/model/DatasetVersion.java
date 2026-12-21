package com.jn.harness.evaluation.model;

import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.error.HarnessException;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/** 评测数据集某一版本的不可变快照：用例集合创建后不再变更，保证历史评测可复现。 */
public record DatasetVersion(
        String datasetId,
        String tenantId,
        int version,
        EvaluationLayer layer,
        String targetAgentId,
        List<EvalCase> cases,
        long createdAtMillis,
        String note) {

    public DatasetVersion {
        if (datasetId == null || datasetId.isBlank()) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "数据集版本缺少数据集标识",
                    Map.<String, Object>of("field", "datasetId"));
        }
        if (tenantId == null || tenantId.isBlank()) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "数据集版本缺少租户标识",
                    Map.<String, Object>of("field", "tenantId"));
        }
        if (version < 1) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "数据集版本号非法",
                    Map.<String, Object>of("field", "version", "version", version));
        }
        if (layer == null) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "数据集版本缺少评测层",
                    Map.<String, Object>of("field", "layer"));
        }
        targetAgentId = targetAgentId == null || targetAgentId.isBlank() ? null : targetAgentId;
        cases = cases == null ? List.of() : List.copyOf(cases);
        note = note == null ? "" : note;
    }

    /** 当前版本中启用的用例集合，评测执行只运行启用用例。 */
    public List<EvalCase> enabledCases() {
        return cases.stream().filter(EvalCase::enabled).toList();
    }

    public Optional<EvalCase> findCase(String caseId) {
        return cases.stream().filter(c -> c.caseId().equals(caseId)).findFirst();
    }
}
