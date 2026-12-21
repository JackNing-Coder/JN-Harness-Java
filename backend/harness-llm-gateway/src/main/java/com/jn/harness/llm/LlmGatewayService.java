package com.jn.harness.llm;

import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.error.HarnessException;
import com.jn.harness.common.trace.TraceContext;
import com.jn.harness.llm.auth.VirtualKey;
import com.jn.harness.llm.auth.VirtualKeyService;
import com.jn.harness.llm.cache.SemanticCache;
import com.jn.harness.llm.metering.MeteringRecord;
import com.jn.harness.llm.metering.MeteringService;
import com.jn.harness.llm.model.ChatMessage;
import com.jn.harness.llm.model.LlmRequest;
import com.jn.harness.llm.model.LlmResponse;
import com.jn.harness.llm.model.ModelCallRequest;
import com.jn.harness.llm.model.ModelResponse;
import com.jn.harness.llm.quota.QuotaPolicy;
import com.jn.harness.llm.quota.QuotaService;
import com.jn.harness.llm.resilience.InvocationOutcome;
import com.jn.harness.llm.resilience.ResilientModelInvoker;
import com.jn.harness.llm.routing.BackendEndpoint;
import com.jn.harness.llm.routing.LogicalModelDefinition;
import com.jn.harness.llm.routing.ModelRegistry;
import com.jn.harness.llm.routing.ModelRouter;
import com.jn.harness.llm.routing.RoutingDecision;
import com.jn.harness.observability.audit.AuditRecord;
import com.jn.harness.observability.audit.AuditService;
import com.jn.harness.observability.metrics.MetricsService;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Consumer;

/**
 * 多租户 LLM 网关主流程：
 * 虚拟 Key 鉴权 → 逻辑模型授权校验 → 逻辑模型解析与场景分流路由 → 配额预检 → 语义缓存查询 →
 * 上游调用（重试/熔断/降级）→ 计量记账 → 返回响应（附带租户、模型、成本与降级元数据）。
 */
public class LlmGatewayService {

    private final VirtualKeyService keys;
    private final ModelRegistry registry;
    private final ModelRouter router;
    private final QuotaService quotas;
    private final SemanticCache cache;
    private final MeteringService metering;
    private final ResilientModelInvoker invoker;
    private final MetricsService metrics;
    private final AuditService auditService;

    public LlmGatewayService(VirtualKeyService keys, ModelRegistry registry, ModelRouter router, QuotaService quotas,
                             SemanticCache cache, MeteringService metering, ResilientModelInvoker invoker) {
        this(keys, registry, router, quotas, cache, metering, invoker, null, null);
    }

    public LlmGatewayService(VirtualKeyService keys, ModelRegistry registry, ModelRouter router, QuotaService quotas,
                             SemanticCache cache, MeteringService metering, ResilientModelInvoker invoker,
                             MetricsService metrics) {
        this(keys, registry, router, quotas, cache, metering, invoker, metrics, null);
    }

    public LlmGatewayService(VirtualKeyService keys, ModelRegistry registry, ModelRouter router, QuotaService quotas,
                             SemanticCache cache, MeteringService metering, ResilientModelInvoker invoker,
                             MetricsService metrics, AuditService auditService) {
        this.keys = keys;
        this.registry = registry;
        this.router = router;
        this.quotas = quotas;
        this.cache = cache;
        this.metering = metering;
        this.invoker = invoker;
        this.metrics = metrics;
        this.auditService = auditService;
    }

    public LlmResponse chat(LlmRequest request) {
        return execute(request, false, null);
    }

    public LlmResponse stream(LlmRequest request, Consumer<String> onChunk) {
        return execute(request, true, onChunk);
    }

    public VirtualKeyService keys() {
        return keys;
    }

    public ModelRegistry registry() {
        return registry;
    }

    public ModelRouter router() {
        return router;
    }

    public QuotaService quotas() {
        return quotas;
    }

