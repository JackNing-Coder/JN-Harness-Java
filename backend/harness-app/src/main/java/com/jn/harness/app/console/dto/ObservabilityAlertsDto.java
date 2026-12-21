package com.jn.harness.app.console.dto;

import java.util.List;

/** 告警列表视图：规则、当前活动告警与历史告警记录。 */
public record ObservabilityAlertsDto(
        List<ObservabilityAlertRuleDto> rules,
        List<ObservabilityAlertDto> active,
        List<ObservabilityAlertDto> history) {

    public ObservabilityAlertsDto {
        rules = rules == null ? List.of() : List.copyOf(rules);
        active = active == null ? List.of() : List.copyOf(active);
        history = history == null ? List.of() : List.copyOf(history);
    }
}
