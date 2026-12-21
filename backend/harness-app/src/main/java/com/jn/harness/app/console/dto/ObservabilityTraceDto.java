package com.jn.harness.app.console.dto;

import java.util.List;

/** 追踪链路树视图：按开始时间排列的 span 列表、根 span 标识、总耗时与完整性标记。 */
public record ObservabilityTraceDto(
        String traceId,
        List<ObservabilitySpanDto> spans,
        String rootSpanId,
        long totalDurationMs,
        boolean complete) {

    public ObservabilityTraceDto {
        spans = spans == null ? List.of() : List.copyOf(spans);
    }
}
