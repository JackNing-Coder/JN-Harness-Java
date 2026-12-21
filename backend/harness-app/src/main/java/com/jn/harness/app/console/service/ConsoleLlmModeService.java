package com.jn.harness.app.console.service;

import com.jn.harness.app.console.dto.LlmModeDto;
import com.jn.harness.app.console.dto.LlmModeRequest;
import com.jn.harness.app.console.web.ConsoleRequestContext;
import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.error.HarnessException;
import com.jn.harness.llm.LlmGatewayService;
import com.jn.harness.llm.client.OpenAiCompatibleConfig;
import com.jn.harness.llm.client.OpenAiCompatibleModelClient;
import com.jn.harness.llm.resilience.ResilientModelInvoker;
import com.jn.harness.llm.routing.BackendEndpoint;
import com.jn.harness.llm.routing.LogicalModelDefinition;
import com.jn.harness.llm.routing.ModelProvider;
import com.jn.harness.llm.routing.ModelRegistry;
import com.jn.harness.observability.audit.AuditService;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.DependsOn;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.locks.ReentrantLock;

/**
 * 平台默认调用模式服务：进程级全局开关（stub / openai-compatible），决定未指定模型时的平台默认路由。
 * 启动在 ConsoleModelConfigService 恢复启用路由之后应用持久化设置，并保存 6 个内置逻辑模型的路由快照；
 * 切换模式在锁内串行执行路由重绑与注销，切换成功后清空语义缓存。
 */
@Service
@DependsOn("consoleModelConfigService")
public class ConsoleLlmModeService {

    private static final Logger log = LoggerFactory.getLogger(ConsoleLlmModeService.class);

    private static final String RESOURCE_NAME = "大模型配置";
    private static final String CONSOLE_AGENT_ID = "console-llm";
    private static final String PROVIDER_LOCAL_STUB = "local-stub";
    private static final Duration CLIENT_TIMEOUT = Duration.ofSeconds(30);
    private static final String EXECUTION_ID = "console-llm-mode";

    public static final String MODE_STUB = "stub";
    public static final String MODE_OPENAI_COMPATIBLE = "openai-compatible";
    public static final String ACTION_CHANGED = "LLM_MODE_CHANGED";
    public static final String ACTION_FALLBACK = "LLM_MODE_FALLBACK";
    public static final String ACTION_REBOUND = "LLM_MODE_REBOUND";

    private static final List<String> BUILTIN_LOGICAL_MODELS = List.of(
            "report-gen", "rag-chat", "customer-followup", "stress-orchestration", "defect-triage", "case-heal");

    private final ConsoleModelConfigStore configStore;
    private final ConsoleLlmModeStore modeStore;
    private final LlmGatewayService gateway;
    private final AuditService auditService;
    private final String configuredDefaultMode;
    private final ReentrantLock lock = new ReentrantLock();
    private final Map<String, LogicalModelDefinition> builtinSnapshots = new LinkedHashMap<>();

    private volatile String currentMode = MODE_STUB;
    private volatile String platformModelConfigId;
    private volatile Instant updatedAt;

    public ConsoleLlmModeService(ConsoleModelConfigStore configStore, ConsoleLlmModeStore modeStore,
                                 LlmGatewayService gateway, AuditService auditService,
                                 @Value("${harness.llm.mode:stub}") String configuredDefaultMode) {
        this.configStore = configStore;
        this.modeStore = modeStore;
        this.gateway = gateway;
        this.auditService = auditService;
        this.configuredDefaultMode = configuredDefaultMode;
    }

    /** 启动时应用持久化模式设置；快照缺失或引用配置失效时告警并回退 stub，不阻断启动。 */
    @PostConstruct
    public void applyOnStartup() {
        lock.lock();
        try {
            captureBuiltinSnapshotsLocked();
            LlmModeState persisted = modeStore.state().orElse(null);
            if (persisted == null) {
                applyFirstStartDefaultLocked();
            } else {
                applyPersistedLocked(persisted);
            }
        } catch (RuntimeException ex) {
            log.warn("应用平台默认调用模式失败，回退 stub: {}", ex.getMessage());
            safeRestoreStubLocked();
            currentMode = MODE_STUB;
            platformModelConfigId = null;
            updatedAt = Instant.now();
            safeClearCache();
        } finally {
            lock.unlock();
        }
    }

