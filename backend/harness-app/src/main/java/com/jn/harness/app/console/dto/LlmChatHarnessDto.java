package com.jn.harness.app.console.dto;

/**
 * 网关执行元数据（响应中的 x_harness 字段）：实际路由后端、场景分流与降级/缓存命中信息、
 * 尝试次数、费用与语义缓存节省的 token。
 */
public record LlmChatHarnessDto(
        String logicalModel,
        String scene,
        String actualModel,
        String backendId,
        String provider,
        boolean sceneMatched,
        boolean degraded,
        boolean cacheHit,
        int attempts,
        double cost,
        Long savedTokens,
        String traceId) {
}
