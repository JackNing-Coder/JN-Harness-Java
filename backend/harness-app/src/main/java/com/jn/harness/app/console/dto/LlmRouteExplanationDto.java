package com.jn.harness.app.console.dto;

import java.util.Map;

/** 场景路由解释结果：命中的主后端、是否命中场景分流规则与降级后端。 */
public record LlmRouteExplanationDto(
        String logicalModel,
        String scene,
        boolean sceneMatched,
        LlmBackendDto backend,
        LlmBackendDto fallbackBackend,
        Map<String, String> sceneBackends) {

    public LlmRouteExplanationDto {
        sceneBackends = sceneBackends == null ? Map.of() : Map.copyOf(sceneBackends);
    }
}