    /** 当前平台默认调用模式视图。 */
    public LlmModeDto current() {
        lock.lock();
        try {
            return buildDtoLocked();
        } finally {
            lock.unlock();
        }
    }

    /** 手动切换平台默认调用模式；校验配置归属与有效性后重绑路由、持久化并写审计。 */
    public LlmModeDto update(ConsoleRequestContext context, LlmModeRequest request) {
        if (request == null) {
            throw validation("body", "请求体不能为空");
        }
        String targetMode = requireMode(request.mode());
        String requestedId = blankToNull(request.platformModelConfigId());
        if (MODE_OPENAI_COMPATIBLE.equals(targetMode) && requestedId == null) {
            throw validation("platformModelConfigId", "openai-compatible 模式必须提供平台远端配置标识");
        }
        lock.lock();
        try {
            ModelConfigRecord selected = null;
            if (requestedId != null) {
                selected = configStore.find(requestedId)
                        .orElseThrow(() -> ConsoleRequestContext.notFound(RESOURCE_NAME, requestedId));
                context.requireSameTenant(selected.tenantId(), RESOURCE_NAME, requestedId);
                String invalidReason = remoteConfigInvalidReason(selected);
                if (invalidReason != null) {
                    throw validation("platformModelConfigId", invalidReason);
                }
            }
            String fromMode = currentMode;
            Instant now = Instant.now();
            if (MODE_OPENAI_COMPATIBLE.equals(targetMode)) {
                bindRemoteLocked(selected);
                currentMode = MODE_OPENAI_COMPATIBLE;
                platformModelConfigId = selected.configId();
            } else {
                restoreStubLocked();
                currentMode = MODE_STUB;
                platformModelConfigId = requestedId;
            }
            updatedAt = now;
            modeStore.save(new LlmModeState(currentMode, platformModelConfigId, now));
            gateway.cache().clearAll();
            Map<String, Object> detail = new LinkedHashMap<>();
            detail.put("action", ACTION_CHANGED);
            detail.put("fromMode", fromMode);
            detail.put("toMode", targetMode);
            detail.put("platformModelConfigId", platformModelConfigId == null ? "" : platformModelConfigId);
            context.audit(auditService, EXECUTION_ID, CONSOLE_AGENT_ID,
                    "控制台切换平台默认调用模式: " + fromMode + " -> " + targetMode, detail);
            return buildDtoLocked();
        } finally {
            lock.unlock();
        }
    }

    /** 判断指定配置是否为当前远端模式选中的平台远端配置。 */
    public boolean isRemoteModeFor(String configId) {
        lock.lock();
        try {
            return MODE_OPENAI_COMPATIBLE.equals(currentMode) && configId != null
                    && configId.equals(platformModelConfigId);
        } finally {
            lock.unlock();
        }
    }

    /**
     * 平台远端配置更新后重绑路由：若该配置仍为当前 openai-compatible 模式选中的配置，
     * 在锁内重建 platform-remote 后端与客户端、保持 6 个内置逻辑模型指向该后端、
     * 清空语义缓存并写审计。返回是否实际发生重绑。
     */
    public boolean rebindPlatformRemote(ConsoleRequestContext context, String configId) {
        lock.lock();
        try {
            if (!MODE_OPENAI_COMPATIBLE.equals(currentMode) || configId == null
                    || !configId.equals(platformModelConfigId)) {
                return false;
            }
            ModelConfigRecord record = configStore.find(configId).orElse(null);
            if (record == null || remoteConfigInvalidReason(record) != null) {
                return false;
            }
            captureBuiltinSnapshotsLocked();
            bindRemoteLocked(record);
            Instant now = Instant.now();
            updatedAt = now;
            try {
                modeStore.save(new LlmModeState(MODE_OPENAI_COMPATIBLE, configId, now));
            } catch (RuntimeException ex) {
                log.warn("平台远端配置重绑持久化模式失败: {}", ex.getMessage());
            }
            gateway.cache().clearAll();
            Map<String, Object> detail = new LinkedHashMap<>();
            detail.put("action", ACTION_REBOUND);
            detail.put("configId", configId);
            detail.put("provider", record.provider());
            detail.put("model", record.model());
            detail.put("platformModelConfigId", configId);
            context.audit(auditService, EXECUTION_ID, CONSOLE_AGENT_ID,
                    "控制台更新平台远端配置并重绑路由: " + record.name(), detail);
            return true;
        } finally {
            lock.unlock();
        }
    }

