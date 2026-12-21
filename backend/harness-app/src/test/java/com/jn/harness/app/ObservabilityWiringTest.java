package com.jn.harness.app;

import com.jn.harness.agent.catalog.AgentCatalog;
import com.jn.harness.agent.execution.AgentRuntimeService;
import com.jn.harness.agent.loop.AgentRequest;
import com.jn.harness.agent.loop.AgentResult;
import com.jn.harness.common.context.ActorRole;
import com.jn.harness.common.error.HarnessException;
import com.jn.harness.observability.alert.AlertEngine;
import com.jn.harness.observability.alert.AlertRecord;
import com.jn.harness.observability.alert.AlertRule;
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
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 阶段 11 全链路可观测装配集成测试：
 * 验证应用上下文已装配 Span 存储与 Tracer、运行指标、结构化日志、链路查询与告警引擎，
 * 真实 Agent 执行可产生可查询的 span 树、审计链路与模型指标，
 * 跨租户日志查询仅平台审计角色可访问并留痕，告警引擎按默认规则触发队列积压告警。
 */
@SpringBootTest(properties = {
        "harness.storage.local-dir=${java.io.tmpdir}/jn-harness-obs-wiring-${random.uuid}",
        "harness.storage.queue-dir=${java.io.tmpdir}/jn-harness-obs-wiring-${random.uuid}/queues"
})
@ActiveProfiles("local")
class ObservabilityWiringTest {

    @Autowired
    private AgentRuntimeService runtimeService;

    @Autowired
    private AgentCatalog agentCatalog;

    @Autowired
    private SpanStore spanStore;

    @Autowired
    private Tracer tracer;

    @Autowired
    private MetricsService metricsService;

    @Autowired
    private StructuredLogCollector logCollector;

    @Autowired
    private TraceQueryService traceQueryService;

    @Autowired
    private AuditService auditService;

    @Autowired
    private AlertEngine alertEngine;

