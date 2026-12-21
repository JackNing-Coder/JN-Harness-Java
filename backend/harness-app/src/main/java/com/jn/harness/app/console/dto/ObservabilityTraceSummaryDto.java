package com.jn.harness.app.console.dto;

import java.util.List;

/** 追踪链路摘要：根 span 概要信息、span 计数与截断后的 span 预览。 */
public record ObservabilityTraceSummaryDto(
        String traceId,
        String tenantId,
        String rootSpanId,
        String rootSpanName,
        String status,
        long startMillis,
        long endMillis,
        long durationMillis,
        int spanCount,
        int errorSpanCount,
        String executionId,
        String agentId,
        List<ObservabilitySpanDto> spans) {

    public ObservabilityTraceSummaryDto {
        spans = spans == null ? List.of() : List.copyOf(spans);
    }
}