    /**
     * 当前平台远端配置失效时自动回退 stub：还原内置逻辑模型路由、注销 platform-remote 后端与客户端、
     * 清空语义缓存、持久化并写回退审计。返回是否实际发生回退。
     */
    public boolean fallbackToStub(ConsoleRequestContext context, String reason, String configId) {
        lock.lock();
        try {
            if (!MODE_OPENAI_COMPATIBLE.equals(currentMode)) {
                return false;
            }
            if (configId != null && !configId.equals(platformModelConfigId)) {
                return false;
            }
            String fromMode = currentMode;
            restoreStubLocked();
            currentMode = MODE_STUB;
            platformModelConfigId = null;
            Instant now = Instant.now();
            updatedAt = now;
            try {
                modeStore.save(new LlmModeState(MODE_STUB, null, now));
            } catch (RuntimeException ex) {
                log.warn("平台默认调用模式回退持久化失败: {}", ex.getMessage());
            }
            gateway.cache().clearAll();
            Map<String, Object> detail = new LinkedHashMap<>();
            detail.put("action", ACTION_FALLBACK);
            detail.put("reason", reason == null ? "" : reason);
            detail.put("configId", configId == null ? "" : configId);
            detail.put("fromMode", fromMode);
            detail.put("toMode", MODE_STUB);
            context.audit(auditService, EXECUTION_ID, CONSOLE_AGENT_ID,
                    "平台默认调用模式自动回退为 stub: " + reason, detail);
            return true;
        } finally {
            lock.unlock();
        }
    }

    // ------------------------------------------------------------------ 启动应用

    private void captureBuiltinSnapshotsLocked() {
        if (!builtinSnapshots.isEmpty()) {
            return;
        }
        for (String logicalModel : BUILTIN_LOGICAL_MODELS) {
            gateway.registry().logicalModel(logicalModel).ifPresent(definition -> {
                builtinSnapshots.put(logicalModel, definition);
            });
        }
    }

    private void applyFirstStartDefaultLocked() {
        String initialMode = normalizeMode(configuredDefaultMode);
        if (initialMode == null) {
            log.warn("harness.llm.mode 配置无效: {}，按 stub 处理", configuredDefaultMode);
            resetToStubBaselineLocked(null);
            return;
        }
        if (MODE_OPENAI_COMPATIBLE.equals(initialMode)) {
            log.warn("harness.llm.mode=openai-compatible 但无持久化平台远端配置，回退 stub");
            resetToStubBaselineLocked(null);
            return;
        }
        resetToStubBaselineLocked(null);
    }

