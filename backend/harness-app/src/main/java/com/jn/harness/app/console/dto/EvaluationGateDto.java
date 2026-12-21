package com.jn.harness.app.console.dto;

import com.jn.harness.evaluation.model.EvaluationReport;

/** 最近一次评测门禁摘要：通过、阻断发布、相对基线回退与基线更新标记。 */
public record EvaluationGateDto(
        String reportId,
        String taskId,
        String layer,
        String datasetId,
        String agentId,
        boolean passed,
        boolean blocksRelease,
        boolean regressed,
        boolean baselineUpdated,
        String conclusion,
        long generatedAtMillis) {

    public static EvaluationGateDto from(EvaluationReport report) {
        if (report == null) {
            return null;
        }
        return new EvaluationGateDto(
                report.reportId(),
                report.taskId(),
                report.layer() == null ? null : report.layer().name(),
                report.datasetId(),
                report.agentId(),
                report.passed(),
                report.blocksRelease(),
                report.regressed(),
                report.baselineUpdated(),
                report.conclusion(),
                report.generatedAtMillis());
    }
}
