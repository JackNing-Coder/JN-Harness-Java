package com.jn.harness.llm.routing;

import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.error.HarnessException;

import java.util.LinkedHashMap;
import java.util.Map;

/** 逻辑模型定义：默认后端、场景分流规则、降级后端与语义缓存开关。 */
public record LogicalModelDefinition(
        String logicalModel,
        String defaultBackendId,
        Map<String, String> sceneBackends,
        String fallbackBackendId,
        boolean semanticCacheEnabled) {

    public LogicalModelDefinition {
        if (logicalModel == null || logicalModel.isBlank()) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "逻辑模型名不能为空");
        }
        if (defaultBackendId == null || defaultBackendId.isBlank()) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "逻辑模型默认后端不能为空");
        }
        sceneBackends = sceneBackends == null ? Map.of() : Map.copyOf(sceneBackends);
    }

    public static LogicalModelDefinition of(String logicalModel, String defaultBackendId) {
        return new LogicalModelDefinition(logicalModel, defaultBackendId, Map.of(), null, false);
    }

    public LogicalModelDefinition withDefaultBackend(String backendId) {
        return new LogicalModelDefinition(logicalModel, backendId, sceneBackends, fallbackBackendId,
                semanticCacheEnabled);
    }

    public LogicalModelDefinition withScene(String scene, String backendId) {
        if (scene == null || scene.isBlank()) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "场景标识不能为空");
        }
        if (backendId == null || backendId.isBlank()) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "场景后端标识不能为空");
        }
        Map<String, String> updated = new LinkedHashMap<>(sceneBackends);
        updated.put(scene, backendId);
        return new LogicalModelDefinition(logicalModel, defaultBackendId, updated, fallbackBackendId,
                semanticCacheEnabled);
    }

    public LogicalModelDefinition withFallbackBackend(String backendId) {
        return new LogicalModelDefinition(logicalModel, defaultBackendId, sceneBackends, backendId,
                semanticCacheEnabled);
    }

    public LogicalModelDefinition withSemanticCacheEnabled(boolean enabled) {
        return new LogicalModelDefinition(logicalModel, defaultBackendId, sceneBackends, fallbackBackendId, enabled);
    }
}
