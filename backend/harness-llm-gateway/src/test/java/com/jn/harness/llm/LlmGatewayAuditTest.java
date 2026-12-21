package com.jn.harness.llm;

import com.jn.harness.common.context.ActorRole;
import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.error.HarnessException;
import com.jn.harness.llm.auth.VirtualKey;
import com.jn.harness.llm.auth.VirtualKeyService;
import com.jn.harness.llm.cache.SemanticCache;
import com.jn.harness.llm.client.DeterministicStubModelClient;
import com.jn.harness.llm.client.ModelClient;
import com.jn.harness.llm.metering.MeteringService;
import com.jn.harness.llm.model.ChatMessage;
import com.jn.harness.llm.model.LlmRequest;
import com.jn.harness.llm.model.LlmResponse;
import com.jn.harness.llm.model.ModelCallRequest;
import com.jn.harness.llm.model.ModelResponse;
import com.jn.harness.llm.quota.QuotaPolicy;
import com.jn.harness.llm.quota.QuotaService;
import com.jn.harness.llm.resilience.ResiliencePolicy;
import com.jn.harness.llm.resilience.ResilientModelInvoker;
import com.jn.harness.llm.routing.BackendEndpoint;
import com.jn.harness.llm.routing.LogicalModelDefinition;
import com.jn.harness.llm.routing.ModelRegistry;
import com.jn.harness.llm.routing.ModelRouter;
import com.jn.harness.observability.audit.AuditRecord;
import com.jn.harness.observability.audit.AuditService;
import com.jn.harness.observability.metrics.MetricsService;
import com.jn.harness.observability.metrics.MetricsSnapshot;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 阶段 11（11.2 / 11.3）测试：LLM 网关模型调用审计要素完整、租户隔离与跨租户留痕，并同步采集运行指标。 */
class LlmGatewayAuditTest {

    private static final Clock FIXED = Clock.fixed(Instant.parse("2026-12-18T08:00:00Z"), ZoneOffset.UTC);

    private static final class ThrowingModelClient implements ModelClient {
        @Override
        public ModelResponse chat(ModelCallRequest request) {
            throw new HarnessException(ErrorCode.MODEL_UPSTREAM_ERROR, "上游不可用");
        }

        @Override
        public ModelResponse stream(ModelCallRequest request, Consumer<String> onChunk) {
            return chat(request);
        }
    }

    @Test
    void recordsModelCallAuditChainAndMetricsForSuccessfulCall() {
        VirtualKeyService keys = new VirtualKeyService(FIXED);
        VirtualKey key = keys.issue("tenant-a", Set.of("*"));
        ModelRegistry registry = new ModelRegistry();
        ResilientModelInvoker invoker = new ResilientModelInvoker(ResiliencePolicy.defaults(), FIXED);
        registry.registerBackend(BackendEndpoint.stub("stub-1", "stub-model-1"));
        invoker.registerClient("stub-1", new DeterministicStubModelClient());
        registry.registerLogicalModel(LogicalModelDefinition.of("report-gen", "stub-1"));
        AuditService audit = new AuditService(FIXED);
        MetricsService metrics = new MetricsService(FIXED);
        LlmGatewayService gateway = new LlmGatewayService(keys, registry, new ModelRouter(registry),
                new QuotaService(QuotaPolicy.DEFAULT, FIXED), new SemanticCache(), new MeteringService(FIXED),
                invoker, metrics, audit);

        LlmRequest request = new LlmRequest(key.apiKey(), "report-gen", "report-draft",
                List.of(ChatMessage.user("生成报告")), 0.7, 128, false, "report-agent", "trace-llm-1",
                Map.of("executionId", "exec-llm-1", "userId", "u-1"));
        LlmResponse response = gateway.chat(request);
        assertThat(response.logicalModel()).isEqualTo("report-gen");
        assertThat(response.actualModel()).isEqualTo("stub-model-1");

        List<AuditRecord> records = audit.queryByExecution("exec-llm-1", "tenant-a", ActorRole.TENANT_USER, "u-1");
        assertThat(records).hasSize(1);
        AuditRecord record = records.get(0);
        assertThat(record.id()).startsWith("audit-");
        assertThat(record.category()).isEqualTo(AuditService.CATEGORY_MODEL_CALL);
        assertThat(record.tenantId()).isEqualTo("tenant-a");
        assertThat(record.userId()).isEqualTo("u-1");
        assertThat(record.agentId()).isEqualTo("report-agent");
        assertThat(record.traceId()).isEqualTo("trace-llm-1");
        assertThat(record.logicalModel()).isEqualTo("report-gen");
        assertThat(record.actualModel()).isEqualTo("stub-model-1");
        assertThat(record.summary()).contains("report-gen").contains("stub-model-1");
        assertThat(record.timestamp()).isNotNull();
        assertThat(record.detail()).containsEntry("backendId", "stub-1")
                .containsEntry("scene", "report-draft")
                .containsEntry("success", true)
                .containsEntry("cacheHit", false)
                .containsEntry("degraded", false)
                .containsEntry("inputTokens", response.inputTokens())
                .containsEntry("outputTokens", response.outputTokens())
                .containsKeys("latencyMs", "cost");

        // 跨租户查询强制审计角色，越界拒绝且不产生留痕
        assertThatThrownBy(() -> audit.queryByExecution("exec-llm-1", "tenant-b", ActorRole.TENANT_USER, "u-2"))
                .isInstanceOf(HarnessException.class)
                .satisfies(ex -> assertThat(((HarnessException) ex).errorCode()).isEqualTo(ErrorCode.FORBIDDEN));
        assertThat(audit.findByCategory(AuditService.CATEGORY_CROSS_TENANT_ACCESS)).isEmpty();
        assertThat(audit.queryByExecution("exec-llm-1", "tenant-platform", ActorRole.PLATFORM_AUDITOR, "auditor-1"))
                .hasSize(1);
        assertThat(audit.findByCategory(AuditService.CATEGORY_CROSS_TENANT_ACCESS)).hasSize(1);

        // 指标同步采集模型调用延迟与 token，可按 Agent/模型聚合
        MetricsSnapshot snapshot = metrics.aggregate("tenant-a", null, null);
        assertThat(snapshot.modelCalls()).isEqualTo(1);
        assertThat(snapshot.modelErrors()).isZero();
        assertThat(snapshot.totalTokens()).isEqualTo(response.totalTokens());
        assertThat(snapshot.byAgent()).containsKey("report-agent");
        assertThat(snapshot.byModel()).containsKey("stub-model-1");
    }

