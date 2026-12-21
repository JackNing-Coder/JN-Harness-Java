package com.jn.harness.app.console.web;

import com.jn.harness.app.console.dto.ConsoleListDto;
import com.jn.harness.app.console.dto.ObservabilityAlertEvaluationDto;
import com.jn.harness.app.console.dto.ObservabilityAlertsDto;
import com.jn.harness.app.console.dto.ObservabilityAuditDto;
import com.jn.harness.app.console.dto.ObservabilityLogDto;
import com.jn.harness.app.console.dto.ObservabilityMetricSnapshotDto;
import com.jn.harness.app.console.dto.ObservabilityMetricTimeseriesDto;
import com.jn.harness.app.console.dto.ObservabilityTraceDetailDto;
import com.jn.harness.app.console.dto.ObservabilityTraceSummaryDto;
import com.jn.harness.app.console.service.ConsoleObservabilityService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** 可观测控制台 API：追踪链路、日志、指标、审计与告警查询。 */
@RestController
@RequestMapping("/api/console/observability")
public class ConsoleObservabilityController {

    private final ConsoleObservabilityService service;

    public ConsoleObservabilityController(ConsoleObservabilityService service) {
        this.service = service;
    }

    @GetMapping("/traces")
    public ConsoleListDto<ObservabilityTraceSummaryDto> traces(HttpServletRequest http,
                                                               @RequestParam(required = false) Integer limit,
                                                               @RequestParam(required = false) Integer spanLimit) {
        return service.traces(ConsoleRequestContext.resolve(http), limit, spanLimit);
    }

    @GetMapping("/traces/{traceId}")
    public ObservabilityTraceDetailDto trace(HttpServletRequest http, @PathVariable String traceId) {
        return service.trace(ConsoleRequestContext.resolve(http), traceId);
    }

    @GetMapping("/logs")
    public ConsoleListDto<ObservabilityLogDto> logs(HttpServletRequest http,
                                                    @RequestParam(required = false) String traceId,
                                                    @RequestParam(required = false) String level,
                                                    @RequestParam(required = false) String component,
                                                    @RequestParam(required = false) Integer limit) {
        return service.logs(ConsoleRequestContext.resolve(http), traceId, level, component, limit);
    }

    @GetMapping("/metrics/snapshot")
    public ObservabilityMetricSnapshotDto metricsSnapshot(HttpServletRequest http,
                                                          @RequestParam(required = false) String from,
                                                          @RequestParam(required = false) String to) {
        return service.metricsSnapshot(ConsoleRequestContext.resolve(http), from, to);
    }

    @GetMapping("/metrics/timeseries")
    public ObservabilityMetricTimeseriesDto metricsTimeseries(HttpServletRequest http,
                                                              @RequestParam(required = false) String from,
                                                              @RequestParam(required = false) String to,
                                                              @RequestParam(required = false) Long bucketMs) {
        return service.metricsTimeseries(ConsoleRequestContext.resolve(http), from, to, bucketMs);
    }

    @GetMapping("/audit")
    public ConsoleListDto<ObservabilityAuditDto> audit(HttpServletRequest http,
                                                       @RequestParam(required = false) String category,
                                                       @RequestParam(required = false) String traceId,
                                                       @RequestParam(required = false) String executionId,
                                                       @RequestParam(required = false) Integer limit) {
        return service.auditLogs(ConsoleRequestContext.resolve(http), category, traceId, executionId, limit);
    }

    @GetMapping("/alerts")
    public ObservabilityAlertsDto alerts(HttpServletRequest http) {
        return service.alerts(ConsoleRequestContext.resolve(http));
    }

    @PostMapping("/alerts/evaluate")
    public ObservabilityAlertEvaluationDto evaluateAlerts(HttpServletRequest http,
                                                          @RequestParam(required = false) String from,
                                                          @RequestParam(required = false) String to) {
        return service.evaluateAlerts(ConsoleRequestContext.resolve(http), from, to);
    }
}
