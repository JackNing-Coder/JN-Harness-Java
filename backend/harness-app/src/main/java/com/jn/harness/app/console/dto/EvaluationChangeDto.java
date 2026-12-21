package com.jn.harness.app.console.dto;

import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.List;

/** 变更回归视图：某变更关联的评测任务、报告与发布阻断标志。 */
public record EvaluationChangeDto(
        String tenantId,
        String changeId,
        List<EvaluationTaskDto> tasks,
        List<EvaluationReportDto> reports,
        @JsonProperty("isReleaseBlocked") boolean isReleaseBlocked) {

    public EvaluationChangeDto {
        tasks = tasks == null ? List.of() : List.copyOf(tasks);
        reports = reports == null ? List.of() : List.copyOf(reports);
    }
}
