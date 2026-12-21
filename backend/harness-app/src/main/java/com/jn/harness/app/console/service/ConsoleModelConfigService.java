package com.jn.harness.app.console.service;

import com.jn.harness.app.console.dto.ConsoleListDto;
import com.jn.harness.app.console.dto.ModelConfigDto;
import com.jn.harness.app.console.dto.ModelConfigRequest;
import com.jn.harness.app.console.dto.ModelConfigTestResultDto;
import com.jn.harness.app.console.web.ConsoleRequestContext;
import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.error.HarnessException;
import com.jn.harness.llm.LlmGatewayService;
import com.jn.harness.llm.client.DeterministicStubModelClient;
import com.jn.harness.llm.client.ModelClient;
import com.jn.harness.llm.client.OpenAiCompatibleConfig;
import com.jn.harness.llm.client.OpenAiCompatibleModelClient;
import com.jn.harness.llm.model.ChatMessage;
import com.jn.harness.llm.model.ModelCallRequest;
import com.jn.harness.llm.model.ModelResponse;
import com.jn.harness.llm.resilience.ResilientModelInvoker;
import com.jn.harness.llm.routing.BackendEndpoint;
import com.jn.harness.llm.routing.LogicalModelDefinition;
import com.jn.harness.llm.routing.ModelProvider;
import com.jn.harness.llm.routing.ModelRegistry;
import com.jn.harness.observability.audit.AuditService;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/**
 * 用户自定义大模型配置服务：按租户提供配置 CRUD、启停、测试连接与网关路由注册/注销，
 * 列表与测试结果仅返回掩码 API Key，变更写 CONSOLE_ACTION 审计（不含明文）。
 */
@Service
public class ConsoleModelConfigService {

    private static final Logger log = LoggerFactory.getLogger(ConsoleModelConfigService.class);

    private static final String RESOURCE_NAME = "大模型配置";
    private static final String CONSOLE_AGENT_ID = "console-llm";
    private static final String PROVIDER_LOCAL_STUB = "local-stub";
    private static final Duration CLIENT_TIMEOUT = Duration.ofSeconds(30);

    public static final String ACTION_CREATED = "MODEL_CONFIG_CREATED";
    public static final String ACTION_UPDATED = "MODEL_CONFIG_UPDATED";
    public static final String ACTION_DELETED = "MODEL_CONFIG_DELETED";
    public static final String ACTION_ENABLED = "MODEL_CONFIG_ENABLED";
    public static final String ACTION_DISABLED = "MODEL_CONFIG_DISABLED";
    public static final String ACTION_TESTED = "MODEL_CONFIG_TESTED";

    private static final Map<String, ProviderPreset> PRESETS = Map.of(
            "deepseek", new ProviderPreset(ModelProvider.DEEPSEEK, "https://api.deepseek.com/v1", false),
            "qwen", new ProviderPreset(ModelProvider.QWEN, "https://dashscope.aliyuncs.com/compatible-mode/v1", false),
            "openai-compatible", new ProviderPreset(ModelProvider.DEEPSEEK, null, true),
            "sglang-triton", new ProviderPreset(ModelProvider.SGLANG_TRITON, "http://localhost:8000/v1", false),
            PROVIDER_LOCAL_STUB, new ProviderPreset(ModelProvider.LOCAL_STUB, "stub://local", false));

    private final ConsoleModelConfigStore store;
    private final LlmGatewayService gateway;
    private final AuditService auditService;
    private final ObjectProvider<ConsoleLlmModeService> llmModeServiceProvider;

    public ConsoleModelConfigService(ConsoleModelConfigStore store, LlmGatewayService gateway,
                                     AuditService auditService,
                                     ObjectProvider<ConsoleLlmModeService> llmModeServiceProvider) {
        this.store = store;
        this.gateway = gateway;
        this.auditService = auditService;
        this.llmModeServiceProvider = llmModeServiceProvider;
    }

    /** 启动时恢复所有已启用配置的网关路由；单条恢复失败记录告警但不阻断启动。 */
    @PostConstruct
    public void restoreRoutes() {
        for (ModelConfigRecord record : store.all()) {
            if (!record.enabled()) {
                continue;
            }
            try {
                applyRoute(record);
            } catch (RuntimeException ex) {
                log.warn("恢复大模型配置路由失败: configId={} ({})", record.configId(), ex.getMessage());
            }
        }
    }

    // ------------------------------------------------------------------ 查询 / 创建 / 更新 / 删除

