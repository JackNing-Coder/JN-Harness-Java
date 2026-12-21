package com.jn.harness.app.console.dto;

import com.jn.harness.evaluation.model.EvaluationReport;

import java.util.List;
import java.util.Map;

/** 评测报告视图：指标、基线对比差值、逐用例明细与门禁结论。 */
public record EvaluationReportDto(
        String reportId,
        String taskId,
        String tenantId,
        String layer,
        String datasetId,
        int datasetVersion,
        String agentId,
        String changeId,
        Map<String, Double> metrics,
        String baselineTaskId,
        Map<String, Double> baselineMetrics,
        Map<String, Double> metricDeltas,
        boolean passed,
        boolean blocksRelease,
        boolean regressed,
        boolean baselineUpdated,
        String conclusion,
        long generatedAtMillis,
        List<EvaluationCaseResultDto> caseResults) {

    public EvaluationReportDto {
        metrics = metrics == null ? Map.of() : Map.copyOf(metrics);
        baselineMetrics = baselineMetrics == null ? Map.of() : Map.copyOf(baselineMetrics);
        metricDeltas = metricDeltas == null ? Map.of() : Map.copyOf(metricDeltas);
        caseResults = caseResults == null ? List.of() : List.copyOf(caseResults);
    }

    public static EvaluationReportDto from(EvaluationReport report) {
        if (report == null) {
            return null;
        }
        return new EvaluationReportDto(
                report.reportId(),
                report.taskId(),
                report.tenantId(),
                report.layer() == null ? null : report.layer().name(),
                report.datasetId(),
                report.datasetVersion(),
                report.agentId(),
                report.changeId(),
                report.metrics(),
                report.baselineTaskId(),
                report.baselineMetrics(),
                report.metricDeltas(),
                report.passed(),
                report.blocksRelease(),
                report.regressed(),
                report.baselineUpdated(),
                report.conclusion(),
                report.generatedAtMillis(),
                report.caseResults().stream().map(EvaluationCaseResultDto::from).toList());
    }
}
