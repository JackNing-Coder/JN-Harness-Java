package com.jn.harness.app.console.dto;

import java.util.List;

/** 告警评估结果视图：本次状态变化告警与评估后仍活动的告警。 */
public record ObservabilityAlertEvaluationDto(
        String tenantId,
        long evaluatedAtMillis,
        List<ObservabilityAlertDto> changed,
        List<ObservabilityAlertDto> active) {

    public ObservabilityAlertEvaluationDto {
        changed = changed == null ? List.of() : List.copyOf(changed);
        active = active == null ? List.of() : List.copyOf(active);
    }
}
