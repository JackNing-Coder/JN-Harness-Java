package com.jn.harness.app.console.dto;

import com.jn.harness.llm.routing.LogicalModelDefinition;

import java.util.Map;
import java.util.TreeMap;

/** 逻辑模型定义：默认后端、场景分流映射、降级后端与语义缓存开关。 */
public record LlmLogicalModelDto(
        String logicalModel,
        String defaultBackendId,
        Map<String, String> sceneBackends,
        String fallbackBackendId,
        boolean semanticCacheEnabled) {

    public LlmLogicalModelDto {
        sceneBackends = sceneBackends == null ? Map.of() : Map.copyOf(sceneBackends);
    }

    public static LlmLogicalModelDto from(LogicalModelDefinition definition) {
        if (definition == null) {
            return null;
        }
        return new LlmLogicalModelDto(
                definition.logicalModel(),
                definition.defaultBackendId(),
                sortedScenes(definition.sceneBackends()),
                definition.fallbackBackendId(),
                definition.semanticCacheEnabled());
    }

    /** 场景映射按场景名排序后返回，保持接口输出稳定。 */
    public static Map<String, String> sortedScenes(Map<String, String> sceneBackends) {
        if (sceneBackends == null || sceneBackends.isEmpty()) {
            return Map.of();
        }
        return Map.copyOf(new TreeMap<>(sceneBackends));
    }
}
