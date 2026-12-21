package com.jn.harness.app.console.dto;

import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.List;

/** 变更回归触发结果：关联评测任务、报告与发布阻断标志。 */
public record RegressionTriggerResultDto(
        String changeId,
        String changeType,
        String agentId,
        String summary,
        List<EvaluationTaskDto> tasks,
        List<EvaluationReportDto> reports,
        @JsonProperty("isReleaseBlocked") boolean isReleaseBlocked) {

    public RegressionTriggerResultDto {
        tasks = tasks == null ? List.of() : List.copyOf(tasks);
        reports = reports == null ? List.of() : List.copyOf(reports);
    }
}
