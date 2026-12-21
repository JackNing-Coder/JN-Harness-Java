package com.jn.harness.app.console.dto;

import java.util.List;

/** 追踪链路详情：链路树及关联的结构化日志与审计记录。 */
public record ObservabilityTraceDetailDto(
        ObservabilityTraceDto trace,
        List<ObservabilityLogDto> logs,
        List<ObservabilityAuditDto> audits) {

    public ObservabilityTraceDetailDto {
        logs = logs == null ? List.of() : List.copyOf(logs);
        audits = audits == null ? List.of() : List.copyOf(audits);
    }
}
