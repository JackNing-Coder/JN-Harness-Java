package com.jn.harness.observability;

import com.jn.harness.common.context.ActorRole;
import com.jn.harness.common.context.ExecutionContext;
import com.jn.harness.common.context.ExecutionContextHolder;
import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.error.HarnessException;
import com.jn.harness.common.trace.TraceContext;
import com.jn.harness.observability.alert.AlertEngine;
import com.jn.harness.observability.alert.AlertRecord;
import com.jn.harness.observability.alert.AlertRule;
import com.jn.harness.observability.alert.AlertStatus;
import com.jn.harness.observability.audit.AuditRecord;
import com.jn.harness.observability.audit.AuditService;
import com.jn.harness.observability.log.LogEntry;
import com.jn.harness.observability.log.StructuredLogCollector;
import com.jn.harness.observability.metrics.MetricsService;
import com.jn.harness.observability.metrics.MetricsSnapshot;
import com.jn.harness.observability.trace.SpanRecord;
import com.jn.harness.observability.trace.SpanStore;
import com.jn.harness.observability.trace.TraceQueryService;
import com.jn.harness.observability.trace.Tracer;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ObservabilityTest {

    private final Clock fixedClock = Clock.fixed(Instant.parse("2026-12-18T10:00:00Z"), ZoneOffset.UTC);

    @Test
    void tracesSpanHierarchyAndCrossAgentPropagationWithTenantIsolation() {
        SpanStore store = new SpanStore();
        Tracer tracer = new Tracer(store, fixedClock);
        AuditService audit = new AuditService(fixedClock);
        TraceQueryService query = new TraceQueryService(store, audit);

        ExecutionContext ctx = ExecutionContext.root("tenant-a", "u1", "report-agent", "s1");
        String remoteSpanId;
        try (Tracer.SpanHandle root = tracer.start("agent-loop", ctx)) {
            try (Tracer.SpanHandle model = tracer.start("model-call", ctx)) {
                assertThat(model.parentSpanId()).isEqualTo(root.spanId());
                model.attribute("logicalModel", "deepseek-32b").attribute("tokens", 120);
            }
            // 跨 Agent / 跨协议子调用：显式携带 traceId + parentSpanId
            try (Tracer.SpanHandle remote = tracer.startDetached("a2a-remote-eval", ctx.traceId(),
                    root.spanId(), ctx.tenantId(), "exec-child", "eval-agent")) {
                remoteSpanId = remote.spanId();
            }
        }
        assertThat(store.size()).isEqualTo(3);
        List<SpanRecord> spans = store.findByTrace(ctx.traceId());
        assertThat(spans).hasSize(3);
        assertThat(spans).anyMatch(s -> s.spanId().equals(remoteSpanId) && s.agentId().equals("eval-agent")
                && s.parentSpanId() != null);
        assertThat(spans).anyMatch(s -> s.name().equals("model-call")
                && "deepseek-32b".equals(s.attributes().get("logicalModel")));

        TraceQueryService.TraceTree tree = query.getTrace(ctx.traceId(), "tenant-a", ActorRole.TENANT_USER, "u1");
        assertThat(tree.isComplete()).isTrue();
        assertThat(tree.rootSpanId()).isNotNull();
        assertThat(tree.spans()).hasSize(3);

        // 其他租户普通用户不可访问
        assertThatThrownBy(() -> query.getTrace(ctx.traceId(), "tenant-b", ActorRole.TENANT_USER, "u2"))
                .isInstanceOf(HarnessException.class)
                .satisfies(ex -> assertThat(((HarnessException) ex).errorCode()).isEqualTo(ErrorCode.FORBIDDEN));

        // 平台审计角色跨租户访问成功并留痕
        TraceQueryService.TraceTree audited = query.getTrace(ctx.traceId(), "tenant-platform",
                ActorRole.PLATFORM_AUDITOR, "auditor-1");
        assertThat(audited.spans()).hasSize(3);
        assertThat(audit.findByCategory(AuditService.CATEGORY_CROSS_TENANT_ACCESS)).hasSize(1);
    }

    @Test
    void auditIsAppendOnlyAndGuardsCrossTenantAccess() {
        AuditService audit = new AuditService(fixedClock);
        Map<String, Object> planDetail = new java.util.LinkedHashMap<>();
        planDetail.put("step", 1);
        List<String> evidenceIds = new java.util.ArrayList<>(List.of("doc-1", "doc-2"));
        AuditRecord stored = audit.append(new AuditRecord(null, "exec-1", "tenant-a", "u1", "report-agent",
                "trace-1", AuditService.CATEGORY_PLAN, "report-gen", "qwen2.5-72b-stub", "制定计划",
                planDetail, evidenceIds, "approver-1", "APPROVED", null, null));

        // 审计要素完整：标识、执行、租户、用户、Agent、trace、模型、证据、审批与时间
        assertThat(stored.id()).startsWith("audit-");
        assertThat(stored.executionId()).isEqualTo("exec-1");
        assertThat(stored.tenantId()).isEqualTo("tenant-a");
        assertThat(stored.userId()).isEqualTo("u1");
        assertThat(stored.agentId()).isEqualTo("report-agent");
        assertThat(stored.traceId()).isEqualTo("trace-1");
        assertThat(stored.logicalModel()).isEqualTo("report-gen");
        assertThat(stored.actualModel()).isEqualTo("qwen2.5-72b-stub");
        assertThat(stored.evidenceIds()).containsExactly("doc-1", "doc-2");
        assertThat(stored.approver()).isEqualTo("approver-1");
        assertThat(stored.approvalDecision()).isEqualTo("APPROVED");
        assertThat(stored.timestamp()).isEqualTo(Instant.parse("2026-12-18T10:00:00Z"));

        // 只追加不可篡改：原引用修改不影响已存记录，返回集合不可修改
        planDetail.put("step", 999);
        evidenceIds.add("doc-3");
        assertThat(stored.detail()).containsEntry("step", 1);
        assertThat(stored.evidenceIds()).containsExactly("doc-1", "doc-2");
        assertThatThrownBy(() -> stored.detail().put("tamper", true))
                .isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> stored.evidenceIds().add("tamper"))
                .isInstanceOf(UnsupportedOperationException.class);

        audit.appendSimple("exec-1", "tenant-a", "u1", "report-agent", AuditService.CATEGORY_CONCLUSION,
                "输出结论", Map.of("evidenceCount", 2));

        List<AuditRecord> own = audit.queryByExecution("exec-1", "tenant-a", ActorRole.TENANT_USER, "u1");
        assertThat(own).hasSize(2);
        assertThat(own.get(0).category()).isEqualTo(AuditService.CATEGORY_PLAN);
        assertThat(own.get(1).category()).isEqualTo(AuditService.CATEGORY_CONCLUSION);

        // 租户越界拒绝且不产生跨租户留痕
        assertThatThrownBy(() ->
                audit.queryByExecution("exec-1", "tenant-b", ActorRole.TENANT_USER, "u2"))
                .isInstanceOf(HarnessException.class)
                .satisfies(ex -> assertThat(((HarnessException) ex).errorCode()).isEqualTo(ErrorCode.FORBIDDEN));
        assertThat(audit.findByCategory(AuditService.CATEGORY_CROSS_TENANT_ACCESS)).isEmpty();
        assertThatThrownBy(() ->
                audit.queryByExecution("exec-1", null, ActorRole.TENANT_USER, "u2"))
                .isInstanceOf(HarnessException.class);

        // 平台审计角色跨租户访问成功并留痕
        List<AuditRecord> cross = audit.queryByExecution("exec-1", "tenant-platform",
                ActorRole.PLATFORM_AUDITOR, "auditor-1");
        assertThat(cross).hasSize(2);
        List<AuditRecord> trail = audit.findByCategory(AuditService.CATEGORY_CROSS_TENANT_ACCESS);
        assertThat(trail).hasSize(1);
        AuditRecord access = trail.get(0);
        assertThat(access.executionId()).isEqualTo("exec-1");
        assertThat(access.tenantId()).isEqualTo("tenant-platform");
        assertThat(access.userId()).isEqualTo("auditor-1");
        assertThat(access.summary()).contains("跨租户");
        assertThat(access.detail()).containsEntry("targetExecutionId", "exec-1")
                .containsEntry("auditor", "auditor-1")
                .containsEntry("accessedTenants", List.of("tenant-a"));

        // 跨租户留痕不污染原租户查询，也不出现在审计链路结果中
        assertThat(audit.queryByExecution("exec-1", "tenant-a", ActorRole.TENANT_USER, "u1")).hasSize(2);
        assertThat(cross).noneMatch(r -> AuditService.CATEGORY_CROSS_TENANT_ACCESS.equals(r.category()));
        // 再次跨租户访问继续追加留痕，原记录不被覆盖
        audit.queryByExecution("exec-1", "tenant-platform", ActorRole.PLATFORM_AUDITOR, "auditor-2");
        assertThat(audit.findByCategory(AuditService.CATEGORY_CROSS_TENANT_ACCESS)).hasSize(2);
        assertThat(audit.findAll()).hasSize(4);
    }

    @Test
    void metricsAggregateMultiDimensions() {
        MetricsService metrics = new MetricsService(fixedClock);
        metrics.recordModelCall("tenant-a", "report-agent", "deepseek-32b", 200, 100, 50, false, false, false);
        metrics.recordModelCall("tenant-a", "report-agent", "deepseek-32b", 600, 80, 40, true, false, true);
        metrics.recordModelCall("tenant-a", "rag-agent", "qwen-7b", 100, 40, 10, false, true, false);
        metrics.recordModelCall("tenant-b", "rag-agent", "qwen-7b", 100, 40, 10, false, false, false);
        metrics.recordToolDecision("tenant-a", "report-agent", "db_query", null, true);
        metrics.recordToolDecision("tenant-a", "report-agent", "delete_db", "blacklist", false);
        metrics.recordToolDecision("tenant-a", "report-agent", "deploy_prod", "role-risk", false);
        metrics.recordQueue("tenant-a", 5, 120);
        metrics.recordQueue("tenant-a", 2, 30);
        metrics.recordHeartbeat("tenant-a", true, true);
        metrics.recordQuotaUtilization("tenant-a", 0.82);
        metrics.recordSseConnection("tenant-a", 1);
        metrics.recordSseConnection("tenant-a", 1);

        MetricsSnapshot snap = metrics.aggregate("tenant-a", Instant.parse("2026-12-18T09:00:00Z"),
                Instant.parse("2026-12-18T11:00:00Z"));
        assertThat(snap.modelCalls()).isEqualTo(3);
        assertThat(snap.modelErrors()).isEqualTo(1);
        assertThat(snap.modelErrorRate()).isCloseTo(1.0 / 3.0, org.assertj.core.data.Offset.offset(1e-6));
        assertThat(snap.totalTokens()).isEqualTo(320);
        assertThat(snap.cacheHits()).isEqualTo(1);
        assertThat(snap.degradedCalls()).isEqualTo(1);
        assertThat(snap.avgLatencyMs()).isCloseTo(300.0, org.assertj.core.data.Offset.offset(1e-6));
        assertThat(snap.toolDecisions()).isEqualTo(3);
        assertThat(snap.toolRejections()).isEqualTo(2);
        assertThat(snap.shortCircuitByRing()).containsEntry("blacklist", 1L).containsEntry("role-risk", 1L);
        assertThat(snap.maxQueueLength()).isEqualTo(5);
        assertThat(snap.avgQueueWaitMs()).isCloseTo(75.0, org.assertj.core.data.Offset.offset(1e-6));
        assertThat(snap.heartbeatLosts()).isEqualTo(1);
        assertThat(snap.forceEnds()).isEqualTo(1);
        assertThat(snap.sseConnections()).isEqualTo(2);
        assertThat(snap.maxQuotaUtilization()).isCloseTo(0.82, org.assertj.core.data.Offset.offset(1e-9));
        assertThat(snap.byAgent()).containsKeys("report-agent", "rag-agent");
        assertThat(snap.byAgent().get("report-agent").calls()).isEqualTo(2);
        assertThat(snap.byModel()).containsKeys("deepseek-32b", "qwen-7b");

        MetricsSnapshot other = metrics.aggregate("tenant-b", null, null);
        assertThat(other.modelCalls()).isEqualTo(1);
        assertThat(other.toolDecisions()).isZero();
        assertThat(metrics.tenants()).containsExactly("tenant-a", "tenant-b");

        metrics.recordQuotaUtilization("tenant-quota", 0.4);
        metrics.recordSseConnection("tenant-sse", 1);
        assertThat(metrics.tenants()).containsExactly("tenant-a", "tenant-b", "tenant-quota", "tenant-sse");
    }

    private static final class MutableClock extends Clock {
        private long millis;

        MutableClock(Instant instant) {
            this.millis = instant.toEpochMilli();
        }

        void advance(Duration duration) {
            millis += duration.toMillis();
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return Instant.ofEpochMilli(millis);
        }

        @Override
        public long millis() {
            return millis;
        }
    }

    @Test
    void metricsRespectTimeWindowAndRejectMissingTenant() {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-18T10:00:00Z"));
        MetricsService metrics = new MetricsService(clock);
        metrics.recordModelCall("t", "agent-a", "m", 100, 10, 5, false, false, false);
        clock.advance(Duration.ofMinutes(10));
        metrics.recordModelCall("t", "agent-a", "m", 200, 20, 10, true, false, false);
        metrics.recordToolDecision("t", "agent-a", "db_query", "role-risk", false);
        metrics.recordQueue("t", 3, 30);
        metrics.recordHeartbeat("t", true, false);
        metrics.recordQuotaUtilization("t", 0.9);
        metrics.recordSseConnection("t", 2);
        clock.advance(Duration.ofMinutes(10));
        metrics.recordModelCall("t", "agent-a", "m", 300, 30, 15, false, false, false);

        MetricsSnapshot window = metrics.aggregate("t", Instant.parse("2026-12-18T10:00:00Z"),
                Instant.parse("2026-12-18T10:10:00Z"));
        assertThat(window.modelCalls()).isEqualTo(2);
        assertThat(window.modelErrors()).isEqualTo(1);
        assertThat(window.modelErrorRate()).isCloseTo(0.5, org.assertj.core.data.Offset.offset(1e-9));
        assertThat(window.totalTokens()).isEqualTo(45);
        assertThat(window.avgLatencyMs()).isCloseTo(150.0, org.assertj.core.data.Offset.offset(1e-6));
        assertThat(window.toolDecisions()).isEqualTo(1);
        assertThat(window.toolRejections()).isEqualTo(1);
        assertThat(window.toolRejectionRate()).isCloseTo(1.0, org.assertj.core.data.Offset.offset(1e-9));
        assertThat(window.shortCircuitByRing()).containsEntry("role-risk", 1L);
        assertThat(window.maxQueueLength()).isEqualTo(3);
        assertThat(window.avgQueueWaitMs()).isCloseTo(30.0, org.assertj.core.data.Offset.offset(1e-6));
        assertThat(window.heartbeatLosts()).isEqualTo(1);
        assertThat(window.maxQuotaUtilization()).isCloseTo(0.9, org.assertj.core.data.Offset.offset(1e-9));
        assertThat(window.sseConnections()).isEqualTo(2);

        MetricsSnapshot all = metrics.aggregate("t", null, null);
        assertThat(all.modelCalls()).isEqualTo(3);
        assertThat(all.totalTokens()).isEqualTo(90);
        assertThat(all.avgLatencyMs()).isCloseTo(200.0, org.assertj.core.data.Offset.offset(1e-6));
        assertThat(all.byAgent().get("agent-a").calls()).isEqualTo(3);
        assertThat(all.byModel().get("m").tokens()).isEqualTo(90);

        // 时间窗口之外不包含样本
        MetricsSnapshot emptyWindow = metrics.aggregate("t", Instant.parse("2026-12-18T10:21:00Z"), null);
        assertThat(emptyWindow.modelCalls()).isZero();
        assertThat(emptyWindow.toolDecisions()).isZero();

        assertThatThrownBy(() -> metrics.aggregate(null, null, null))
                .isInstanceOf(HarnessException.class)
                .satisfies(ex -> assertThat(((HarnessException) ex).errorCode())
                        .isEqualTo(ErrorCode.VALIDATION_ERROR));
        assertThatThrownBy(() -> metrics.aggregate(" ", null, null))
                .isInstanceOf(HarnessException.class);
    }

    @Test
    void structuredLogsCarryTraceAndMaskSecretsWithTenantScopedQuery() {
        AuditService audit = new AuditService(fixedClock);
        StructuredLogCollector collector = new StructuredLogCollector(fixedClock, audit);
        ch.qos.logback.classic.Logger gatewayLogger =
                (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger("harness.gateway");
        ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent> appender =
                new ch.qos.logback.core.read.ListAppender<>();
        appender.start();
        gatewayLogger.addAppender(appender);
        ExecutionContext ctx = ExecutionContext.root("tenant-a", "u1", "report-agent", "s1");
        try {
            try (TraceContext.Scope ignored = TraceContext.open(ctx.traceId())) {
                ExecutionContextHolder.runWith(ctx, () -> collector.info("gateway",
                        "调用模型 apiKey=sk-live-1234567890 Authorization: Bearer bearer-secret-1 password=pa55word",
                        Map.of("apiKey", "sk-live-1234567890", "key", "sk-live-1234567890", "tool", "db_query",
                                "credential", "cred.v1.abc.def",
                                "headers", Map.of("Authorization", "Bearer nested-secret-2", "X-Trace", "ok"))));
            }

            // 结构化输出携带 trace_id/tenant_id/component，且脱敏后的内容不含凭据
            assertThat(appender.list).hasSize(1);
            String line = appender.list.get(0).getFormattedMessage();
            assertThat(line).contains("\"trace_id\":\"" + ctx.traceId() + "\"")
                    .contains("\"tenant_id\":\"tenant-a\"")
                    .contains("\"component\":\"gateway\"")
                    .contains("\"level\":\"INFO\"");
            assertThat(line).doesNotContain("sk-live-1234567890")
                    .doesNotContain("bearer-secret-1")
                    .doesNotContain("pa55word")
                    .doesNotContain("nested-secret-2");
        } finally {
            gatewayLogger.detachAppender(appender);
        }

        List<LogEntry> entries = collector.queryByTrace(ctx.traceId(), "tenant-a", ActorRole.TENANT_USER);
        assertThat(entries).hasSize(1);
        LogEntry entry = entries.get(0);
        assertThat(entry.traceId()).isEqualTo(ctx.traceId());
        assertThat(entry.tenantId()).isEqualTo("tenant-a");
        assertThat(entry.component()).isEqualTo("gateway");
        assertThat(entry.message()).doesNotContain("sk-live-1234567890").contains("***");
        assertThat(entry.fields().get("apiKey")).isEqualTo("***");
        assertThat(entry.fields().get("key")).isEqualTo("sk-***");
        assertThat(entry.fields().get("credential")).isEqualTo("***");
        assertThat(entry.fields().get("tool")).isEqualTo("db_query");
        Map<?, ?> headers = (Map<?, ?>) entry.fields().get("headers");
        assertThat(headers.get("Authorization")).isEqualTo("***");
        assertThat(headers.get("X-Trace")).isEqualTo("ok");
        assertThatThrownBy(() -> entry.fields().put("tamper", true))
                .isInstanceOf(UnsupportedOperationException.class);

        // 租户越界拒绝且不产生留痕
        assertThatThrownBy(() -> collector.queryByTrace(ctx.traceId(), "tenant-b", ActorRole.TENANT_USER, "u2"))
                .isInstanceOf(HarnessException.class)
                .satisfies(ex -> assertThat(((HarnessException) ex).errorCode()).isEqualTo(ErrorCode.FORBIDDEN));
        assertThat(audit.findByCategory(AuditService.CATEGORY_CROSS_TENANT_ACCESS)).isEmpty();
        assertThatThrownBy(() -> collector.queryByTrace(ctx.traceId(), null, ActorRole.TENANT_USER, "u2"))
                .isInstanceOf(HarnessException.class);

        // 平台审计角色跨租户查询成功并留痕
        assertThat(collector.queryByTrace(ctx.traceId(), "tenant-platform", ActorRole.PLATFORM_AUDITOR, "auditor-1"))
                .hasSize(1);
        List<AuditRecord> trail = audit.findByCategory(AuditService.CATEGORY_CROSS_TENANT_ACCESS);
        assertThat(trail).hasSize(1);
        AuditRecord access = trail.get(0);
        assertThat(access.tenantId()).isEqualTo("tenant-platform");
        assertThat(access.userId()).isEqualTo("auditor-1");
        assertThat(access.traceId()).isEqualTo(ctx.traceId());
        assertThat(access.summary()).contains("跨租户");
        assertThat(access.detail()).containsEntry("targetTraceId", ctx.traceId())
                .containsEntry("auditor", "auditor-1")
                .containsEntry("accessedTenants", List.of("tenant-a"));
        // 留痕不影响本租户查询
        assertThat(collector.queryByTrace(ctx.traceId(), "tenant-a", ActorRole.TENANT_USER)).hasSize(1);
    }

    @Test
    void structuredLogsAggregateByTraceIdAcrossComponents() {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-18T10:00:00Z"));
        StructuredLogCollector collector = new StructuredLogCollector(clock);
        ExecutionContext ctx = ExecutionContext.root("tenant-a", "u1", "report-agent", "s1");
        collector.log(ctx.traceId(), "tenant-a", "agent-loop", "INFO", "开始规划", Map.of("step", 1));
        clock.advance(Duration.ofSeconds(5));
        collector.log(ctx.traceId(), "tenant-a", "tool-runtime", "WARN", "工具被拦截", Map.of("tool", "delete_db"));
        clock.advance(Duration.ofSeconds(5));
        collector.log(ctx.traceId(), "tenant-a", "llm-gateway", "ERROR", "模型调用失败", Map.of("error", "timeout"));
        collector.log("trace-other", "tenant-a", "llm-gateway", "INFO", "其他链路", Map.of());

        List<LogEntry> entries = collector.queryByTrace(ctx.traceId(), "tenant-a", ActorRole.TENANT_USER);
        assertThat(entries).extracting(LogEntry::component)
                .containsExactly("agent-loop", "tool-runtime", "llm-gateway");
        assertThat(entries).extracting(LogEntry::level).containsExactly("INFO", "WARN", "ERROR");
        assertThat(entries).extracting(LogEntry::timestamp).isSorted();
        assertThat(entries).allMatch(e -> ctx.traceId().equals(e.traceId()) && "tenant-a".equals(e.tenantId()));
        assertThat(collector.queryByTrace("trace-other", "tenant-a", ActorRole.TENANT_USER)).hasSize(1);
        assertThat(collector.queryByTrace(null, "tenant-a", ActorRole.TENANT_USER)).isEmpty();
    }

    @Test
    void alertEngineFiresAfterBreachSamplesAndResolvesAfterRecovery() {
        MetricsService metrics = new MetricsService(fixedClock);
        AlertEngine engine = new AlertEngine(metrics,
                List.of(new AlertRule("model-error-rate", AlertRecord.MetricType.MODEL_ERROR_RATE, 0.5, 2, 1)),
                null, "ops-oncall", fixedClock);

        // 第一批：错误率 50% 未超过阈值，不触发
        metrics.recordModelCall("tenant-a", "a", "m", 10, 1, 1, true, false, false);
        metrics.recordModelCall("tenant-a", "a", "m", 10, 1, 1, false, false, false);
        assertThat(engine.evaluate("tenant-a", null, null)).isEmpty();

        // 第二批：错误率 2/3 > 0.5，第 1 次 breach 尚未达到 2 个连续样本
        metrics.recordModelCall("tenant-a", "a", "m", 10, 1, 1, true, false, false);
        assertThat(engine.evaluate("tenant-a", null, null)).isEmpty();
        assertThat(engine.evaluate("tenant-a", null, null)).hasSize(1);

        assertThat(engine.activeAlerts()).hasSize(1);
        AlertRecord alert = engine.activeAlerts().get(0);
        assertThat(alert.status()).isEqualTo(AlertStatus.FIRING);
        assertThat(alert.tenantId()).isEqualTo("tenant-a");
        assertThat(alert.resource()).contains("tenant-a");
        assertThat(alert.notifications()).hasSize(1);
        assertThat(alert.notifications().get(0).receiver()).isEqualTo("ops-oncall");

        // 大量健康样本将错误率压到阈值以下，告警恢复
        for (int i = 0; i < 10; i++) {
            metrics.recordModelCall("tenant-a", "a", "m", 10, 1, 1, false, false, false);
        }
        List<AlertRecord> resolved = engine.evaluate("tenant-a", null, null);
        assertThat(resolved).hasSize(1);
        assertThat(resolved.get(0).status()).isEqualTo(AlertStatus.RESOLVED);
        assertThat(resolved.get(0).resolvedAt()).isNotNull();
        assertThat(engine.activeAlerts()).isEmpty();
        assertThat(engine.history()).hasSize(1);
        assertThat(engine.history().get(0).notifications()).hasSize(2);
    }

    @Test
    void alertEngineFiresQueueBacklogAndMarksResolvedAfterRecovery() {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-18T10:00:00Z"));
        MetricsService metrics = new MetricsService(clock);
        AlertEngine engine = new AlertEngine(metrics,
                List.of(new AlertRule("queue-backlog", AlertRecord.MetricType.QUEUE_BACKLOG, 3, 2, 2)),
                null, "ops-oncall", clock);

        // 第 1 次 breach 未达 2 个连续样本，不触发
        metrics.recordQueue("tenant-q", 5, 100);
        assertThat(engine.evaluate("tenant-q", null, null)).isEmpty();
        assertThat(engine.activeAlerts()).isEmpty();

        // 第 2 次仍超阈值（队列积压），告警触发并发送通知
        clock.advance(Duration.ofMinutes(1));
        metrics.recordQueue("tenant-q", 4, 80);
        List<AlertRecord> fired = engine.evaluate("tenant-q", null, null);
        assertThat(fired).hasSize(1);
        AlertRecord alert = fired.get(0);
        assertThat(alert.id()).startsWith("alert-");
        assertThat(alert.ruleName()).isEqualTo("queue-backlog");
        assertThat(alert.metric()).isEqualTo(AlertRecord.MetricType.QUEUE_BACKLOG);
        assertThat(alert.tenantId()).isEqualTo("tenant-q");
        assertThat(alert.resource()).isEqualTo("tenant:tenant-q/session-queue");
        assertThat(alert.message()).contains("会话队列积压").contains("当前值=5.0000").contains("阈值=3.0");
        assertThat(alert.threshold()).isEqualTo(3.0);
        assertThat(alert.observedValue()).isEqualTo(5.0);
        assertThat(alert.status()).isEqualTo(AlertStatus.FIRING);
        assertThat(alert.triggeredAt()).isEqualTo(clock.instant());
        assertThat(alert.resolvedAt()).isNull();
        assertThat(alert.notifications()).singleElement().satisfies(n -> {
            assertThat(n.receiver()).isEqualTo("ops-oncall");
            assertThat(n.message()).contains("告警触发").contains("queue-backlog").contains("tenant-q")
                    .contains("当前值=5.0000");
            assertThat(n.sentAt()).isEqualTo(clock.instant());
        });
        assertThat(engine.activeAlerts()).hasSize(1);

        // 队列回落：新窗口内第 1 个健康样本尚未达到恢复样本数
        clock.advance(Duration.ofMinutes(1));
        Instant recoveryFrom = clock.instant();
        metrics.recordQueue("tenant-q", 1, 10);
        assertThat(engine.evaluate("tenant-q", recoveryFrom, null)).isEmpty();
        assertThat(engine.activeAlerts()).hasSize(1);

        // 第 2 个健康样本达标，告警标记恢复并发送恢复通知
        clock.advance(Duration.ofMinutes(1));
        metrics.recordQueue("tenant-q", 0, 0);
        List<AlertRecord> resolved = engine.evaluate("tenant-q", recoveryFrom, null);
        assertThat(resolved).hasSize(1);
        assertThat(resolved.get(0)).isSameAs(alert);
        assertThat(alert.status()).isEqualTo(AlertStatus.RESOLVED);
        assertThat(alert.resolvedAt()).isEqualTo(clock.instant());
        assertThat(alert.notifications()).hasSize(2);
        AlertRecord.NotificationRecord recoveryNotice = alert.notifications().get(1);
        assertThat(recoveryNotice.receiver()).isEqualTo("ops-oncall");
        assertThat(recoveryNotice.message()).contains("告警恢复").contains("queue-backlog")
                .contains("当前值=1.0000");
        assertThat(recoveryNotice.sentAt()).isEqualTo(clock.instant());
        assertThat(engine.activeAlerts()).isEmpty();
        assertThat(engine.history()).hasSize(1);
        assertThat(engine.history().get(0).status()).isEqualTo(AlertStatus.RESOLVED);

        // 恢复后继续评估不重复触发与通知
        assertThat(engine.evaluate("tenant-q", recoveryFrom, null)).isEmpty();
        assertThat(alert.notifications()).hasSize(2);
        assertThat(engine.history()).hasSize(1);
    }

    @Test
    void alertEngineCoversAllMetricRulesWithTriggerAndRecovery() {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-18T10:00:00Z"));
        MetricsService metrics = new MetricsService(clock);
        List<AlertRule> rules = List.of(
                new AlertRule("model-error-rate", AlertRecord.MetricType.MODEL_ERROR_RATE, 0.5),
                new AlertRule("quota-near-exhausted", AlertRecord.MetricType.QUOTA_UTILIZATION, 0.9),
                new AlertRule("tool-rejection-abnormal", AlertRecord.MetricType.TOOL_REJECTION_RATE, 0.5),
                new AlertRule("heartbeat-lost", AlertRecord.MetricType.HEARTBEAT_LOSS, 0),
                new AlertRule("queue-backlog", AlertRecord.MetricType.QUEUE_BACKLOG, 10));
        AlertEngine engine = new AlertEngine(metrics, rules, null, null, clock);

        metrics.recordModelCall("t", "a", "m", 10, 1, 1, true, false, false);
        metrics.recordQuotaUtilization("t", 0.95);
        metrics.recordToolDecision("t", "a", "delete_db", "blacklist", false);
        metrics.recordHeartbeat("t", true, false);
        metrics.recordQueue("t", 20, 200);

        List<AlertRecord> fired = engine.evaluate("t", null, null);
        assertThat(fired).hasSize(5);
        assertThat(engine.rules()).hasSize(5);
        assertThat(fired).extracting(AlertRecord::metric).containsExactlyInAnyOrder(
                AlertRecord.MetricType.MODEL_ERROR_RATE, AlertRecord.MetricType.QUOTA_UTILIZATION,
                AlertRecord.MetricType.TOOL_REJECTION_RATE, AlertRecord.MetricType.HEARTBEAT_LOSS,
                AlertRecord.MetricType.QUEUE_BACKLOG);
        assertThat(fired).allSatisfy(a -> {
            assertThat(a.status()).isEqualTo(AlertStatus.FIRING);
            assertThat(a.tenantId()).isEqualTo("t");
            assertThat(a.notifications()).hasSize(1);
            assertThat(a.notifications().get(0).receiver()).isEqualTo("platform-ops");
        });
        assertThat(fired).filteredOn(a -> a.metric() == AlertRecord.MetricType.QUOTA_UTILIZATION)
                .singleElement().satisfies(a -> {
                    assertThat(a.resource()).isEqualTo("tenant:t/llm-quota");
                    assertThat(a.message()).contains("配额即将耗尽");
                });
        assertThat(fired).filteredOn(a -> a.metric() == AlertRecord.MetricType.TOOL_REJECTION_RATE)
                .singleElement().satisfies(a -> {
                    assertThat(a.resource()).isEqualTo("tenant:t/tool-governance");
                    assertThat(a.message()).contains("工具拒绝率异常");
                });
        assertThat(fired).filteredOn(a -> a.metric() == AlertRecord.MetricType.HEARTBEAT_LOSS)
                .singleElement().satisfies(a -> {
                    assertThat(a.resource()).isEqualTo("tenant:t/execution-heartbeat");
                    assertThat(a.message()).contains("心跳丢失");
                });
        assertThat(fired).filteredOn(a -> a.metric() == AlertRecord.MetricType.MODEL_ERROR_RATE)
                .singleElement().satisfies(a -> {
                    assertThat(a.resource()).isEqualTo("tenant:t/model-gateway");
                    assertThat(a.message()).contains("模型调用错误率升高");
                });
        assertThat(engine.activeAlerts()).hasSize(5);

        // 新窗口内指标全部恢复到阈值内，所有告警标记恢复
        clock.advance(Duration.ofMinutes(1));
        Instant recoveryFrom = clock.instant();
        metrics.recordModelCall("t", "a", "m", 10, 1, 1, false, false, false);
        metrics.recordQuotaUtilization("t", 0.1);
        metrics.recordToolDecision("t", "a", "db_query", null, true);
        metrics.recordHeartbeat("t", false, false);
        metrics.recordQueue("t", 0, 0);
        List<AlertRecord> resolved = engine.evaluate("t", recoveryFrom, null);
        assertThat(resolved).hasSize(5);
        assertThat(resolved).allSatisfy(a -> {
            assertThat(a.status()).isEqualTo(AlertStatus.RESOLVED);
            assertThat(a.resolvedAt()).isEqualTo(clock.instant());
            assertThat(a.notifications()).hasSize(2);
            assertThat(a.notifications().get(1).message()).contains("告警恢复");
        });
        assertThat(engine.activeAlerts()).isEmpty();
        assertThat(engine.history()).hasSize(5);

        List<AlertRule> defaults = AlertEngine.defaultRules();
        assertThat(defaults).extracting(AlertRule::metric).containsExactlyInAnyOrder(
                AlertRecord.MetricType.MODEL_ERROR_RATE, AlertRecord.MetricType.QUOTA_UTILIZATION,
                AlertRecord.MetricType.TOOL_REJECTION_RATE, AlertRecord.MetricType.HEARTBEAT_LOSS,
                AlertRecord.MetricType.QUEUE_BACKLOG);
    }
}
