package com.jn.harness.llm.routing;

import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.error.HarnessException;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/** 逻辑模型与后端注册表：支持运行时配置热更新，切换后端业务方零代码改造。 */
public class ModelRegistry {

    /** 控制台用户自定义模型的后端标识前缀。 */
    public static final String CONSOLE_USER_BACKEND_PREFIX = "console-user-";
    /** 平台默认调用模式（openai-compatible）使用的固定后端标识。 */
    public static final String PLATFORM_REMOTE_BACKEND = "platform-remote";
    /** 控制台用户自定义逻辑模型的前缀（custom:<tenantId>:<configId>）。 */
    public static final String CUSTOM_LOGICAL_MODEL_PREFIX = "custom:";

    private final Map<String, BackendEndpoint> backends = new ConcurrentHashMap<>();
    private final Map<String, LogicalModelDefinition> logicalModels = new ConcurrentHashMap<>();

    public void registerBackend(BackendEndpoint endpoint) {
        if (endpoint == null) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "后端端点不能为空");
        }
        backends.put(endpoint.backendId(), endpoint);
    }

    public void registerLogicalModel(LogicalModelDefinition definition) {
        if (definition == null) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "逻辑模型定义不能为空");
        }
        requireBackend(definition.defaultBackendId());
        definition.sceneBackends().values().forEach(this::requireBackend);
        if (definition.fallbackBackendId() != null && !definition.fallbackBackendId().isBlank()) {
            requireBackend(definition.fallbackBackendId());
        }
        logicalModels.put(definition.logicalModel(), definition);
    }

    public Optional<BackendEndpoint> backend(String backendId) {
        return backendId == null ? Optional.empty() : Optional.ofNullable(backends.get(backendId));
    }

    public Optional<LogicalModelDefinition> logicalModel(String logicalModel) {
        return logicalModel == null ? Optional.empty() : Optional.ofNullable(logicalModels.get(logicalModel));
    }

    public BackendEndpoint requireBackend(String backendId) {
        return backend(backendId)
                .orElseThrow(() -> new HarnessException(ErrorCode.VALIDATION_ERROR, "后端未注册: " + backendId));
    }

    public LogicalModelDefinition requireLogicalModel(String logicalModel) {
        return logicalModel(logicalModel)
                .orElseThrow(() -> new HarnessException(ErrorCode.NOT_FOUND, "未知的逻辑模型: " + logicalModel));
    }

    /** 运行时切换逻辑模型默认后端（热更新）。 */
    public LogicalModelDefinition updateDefaultBackend(String logicalModel, String newBackendId) {
        if (newBackendId == null || newBackendId.isBlank()) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "新后端标识不能为空");
        }
        requireBackend(newBackendId);
        return logicalModels.compute(logicalModel, (name, current) -> {
            if (current == null) {
                throw new HarnessException(ErrorCode.NOT_FOUND, "未知的逻辑模型: " + logicalModel);
            }
            return current.withDefaultBackend(newBackendId);
        });
    }

    /** 运行时新增或覆盖逻辑模型的场景分流后端（热更新）。 */
    public LogicalModelDefinition updateSceneBackend(String logicalModel, String scene, String backendId) {
        if (backendId == null || backendId.isBlank()) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "场景后端标识不能为空");
        }
        requireBackend(backendId);
        return logicalModels.compute(logicalModel, (name, current) -> {
            if (current == null) {
                throw new HarnessException(ErrorCode.NOT_FOUND, "未知的逻辑模型: " + logicalModel);
            }
            return current.withScene(scene, backendId);
        });
    }

    /** 注销运行时注册的后端端点；仅允许 console-user-* 与 platform-remote，内置后端不可注销。 */
    public boolean unregisterBackend(String backendId) {
        if (backendId == null || backendId.isBlank() || !isRemovableBackend(backendId)) {
            return false;
        }
        return backends.remove(backendId) != null;
    }

    /** 注销运行时注册的自定义逻辑模型；仅允许 custom: 前缀，内置逻辑模型不可注销。 */
    public boolean unregisterLogicalModel(String logicalModel) {
        if (logicalModel == null || logicalModel.isBlank()
                || !logicalModel.startsWith(CUSTOM_LOGICAL_MODEL_PREFIX)) {
            return false;
        }
        return logicalModels.remove(logicalModel) != null;
    }

    private static boolean isRemovableBackend(String backendId) {
        return backendId.startsWith(CONSOLE_USER_BACKEND_PREFIX) || PLATFORM_REMOTE_BACKEND.equals(backendId);
    }

    public List<BackendEndpoint> backends() {
        return List.copyOf(backends.values());
    }

    public List<LogicalModelDefinition> logicalModels() {
        return List.copyOf(logicalModels.values());
    }
}