    @Test
    void recordsFailedModelCallAuditWithErrorDetail() {
        VirtualKeyService keys = new VirtualKeyService(FIXED);
        VirtualKey key = keys.issue("tenant-a", Set.of("*"));
        ModelRegistry registry = new ModelRegistry();
        ResilientModelInvoker invoker = new ResilientModelInvoker(
                new ResiliencePolicy(1, Duration.ZERO, 1, Duration.ofSeconds(10)), FIXED);
        registry.registerBackend(BackendEndpoint.stub("bad-1", "bad-model"));
        invoker.registerClient("bad-1", new ThrowingModelClient());
        registry.registerLogicalModel(LogicalModelDefinition.of("broken-model", "bad-1"));
        AuditService audit = new AuditService(FIXED);
        MetricsService metrics = new MetricsService(FIXED);
        LlmGatewayService gateway = new LlmGatewayService(keys, registry, new ModelRouter(registry),
                new QuotaService(QuotaPolicy.DEFAULT, FIXED), new SemanticCache(), new MeteringService(FIXED),
                invoker, metrics, audit);

        LlmRequest request = new LlmRequest(key.apiKey(), "broken-model", null,
                List.of(ChatMessage.user("你好")), 0.7, 64, false, "rag-agent", "trace-llm-err",
                Map.of("executionId", "exec-llm-err", "userId", "u-1"));
        assertThatThrownBy(() -> gateway.chat(request)).isInstanceOf(HarnessException.class);

        List<AuditRecord> records = audit.queryByExecution("exec-llm-err", "tenant-a", ActorRole.TENANT_USER, "u-1");
        assertThat(records).hasSize(1);
        AuditRecord record = records.get(0);
        assertThat(record.category()).isEqualTo(AuditService.CATEGORY_MODEL_CALL);
        assertThat(record.tenantId()).isEqualTo("tenant-a");
        assertThat(record.userId()).isEqualTo("u-1");
        assertThat(record.agentId()).isEqualTo("rag-agent");
        assertThat(record.traceId()).isEqualTo("trace-llm-err");
        assertThat(record.logicalModel()).isEqualTo("broken-model");
        assertThat(record.actualModel()).isEqualTo("bad-model");
        assertThat(record.summary()).contains("失败").contains("broken-model");
        assertThat(record.detail()).containsEntry("success", false)
                .containsEntry("cacheHit", false)
                .containsEntry("backendId", "bad-1");
        assertThat(record.detail().get("error")).isNotNull();

        MetricsSnapshot snapshot = metrics.aggregate("tenant-a", null, null);
        assertThat(snapshot.modelCalls()).isEqualTo(1);
        assertThat(snapshot.modelErrors()).isEqualTo(1);
    }
}
