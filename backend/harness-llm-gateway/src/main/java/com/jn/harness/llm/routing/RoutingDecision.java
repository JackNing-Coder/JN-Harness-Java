package com.jn.harness.llm.routing;

/** 路由结果：命中的后端、是否命中场景分流规则及降级后端。 */
public record RoutingDecision(
        String logicalModel,
        String scene,
        boolean sceneMatched,
        BackendEndpoint backend,
        BackendEndpoint fallbackBackend) {
}