    @Test
    void agentExecutionProducesTraceTreeAuditMetricsAndLogsInWiredContext() {
        String suffix = uniqueSuffix();
        String tenant = "obs-wiring-" + suffix;
        agentCatalog.list().forEach(definition -> agentCatalog.enableForTenant(tenant, definition.agentId()));
        String executionId = "exec-obs-" + suffix;
        String traceId = "trace-obs-" + suffix;

        AgentResult result = runtimeService.execute(AgentRequest.builder()
                .tenantId(tenant)
                .userId("u-obs")
                .agentId("report-gen")
                .input("生成季度经营报告")
                .traceId(traceId)
                .executionId(executionId)
                .build());
        assertThat(result.succeeded()).isTrue();
        assertThat(result.traceId()).isEqualTo(traceId);
        assertThat(spanStore).isNotNull();
        assertThat(tracer).isNotNull();

        // 1. span 树：根 span 与规划/模型/结论子 span 归属同一 trace 与租户
        TraceQueryService.TraceTree tree = traceQueryService.getTrace(traceId, tenant,
                ActorRole.TENANT_USER, "u-obs");
        assertThat(tree.isComplete()).isTrue();
        assertThat(tree.rootSpanId()).isNotBlank();
        assertThat(tree.spans()).extracting(SpanRecord::name)
                .contains(Tracer.SPAN_AGENT_EXECUTION, Tracer.SPAN_PLANNING,
                        Tracer.SPAN_MODEL_REQUEST, Tracer.SPAN_CONCLUSION);
        assertThat(tree.spans()).allMatch(s -> traceId.equals(s.traceId()) && tenant.equals(s.tenantId()));
        SpanRecord root = tree.spans().stream()
                .filter(s -> s.spanId().equals(tree.rootSpanId()))
                .findFirst().orElseThrow();
        assertThat(root.parentSpanId()).isNull();
        assertThat(tree.spans()).filteredOn(s -> Tracer.SPAN_PLANNING.equals(s.name()))
                .singleElement().satisfies(s -> assertThat(s.parentSpanId()).isEqualTo(root.spanId()));

        // 2. 审计链路：规划、模型调用与结论审计均可按执行标识查询
        List<AuditRecord> chain = auditService.queryByExecution(executionId, tenant,
                ActorRole.TENANT_USER, "u-obs");
        assertThat(chain).extracting(AuditRecord::category)
                .contains(AuditService.CATEGORY_PLAN, AuditService.CATEGORY_MODEL_CALL,
                        AuditService.CATEGORY_CONCLUSION);
        assertThat(chain).allMatch(r -> tenant.equals(r.tenantId()) && traceId.equals(r.traceId())
                && executionId.equals(r.executionId()));

        // 3. 运行指标：模型调用延迟/token 按租户、Agent 与模型聚合
        MetricsSnapshot snapshot = metricsService.aggregate(tenant, null, null);
        assertThat(snapshot.modelCalls()).isEqualTo(1);
        assertThat(snapshot.modelErrors()).isZero();
        assertThat(snapshot.totalTokens()).isEqualTo(result.totalTokens());
        assertThat(snapshot.byAgent()).containsKey("report-gen");
        assertThat(snapshot.byModel()).containsKey("qwen2.5-72b-stub");

        // 4. 结构化日志：执行阶段日志与手动日志均按 trace_id 聚合，脱敏生效；跨租户仅审计角色可访问并留痕
        LogEntry entry = logCollector.log(traceId, tenant, "wiring", "INFO",
                "模型调用 apiKey=sk-wiring-secret-123456",
                Map.of("credential", "cred.v1.wiring.secret", "component", "gateway"));
        assertThat(entry.message()).doesNotContain("sk-wiring-secret-123456").contains("***");
        assertThat(entry.fields().get("credential")).isEqualTo("***");

        List<LogEntry> traceLogs = logCollector.queryByTrace(traceId, tenant, ActorRole.TENANT_USER);
        assertThat(traceLogs).extracting(LogEntry::component).contains("wiring", "agent-loop");
        assertThat(traceLogs).allMatch(e -> traceId.equals(e.traceId()) && tenant.equals(e.tenantId()));

        // F-02：Agent Loop 各执行阶段自动写入结构化日志，携带执行关联元数据且不落敏感负载字段
        List<LogEntry> agentLogs = traceLogs.stream()
                .filter(e -> "agent-loop".equals(e.component())).toList();
        assertThat(agentLogs).isNotEmpty();
        assertThat(agentLogs).allMatch(e -> executionId.equals(e.fields().get("executionId"))
                && "report-gen".equals(e.fields().get("agentId"))
                && !e.message().contains("生成季度经营报告"));
        assertThat(agentLogs).extracting(e -> String.valueOf(e.fields().get("eventType")))
                .contains("EXECUTION_STARTED", "PLANNING", "MODEL_REQUEST", "CONCLUSION", "EXECUTION_FINISHED");
        assertThat(agentLogs).allMatch(e -> List.of("input", "arguments", "content", "conclusion",
                        "evidence", "metadata").stream().noneMatch(key -> e.fields().containsKey(key)));

        assertThatThrownBy(() -> logCollector.queryByTrace(traceId, "tenant-other", ActorRole.TENANT_USER))
                .isInstanceOf(HarnessException.class);
        assertThat(logCollector.queryByTrace(traceId, "tenant-platform",
                ActorRole.PLATFORM_AUDITOR, "auditor-wiring"))
                .extracting(LogEntry::component).contains("wiring", "agent-loop");
        assertThat(auditService.findByCategory(AuditService.CATEGORY_CROSS_TENANT_ACCESS)).isNotEmpty();
    }

    @Test
    void alertEngineBeanWiresDefaultRulesAndTriggersQueueBacklog() {
        String suffix = uniqueSuffix();
        String tenant = "obs-alert-" + suffix;
        assertThat(alertEngine.rules()).hasSize(5);
        assertThat(alertEngine.rules()).extracting(AlertRule::metric)
                .containsExactlyInAnyOrderElementsOf(List.of(AlertRecord.MetricType.values()));

        metricsService.recordQueue(tenant, 30, 100);
        // 默认队列积压规则 breachSamples=2：第 1 次 breach 不触发
        assertThat(alertEngine.evaluate(tenant, null, null)).isEmpty();
        List<AlertRecord> fired = alertEngine.evaluate(tenant, null, null);
        assertThat(fired).singleElement().satisfies(alert -> {
            assertThat(alert.ruleName()).isEqualTo("queue-backlog");
            assertThat(alert.metric()).isEqualTo(AlertRecord.MetricType.QUEUE_BACKLOG);
            assertThat(alert.tenantId()).isEqualTo(tenant);
            assertThat(alert.resource()).isEqualTo("tenant:" + tenant + "/session-queue");
            assertThat(alert.status().name()).isEqualTo("FIRING");
            assertThat(alert.notifications()).hasSize(1);
            assertThat(alert.notifications().get(0).receiver()).isEqualTo("platform-ops");
        });
    }

    private static String uniqueSuffix() {
        return UUID.randomUUID().toString().replace("-", "").substring(0, 8);
    }
}