    public ConsoleListDto<ModelConfigDto> list(ConsoleRequestContext context) {
        List<ModelConfigDto> items = store.byTenant(context.tenantId()).stream()
                .sorted(Comparator
                        .comparing(ModelConfigRecord::createdAt, Comparator.nullsLast(Comparator.reverseOrder()))
                        .thenComparing(ModelConfigRecord::configId, Comparator.nullsLast(Comparator.naturalOrder())))
                .map(ModelConfigDto::from)
                .toList();
        return ConsoleListDto.of(items);
    }

    public ModelConfigDto create(ConsoleRequestContext context, ModelConfigRequest request) {
        ValidatedConfig config = validate(request, null);
        String tenantId = context.tenantId();
        if (store.findByTenantAndName(tenantId, config.name()).isPresent()) {
            throw duplicateName(config.name());
        }
        Instant now = Instant.now();
        boolean enabled = request.enabled() == null || request.enabled();
        ModelConfigRecord record = new ModelConfigRecord(UUID.randomUUID().toString(), tenantId, config.name(),
                config.provider(), config.baseUrl(), config.model(), config.apiKey(), enabled, now, now);
        store.put(record);
        if (enabled) {
            applyRoute(record);
        }
        recordAudit(context, ACTION_CREATED, record, "控制台创建大模型配置: " + record.name());
        return ModelConfigDto.from(record);
    }

    public ModelConfigDto update(ConsoleRequestContext context, String configId, ModelConfigRequest request) {
        String id = requireText(configId, "configId", "配置标识不能为空");
        ModelConfigRecord existing = requireTenantConfig(context, id);
        ValidatedConfig config = validate(request, existing);
        store.findByTenantAndName(context.tenantId(), config.name())
                .filter(other -> !id.equals(other.configId()))
                .ifPresent(other -> {
                    throw duplicateName(config.name());
                });
        boolean enabled = request.enabled() == null ? existing.enabled() : request.enabled();
        Instant now = Instant.now();
        ModelConfigRecord updated = new ModelConfigRecord(existing.configId(), existing.tenantId(), config.name(),
                config.provider(), config.baseUrl(), config.model(), config.apiKey(), enabled,
                existing.createdAt() == null ? now : existing.createdAt(), now);
        if (!enabled) {
            triggerModeFallback(context, "CONFIG_DISABLED", id);
        } else if (isLocalStub(config.provider())) {
            triggerModeFallback(context, "CONFIG_CHANGED_TO_LOCAL_STUB", id);
        }
        store.put(updated);
        if (enabled) {
            applyRoute(updated);
            if (!isLocalStub(config.provider())) {
                triggerModeRebind(context, id);
            }
        } else {
            unregisterRoute(updated);
        }
        recordAudit(context, ACTION_UPDATED, updated, "控制台更新大模型配置: " + updated.name());
        return ModelConfigDto.from(updated);
    }

    public ModelConfigDto delete(ConsoleRequestContext context, String configId) {
        String id = requireText(configId, "configId", "配置标识不能为空");
        ModelConfigRecord existing = requireTenantConfig(context, id);
        triggerModeFallback(context, "CONFIG_DELETED", id);
        store.remove(id);
        unregisterRoute(existing);
        recordAudit(context, ACTION_DELETED, existing, "控制台删除大模型配置: " + existing.name());
        return ModelConfigDto.from(existing);
    }

    public ModelConfigDto enable(ConsoleRequestContext context, String configId) {
        String id = requireText(configId, "configId", "配置标识不能为空");
        ModelConfigRecord existing = requireTenantConfig(context, id);
        Instant now = Instant.now();
        ModelConfigRecord enabled = new ModelConfigRecord(existing.configId(), existing.tenantId(), existing.name(),
                existing.provider(), existing.baseUrl(), existing.model(), existing.apiKey(), true,
                existing.createdAt() == null ? now : existing.createdAt(), now);
        store.put(enabled);
        applyRoute(enabled);
        recordAudit(context, ACTION_ENABLED, enabled, "控制台启用大模型配置: " + enabled.name());
        return ModelConfigDto.from(enabled);
    }

    public ModelConfigDto disable(ConsoleRequestContext context, String configId) {
        String id = requireText(configId, "configId", "配置标识不能为空");
        ModelConfigRecord existing = requireTenantConfig(context, id);
        Instant now = Instant.now();
        ModelConfigRecord disabled = new ModelConfigRecord(existing.configId(), existing.tenantId(), existing.name(),
                existing.provider(), existing.baseUrl(), existing.model(), existing.apiKey(), false,
                existing.createdAt() == null ? now : existing.createdAt(), now);
        triggerModeFallback(context, "CONFIG_DISABLED", id);
        store.put(disabled);
        unregisterRoute(disabled);
        recordAudit(context, ACTION_DISABLED, disabled, "控制台停用大模型配置: " + disabled.name());
        return ModelConfigDto.from(disabled);
    }