    public SemanticCache cache() {
        return cache;
    }

    public MeteringService metering() {
        return metering;
    }

    public ResilientModelInvoker invoker() {
        return invoker;
    }

    private LlmResponse execute(LlmRequest request, boolean stream, Consumer<String> onChunk) {
        if (request == null) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "模型请求不能为空");
        }
        String traceId = request.traceId() == null || request.traceId().isBlank()
                ? TraceContext.currentOrNew() : request.traceId();
        VirtualKey key = keys.authenticate(request.apiKey());
        String tenantId = key.tenantId();

        String logicalModel = request.logicalModel();
        if (logicalModel == null || logicalModel.isBlank()) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "逻辑模型名不能为空");
        }
        if (!key.allowsLogicalModel(logicalModel)) {
            throw new HarnessException(ErrorCode.FORBIDDEN, "虚拟 Key 无权访问逻辑模型: " + logicalModel,
                    Map.<String, Object>of("logicalModel", logicalModel, "keyId", key.keyId()));
        }
        String customTenant = customLogicalModelTenant(logicalModel);
        if (customTenant != null && !customTenant.equals(tenantId)) {
            throw new HarnessException(ErrorCode.FORBIDDEN, "虚拟 Key 无权访问其他租户的自定义逻辑模型: " + logicalModel,
                    Map.<String, Object>of("logicalModel", logicalModel, "keyId", key.keyId()));
        }
        LogicalModelDefinition definition = registry.requireLogicalModel(logicalModel);
        RoutingDecision route = router.route(logicalModel, request.scene());
        try {
            quotas.acquire(tenantId);
        } catch (RuntimeException ex) {
            recordQuotaUtilization(tenantId);
            throw ex;
        }
        recordQuotaUtilization(tenantId);

        String promptText = promptText(request.messages());
        boolean cacheable = definition.semanticCacheEnabled() && request.tools().isEmpty() && !promptText.isBlank();
        if (cacheable) {
            Optional<LlmResponse> cached = cache.lookup(tenantId, logicalModel, promptText);
            if (cached.isPresent()) {
                return handleCacheHit(request, cached.get(), key, tenantId, traceId, route);
            }
        }

        BackendEndpoint primary = route.backend();
        ModelCallRequest callRequest = new ModelCallRequest(primary.backendId(), primary.actualModel(),
                request.messages(), request.temperature(), request.maxTokens(), request.scene(), traceId,
                request.tools());
        long startNanos = System.nanoTime();
        InvocationOutcome outcome;
        try {
            outcome = stream ? invoker.stream(route, callRequest, onChunk) : invoker.invoke(route, callRequest);
        } catch (RuntimeException ex) {
            long latencyMs = (System.nanoTime() - startNanos) / 1_000_000L;
            if (metrics != null) {
                metrics.recordModelCall(tenantId, request.agentId(), primary.actualModel(), latencyMs,
                        0L, 0L, true, false, false);
            }
            recordModelAudit(request, tenantId, logicalModel, primary.actualModel(), traceId, latencyMs,
                    0, 0, false, false, true, primary.backendId(), request.scene(), null,
                    ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage());
            throw ex;
        }
        long latencyMs = (System.nanoTime() - startNanos) / 1_000_000L;

        ModelResponse modelResponse = outcome.response();
        BackendEndpoint usedBackend = outcome.backend();
        int inputTokens = modelResponse.inputTokens();
        int outputTokens = modelResponse.outputTokens();
        int totalTokens = inputTokens + outputTokens;
        quotas.recordTokens(tenantId, totalTokens);
        recordQuotaUtilization(tenantId);
        double cost = computeCost(usedBackend, inputTokens, outputTokens);
        String actualModel = modelResponse.actualModel() == null || modelResponse.actualModel().isBlank()
                ? usedBackend.actualModel() : modelResponse.actualModel();

        metering.record(tenantId, logicalModel, actualModel, usedBackend.backendId(), inputTokens, outputTokens,
                false, 0L, outcome.degraded(), cost);
        if (metrics != null) {
            metrics.recordModelCall(tenantId, request.agentId(), actualModel, latencyMs,
                    inputTokens, outputTokens, false, false, outcome.degraded());
        }
        recordModelAudit(request, tenantId, logicalModel, actualModel, traceId, latencyMs,
                inputTokens, outputTokens, false, outcome.degraded(), false, usedBackend.backendId(),
                request.scene(), cost, null);

        Map<String, Object> metadata = new LinkedHashMap<>();
        if (modelResponse.metadata() != null) {
            modelResponse.metadata().forEach((k, v) -> {
                if (k != null && v != null) {
                    metadata.put(k, v);
                }
            });
        }
        metadata.put("tenantId", tenantId);
        metadata.put("virtualKeyId", key.keyId());
        metadata.put("backendId", usedBackend.backendId());
        metadata.put("provider", usedBackend.provider().name());
        metadata.put("traceId", traceId);
        metadata.put("cost", cost);
        if (request.scene() != null && !request.scene().isBlank()) {
            metadata.put("scene", request.scene());
        }
        metadata.put("sceneMatched", route.sceneMatched());
        metadata.put("attempts", outcome.attempts());
        if (outcome.degraded() && outcome.fallbackFromBackendId() != null) {
            metadata.put("degradedFrom", outcome.fallbackFromBackendId());
        }

        LlmResponse response = new LlmResponse(modelResponse.content(), logicalModel, actualModel,
                usedBackend.backendId(), request.scene(), inputTokens, outputTokens, false, outcome.degraded(),
                modelResponse.finishReason(), metadata, modelResponse.toolCalls());
        if (cacheable && !outcome.degraded() && !response.content().isBlank() && !response.hasToolCalls()
                && !"length".equalsIgnoreCase(response.finishReason())) {
            cache.put(tenantId, logicalModel, promptText, response);
        }
        return response;
    }

    private LlmResponse handleCacheHit(LlmRequest request, LlmResponse hit, VirtualKey key, String tenantId,
                                       String traceId, RoutingDecision route) {
        String logicalModel = request.logicalModel();
        long savedTokens = hit.totalTokens();
        MeteringRecord record = metering.record(tenantId, logicalModel, hit.actualModel(), hit.backendId(),
                0L, 0L, true, savedTokens, false, 0.0d);
        if (metrics != null) {
            metrics.recordModelCall(tenantId, request.agentId(), hit.actualModel(), 0L,
                    0L, 0L, false, true, false);
        }
        recordModelAudit(request, tenantId, logicalModel, hit.actualModel(), traceId, 0L,
                0, 0, true, false, false, hit.backendId(), request.scene(), 0.0d, null);
        Map<String, Object> metadata = new LinkedHashMap<>();
        if (hit.metadata() != null) {
            Object similarity = hit.metadata().get("cacheSimilarity");
            if (similarity != null) {
                metadata.put("cacheSimilarity", similarity);
            }
        }
        metadata.put("tenantId", tenantId);
        metadata.put("virtualKeyId", key.keyId());
        metadata.put("logicalModel", logicalModel);
        if (hit.backendId() != null && !hit.backendId().isBlank()) {
            metadata.put("backendId", hit.backendId());
        }
        metadata.put("traceId", traceId);
        metadata.put("cost", 0.0d);
        metadata.put("sceneMatched", route.sceneMatched());
        metadata.put("savedTokens", savedTokens);
        if (request.scene() != null && !request.scene().isBlank()) {
            metadata.put("scene", request.scene());
        }
        metadata.put("meteringRecordId", record.id());
        String scene = request.scene() != null && !request.scene().isBlank() ? request.scene() : hit.scene();
        return new LlmResponse(hit.content(), logicalModel, hit.actualModel(), hit.backendId(), scene,
                0, 0, true, false, hit.finishReason(), metadata, hit.toolCalls());
    }

    private void recordQuotaUtilization(String tenantId) {
        if (metrics == null || quotas == null || tenantId == null || tenantId.isBlank()) {
            return;
        }
        QuotaPolicy policy = quotas.policy();
        double rpmUtilization = policy.rpm() <= 0L ? 0.0d : (double) quotas.rpmUsed(tenantId) / policy.rpm();
        double tokenUtilization = policy.monthlyTokens() <= 0L ? 0.0d
                : (double) quotas.usedTokens(tenantId) / policy.monthlyTokens();
        double utilization = Math.min(1.0d, Math.max(rpmUtilization, tokenUtilization));
        metrics.recordQuotaUtilization(tenantId, utilization);
    }

    private void recordModelAudit(LlmRequest request, String tenantId, String logicalModel, String actualModel,
                                  String traceId, long latencyMs, int inputTokens, int outputTokens,
                                  boolean cacheHit, boolean degraded, boolean error, String backendId,
                                  String scene, Double cost, String errorMessage) {
        if (auditService == null) {
            return;
        }
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("tenantId", tenantId);
        detail.put("agentId", request.agentId() == null ? "unknown" : request.agentId());
        detail.put("backendId", backendId == null ? "unknown" : backendId);
        detail.put("latencyMs", latencyMs);
        detail.put("inputTokens", inputTokens);
        detail.put("outputTokens", outputTokens);
        detail.put("cacheHit", cacheHit);
        detail.put("degraded", degraded);
        detail.put("success", !error);
        if (scene != null && !scene.isBlank()) {
            detail.put("scene", scene);
        }
        if (cost != null) {
            detail.put("cost", cost);
        }
        if (errorMessage != null) {
            detail.put("error", errorMessage);
        }
        String summary = (error ? "模型调用失败[" : cacheHit ? "模型命中语义缓存[" : "模型调用完成[")
                + logicalModel + " -> " + (actualModel == null ? "unknown" : actualModel) + "]";
        auditService.append(new AuditRecord(null, metadataString(request, "executionId"), tenantId,
                metadataString(request, "userId"), request.agentId(), traceId, AuditService.CATEGORY_MODEL_CALL,
                logicalModel, actualModel, summary, detail, List.of(), null, null, null, null));
    }

    /** 解析 custom:<tenantId>:<configId> 中的租户标识；非自定义逻辑模型或格式非法时返回 null。 */
    private static String customLogicalModelTenant(String logicalModel) {
        if (logicalModel == null || !logicalModel.startsWith("custom:")) {
            return null;
        }
        String rest = logicalModel.substring("custom:".length());
        int separator = rest.indexOf(':');
        if (separator <= 0) {
            return null;
        }
        return rest.substring(0, separator);
    }

    private static String metadataString(LlmRequest request, String key) {
        Object value = request.metadata() == null ? null : request.metadata().get(key);
        if (value instanceof String text && !text.isBlank()) {
            return text;
        }
        return null;
    }

    private static double computeCost(BackendEndpoint backend, int inputTokens, int outputTokens) {
        double cost = inputTokens / 1000.0d * backend.inputPricePer1k()
                + outputTokens / 1000.0d * backend.outputPricePer1k();
        return Math.round(cost * 1_000_000d) / 1_000_000d;
    }

    /** 语义缓存键：仅取用户输入，忽略系统提示词与历史助手/工具消息，避免系统提示词主导相似度导致跨问题误命中。 */
    private static String promptText(List<ChatMessage> messages) {
        if (messages == null || messages.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (ChatMessage message : messages) {
            if (message == null || !"user".equalsIgnoreCase(message.role())) {
                continue;
            }
            String content = message.content();
            if (content == null || content.isBlank()) {
                continue;
            }
            if (sb.length() > 0) {
                sb.append('\n');
            }
            sb.append(content.trim());
        }
        return sb.toString();
    }
}
