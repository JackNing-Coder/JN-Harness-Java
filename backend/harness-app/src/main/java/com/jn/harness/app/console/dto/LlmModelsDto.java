package com.jn.harness.app.console.dto;

import java.util.List;

/** 模型注册视图：全部后端端点（apiKey 掩码）与逻辑模型定义（场景映射/回退/缓存开关）。 */
public record LlmModelsDto(List<LlmBackendDto> backends, List<LlmLogicalModelDto> logicalModels) {

    public LlmModelsDto {
        backends = backends == null ? List.of() : List.copyOf(backends);
        logicalModels = logicalModels == null ? List.of() : List.copyOf(logicalModels);
    }
}