    // ------------------------------------------------------------------ 测试连接

    public ModelConfigTestResultDto test(ConsoleRequestContext context, String configId) {
        String id = requireText(configId, "configId", "配置标识不能为空");
        ModelConfigRecord record = requireTenantConfig(context, id);
        String backendId = backendId(record.configId());
        ModelConfigTestResultDto result;
        long startNanos = System.nanoTime();
        try {
            ModelClient client = buildClient(record);
            ModelCallRequest callRequest = new ModelCallRequest(backendId, record.model(),
                    List.of(ChatMessage.system("ping"), ChatMessage.user("ping")), 0.0d, 16, null,
                    context.traceId());
            ModelResponse response = client.chat(callRequest);
            long durationMs = (System.nanoTime() - startNanos) / 1_000_000L;
            String actualModel = response.actualModel() == null || response.actualModel().isBlank()
                    ? record.model() : response.actualModel();
            result = new ModelConfigTestResultDto(record.configId(), true, durationMs, actualModel, backendId,
                    null, null);
        } catch (RuntimeException ex) {
            long durationMs = (System.nanoTime() - startNanos) / 1_000_000L;
            String errorCode = ex instanceof HarnessException harness
                    ? harness.errorCode().name() : ErrorCode.INTERNAL_ERROR.name();
            String rawMessage = ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage();
            result = new ModelConfigTestResultDto(record.configId(), false, durationMs, null, backendId,
                    sanitizeMessage(rawMessage, record.apiKey()), errorCode);
        }
        recordAudit(context, ACTION_TESTED, record,
                (result.ok() ? "控制台测试大模型配置连接成功: " : "控制台测试大模型配置连接失败: ") + record.name());
        return result;
    }

    // ------------------------------------------------------------------ 路由注册 / 注销

    /** 注册自定义配置对应的后端、逻辑模型与客户端；注册前先注销旧条目避免残留。 */
    public void applyRoute(ModelConfigRecord record) {
        if (record == null) {
            return;
        }
        String backendId = backendId(record.configId());
        String logicalModelId = ModelConfigDto.logicalModelId(record.tenantId(), record.configId());
        ModelProvider provider = modelProvider(record.provider());
        ModelRegistry registry = gateway.registry();
        ResilientModelInvoker invoker = gateway.invoker();
        registry.unregisterLogicalModel(logicalModelId);
        registry.unregisterBackend(backendId);
        invoker.unregisterClient(backendId);
        BackendEndpoint endpoint = new BackendEndpoint(backendId, provider, record.baseUrl(), record.model(),
                record.apiKey(), 0d, 0d);
        ModelClient client = buildClient(record);
        registry.registerBackend(endpoint);
        registry.registerLogicalModel(LogicalModelDefinition.of(logicalModelId, backendId)
                .withSemanticCacheEnabled(false));
        invoker.registerClient(backendId, client);
    }

    /** 依次注销逻辑模型、后端端点与模型客户端（同步清理熔断器）。 */
    public void unregisterRoute(ModelConfigRecord record) {
        if (record == null) {
            return;
        }
        String backendId = backendId(record.configId());
        String logicalModelId = ModelConfigDto.logicalModelId(record.tenantId(), record.configId());
        gateway.registry().unregisterLogicalModel(logicalModelId);
        gateway.registry().unregisterBackend(backendId);
        gateway.invoker().unregisterClient(backendId);
    }

    // ------------------------------------------------------------------ 内部辅助

    /** 当前平台远端配置停用/删除/改为 local-stub 前，先触发平台默认调用模式自动回退 stub。 */
    private void triggerModeFallback(ConsoleRequestContext context, String reason, String configId) {
        ConsoleLlmModeService modeService = llmModeServiceProvider.getIfAvailable();
        if (modeService != null && modeService.isRemoteModeFor(configId)) {
            modeService.fallbackToStub(context, reason, configId);
        }
    }

    /** 平台远端配置更新且保持启用后，通知模式服务重建 platform-remote 路由并清空语义缓存。 */
    private void triggerModeRebind(ConsoleRequestContext context, String configId) {
        ConsoleLlmModeService modeService = llmModeServiceProvider.getIfAvailable();
        if (modeService != null) {
            modeService.rebindPlatformRemote(context, configId);
        }
    }

    private ModelConfigRecord requireTenantConfig(ConsoleRequestContext context, String configId) {
        ModelConfigRecord record = store.find(configId)
                .orElseThrow(() -> ConsoleRequestContext.notFound(RESOURCE_NAME, configId));
        context.requireSameTenant(record.tenantId(), RESOURCE_NAME, configId);
        return record;
    }