    private void applyPersistedLocked(LlmModeState persisted) {
        String mode = normalizeMode(persisted.mode());
        String configId = blankToNull(persisted.platformModelConfigId());
        if (mode == null) {
            fallbackOnStartupLocked("INVALID_PERSISTED_MODE", configId, null,
                    "持久化模式无效: " + persisted.mode());
            return;
        }
        if (MODE_STUB.equals(mode)) {
            restoreStubLocked();
            gateway.cache().clearAll();
            currentMode = MODE_STUB;
            platformModelConfigId = configId != null && configStore.find(configId).isPresent() ? configId : null;
            updatedAt = persisted.updatedAt();
            return;
        }
        if (configId == null) {
            fallbackOnStartupLocked("PLATFORM_CONFIG_MISSING", null, null, "持久化设置缺少平台远端配置标识");
            return;
        }
        ModelConfigRecord record = configStore.find(configId).orElse(null);
        if (record == null) {
            fallbackOnStartupLocked("PLATFORM_CONFIG_NOT_FOUND", configId, null,
                    "平台远端配置不存在: " + configId);
            return;
        }
        String invalidReason = remoteConfigInvalidReason(record);
        if (invalidReason != null) {
            fallbackOnStartupLocked("PLATFORM_CONFIG_INVALID", configId, record.tenantId(), invalidReason);
            return;
        }
        bindRemoteLocked(record);
        gateway.cache().clearAll();
        currentMode = MODE_OPENAI_COMPATIBLE;
        platformModelConfigId = record.configId();
        updatedAt = persisted.updatedAt();
    }

    private void fallbackOnStartupLocked(String reason, String configId, String tenantId, String message) {
        log.warn("启动应用平台默认调用模式回退 stub: reason={} configId={} ({})", reason, configId, message);
        safeRestoreStubLocked();
        currentMode = MODE_STUB;
        platformModelConfigId = null;
        Instant now = Instant.now();
        updatedAt = now;
        safeClearCache();
        try {
            modeStore.save(new LlmModeState(MODE_STUB, null, now));
        } catch (RuntimeException ex) {
            log.warn("平台默认调用模式回退持久化失败: {}", ex.getMessage());
        }
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("action", ACTION_FALLBACK);
        detail.put("reason", reason == null ? "" : reason);
        detail.put("configId", configId == null ? "" : configId);
        detail.put("fromMode", MODE_OPENAI_COMPATIBLE);
        detail.put("toMode", MODE_STUB);
        try {
            auditService.appendSimple(EXECUTION_ID, tenantId, ConsoleRequestContext.DEFAULT_USER_ID,
                    CONSOLE_AGENT_ID, ConsoleRequestContext.CONSOLE_ACTION,
                    "平台默认调用模式启动回退为 stub: " + message, detail);
        } catch (RuntimeException ex) {
            log.warn("写入平台默认调用模式回退审计失败: {}", ex.getMessage());
        }
    }

    private void resetToStubBaselineLocked(Instant now) {
        safeRestoreStubLocked();
        currentMode = MODE_STUB;
        platformModelConfigId = null;
        updatedAt = now;
        safeClearCache();
    }

    // ------------------------------------------------------------------ 路由重绑

    private void bindRemoteLocked(ModelConfigRecord record) {
        String backendId = ModelRegistry.PLATFORM_REMOTE_BACKEND;
        ModelProvider provider = modelProvider(record.provider());
        if (provider == null) {
            throw validation("platformModelConfigId", "不支持的 Provider: " + record.provider());
        }
        ModelRegistry registry = gateway.registry();
        ResilientModelInvoker invoker = gateway.invoker();
        invoker.unregisterClient(backendId);
        registry.unregisterBackend(backendId);
        BackendEndpoint endpoint = new BackendEndpoint(backendId, provider, record.baseUrl(), record.model(),
                record.apiKey(), 0d, 0d);
        registry.registerBackend(endpoint);
        invoker.registerClient(backendId, new OpenAiCompatibleModelClient(
                new OpenAiCompatibleConfig(provider, record.baseUrl(), record.apiKey(), record.model(),
                        CLIENT_TIMEOUT)));
        for (LogicalModelDefinition snapshot : builtinSnapshots.values()) {
            LogicalModelDefinition rebound = LogicalModelDefinition.of(snapshot.logicalModel(), backendId);
            for (String scene : snapshot.sceneBackends().keySet()) {
                rebound = rebound.withScene(scene, backendId);
            }
            if (hasText(snapshot.fallbackBackendId())) {
                rebound = rebound.withFallbackBackend(backendId);
            }
            rebound = rebound.withSemanticCacheEnabled(snapshot.semanticCacheEnabled());
            registry.registerLogicalModel(rebound);
        }
    }

