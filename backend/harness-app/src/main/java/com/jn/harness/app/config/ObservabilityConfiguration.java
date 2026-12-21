package com.jn.harness.app.config;

import com.jn.harness.observability.alert.AlertEngine;
import com.jn.harness.observability.alert.NotificationChannel;
import com.jn.harness.observability.audit.AuditService;
import com.jn.harness.observability.log.StructuredLogCollector;
import com.jn.harness.observability.metrics.MetricsService;
import com.jn.harness.observability.trace.SpanStore;
import com.jn.harness.observability.trace.TraceQueryService;
import com.jn.harness.observability.trace.Tracer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.Clock;

/**
 * 全链路可观测装配配置：
 * Span 存储与 Tracer → 运行指标采集 → 结构化日志收集器（复用于跨租户审计留痕）→
 * 链路查询服务 → 告警规则引擎（默认五类规则与记录型通知通道）。
 */
@Configuration
public class ObservabilityConfiguration {

    @Bean
    public SpanStore spanStore() {
        return new SpanStore();
    }

    @Bean
    public Tracer tracer(SpanStore spanStore) {
        return new Tracer(spanStore, Clock.systemUTC());
    }

    @Bean
    public MetricsService metricsService() {
        return new MetricsService(Clock.systemUTC());
    }

    @Bean
    public StructuredLogCollector structuredLogCollector(AuditService auditService) {
        return new StructuredLogCollector(Clock.systemUTC(), auditService);
    }

    @Bean
    public TraceQueryService traceQueryService(SpanStore spanStore, AuditService auditService) {
        return new TraceQueryService(spanStore, auditService);
    }

    @Bean
    public AlertEngine alertEngine(MetricsService metricsService) {
        Clock clock = Clock.systemUTC();
        return new AlertEngine(metricsService, AlertEngine.defaultRules(),
                NotificationChannel.recording(clock), "platform-ops", clock);
    }
}