    private ValidatedConfig validate(ModelConfigRequest request, ModelConfigRecord existing) {
        if (request == null) {
            throw validation("body", "请求体不能为空");
        }
        String name = requireText(request.name(), "name", "配置名称不能为空");
        String provider = normalizeProvider(request.provider());
        String model = requireText(request.model(), "model", "模型名称不能为空");
        ProviderPreset preset = PRESETS.get(provider);
        if (preset == null) {
            throw validation("provider", "不支持的 Provider: " + provider);
        }
        String baseUrl = blankToNull(request.baseUrl());
        if (preset.baseUrlRequired() && baseUrl == null) {
            throw validation("baseUrl", "openai-compatible 必须提供 baseUrl");
        }
        if (baseUrl == null) {
            baseUrl = preset.defaultBaseUrl();
        }
        String apiKey;
        if (isLocalStub(provider)) {
            apiKey = "";
            if (baseUrl == null || baseUrl.isBlank()) {
                baseUrl = preset.defaultBaseUrl();
            }
        } else {
            if (!startsWithHttp(baseUrl)) {
                throw validation("baseUrl", "baseUrl 必须以 http:// 或 https:// 开头");
            }
            String providedKey = blankToNull(request.apiKey());
            if (providedKey == null) {
                if (existing == null || !hasText(existing.apiKey())) {
                    throw validation("apiKey", "非 local-stub 配置必须提供 apiKey");
                }
                apiKey = existing.apiKey();
            } else {
                apiKey = providedKey;
            }
        }
        return new ValidatedConfig(name, provider, baseUrl, model, apiKey);
    }

    private ModelClient buildClient(ModelConfigRecord record) {
        ModelProvider provider = modelProvider(record.provider());
        if (provider == ModelProvider.LOCAL_STUB) {
            return new DeterministicStubModelClient();
        }
        return new OpenAiCompatibleModelClient(new OpenAiCompatibleConfig(provider, record.baseUrl(),
                record.apiKey(), record.model(), CLIENT_TIMEOUT));
    }

    private void recordAudit(ConsoleRequestContext context, String action, ModelConfigRecord record,
                             String summary) {
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("action", action);
        detail.put("configId", record.configId());
        detail.put("name", record.name());
        detail.put("provider", record.provider());
        detail.put("model", record.model());
        detail.put("enabled", record.enabled());
        context.audit(auditService, "console-model-config-" + record.configId(), CONSOLE_AGENT_ID, summary, detail);
    }

    private static String sanitizeMessage(String message, String apiKey) {
        if (message == null || apiKey == null || apiKey.isBlank()) {
            return message;
        }
        return message.replace(apiKey, ModelConfigDto.maskApiKey(apiKey));
    }

    private static String backendId(String configId) {
        return ModelRegistry.CONSOLE_USER_BACKEND_PREFIX + configId;
    }

    private static ModelProvider modelProvider(String provider) {
        if (provider == null || provider.isBlank()) {
            throw validation("provider", "Provider 不能为空");
        }
        ProviderPreset preset = PRESETS.get(provider.trim().toLowerCase(Locale.ROOT));
        if (preset == null) {
            throw validation("provider", "不支持的 Provider: " + provider);
        }
        return preset.modelProvider();
    }

    private static String normalizeProvider(String provider) {
        String value = requireText(provider, "provider", "Provider 不能为空");
        return value.toLowerCase(Locale.ROOT);
    }

    private static boolean isLocalStub(String provider) {
        return PROVIDER_LOCAL_STUB.equals(provider);
    }

    private static boolean startsWithHttp(String baseUrl) {
        String lower = baseUrl.toLowerCase(Locale.ROOT);
        return lower.startsWith("http://") || lower.startsWith("https://");
    }

    private static HarnessException duplicateName(String name) {
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("field", "name");
        details.put("name", name);
        return new HarnessException(ErrorCode.CONFLICT, "同名大模型配置已存在: " + name, details);
    }

    private static String requireText(String value, String field, String message) {
        if (!hasText(value)) {
            throw validation(field, message);
        }
        return value.trim();
    }

    private static boolean hasText(String value) {
        return value != null && !value.isBlank();
    }

    private static String blankToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private static HarnessException validation(String field, String message) {
        return new HarnessException(ErrorCode.VALIDATION_ERROR, message, Map.<String, Object>of("field", field));
    }

    private record ProviderPreset(ModelProvider modelProvider, String defaultBaseUrl, boolean baseUrlRequired) {
    }

    private record ValidatedConfig(String name, String provider, String baseUrl, String model, String apiKey) {
    }
}