    private void restoreStubLocked() {
        ModelRegistry registry = gateway.registry();
        for (LogicalModelDefinition snapshot : builtinSnapshots.values()) {
            LogicalModelDefinition restored = LogicalModelDefinition.of(snapshot.logicalModel(),
                    snapshot.defaultBackendId());
            for (Map.Entry<String, String> scene : snapshot.sceneBackends().entrySet()) {
                restored = restored.withScene(scene.getKey(), scene.getValue());
            }
            if (hasText(snapshot.fallbackBackendId())) {
                restored = restored.withFallbackBackend(snapshot.fallbackBackendId());
            }
            restored = restored.withSemanticCacheEnabled(snapshot.semanticCacheEnabled());
            registry.registerLogicalModel(restored);
        }
        registry.unregisterBackend(ModelRegistry.PLATFORM_REMOTE_BACKEND);
        gateway.invoker().unregisterClient(ModelRegistry.PLATFORM_REMOTE_BACKEND);
    }

    private void safeRestoreStubLocked() {
        try {
            restoreStubLocked();
        } catch (RuntimeException ex) {
            log.warn("还原内置逻辑模型路由失败: {}", ex.getMessage());
        }
    }

    private void safeClearCache() {
        try {
            gateway.cache().clearAll();
        } catch (RuntimeException ex) {
            log.warn("清空语义缓存失败: {}", ex.getMessage());
        }
    }

    // ------------------------------------------------------------------ 内部辅助

    private LlmModeDto buildDtoLocked() {
        String id = platformModelConfigId;
        String name = null;
        if (id != null) {
            name = configStore.find(id).map(ModelConfigRecord::name).orElse(null);
        }
        return new LlmModeDto(currentMode, id, name, updatedAt);
    }

    private static String remoteConfigInvalidReason(ModelConfigRecord record) {
        if (record == null) {
            return "平台远端配置不存在";
        }
        if (!record.enabled()) {
            return "平台远端配置未启用";
        }
        String provider = record.provider();
        if (!hasText(provider)) {
            return "平台远端配置缺少 Provider";
        }
        String normalized = provider.trim().toLowerCase(Locale.ROOT);
        if (PROVIDER_LOCAL_STUB.equals(normalized)) {
            return "local-stub 配置不能作为平台远端模型";
        }
        if (modelProvider(normalized) == null) {
            return "不支持的 Provider: " + provider;
        }
        String baseUrl = record.baseUrl();
        if (!hasText(baseUrl)) {
            return "平台远端配置缺少 baseUrl";
        }
        String lower = baseUrl.trim().toLowerCase(Locale.ROOT);
        if (!lower.startsWith("http://") && !lower.startsWith("https://")) {
            return "平台远端 baseUrl 必须以 http:// 或 https:// 开头";
        }
        if (!hasText(record.model())) {
            return "平台远端配置缺少模型名称";
        }
        return null;
    }

    private static ModelProvider modelProvider(String provider) {
        if (!hasText(provider)) {
            return null;
        }
        return switch (provider.trim().toLowerCase(Locale.ROOT)) {
            case "deepseek", "openai-compatible" -> ModelProvider.DEEPSEEK;
            case "qwen" -> ModelProvider.QWEN;
            case "sglang-triton" -> ModelProvider.SGLANG_TRITON;
            default -> null;
        };
    }

    private static String normalizeMode(String raw) {
        if (raw == null) {
            return null;
        }
        String value = raw.trim().toLowerCase(Locale.ROOT);
        return MODE_STUB.equals(value) || MODE_OPENAI_COMPATIBLE.equals(value) ? value : null;
    }

    private static String requireMode(String raw) {
        String mode = normalizeMode(raw);
        if (mode == null) {
            throw validation("mode", "mode 必须为 stub 或 openai-compatible");
        }
        return mode;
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
}
