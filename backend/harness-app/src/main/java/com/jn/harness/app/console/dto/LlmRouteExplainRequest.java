package com.jn.harness.app.console.dto;

/** 场景路由解释请求：逻辑模型名 + 可选场景标识。 */
public record LlmRouteExplainRequest(String logicalModel, String scene) {
}
