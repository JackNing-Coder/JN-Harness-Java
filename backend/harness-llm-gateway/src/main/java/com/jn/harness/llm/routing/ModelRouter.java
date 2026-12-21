package com.jn.harness.llm.routing;

/** 逻辑模型路由器：按当前注册表解析默认后端，并按场景标识分流，未命中回退默认后端。 */
public class ModelRouter {

    private final ModelRegistry registry;

    public ModelRouter(ModelRegistry registry) {
        this.registry = registry;
    }

    public RoutingDecision route(String logicalModel, String scene) {
        LogicalModelDefinition definition = registry.requireLogicalModel(logicalModel);
        String backendId = definition.defaultBackendId();
        boolean sceneMatched = false;
        if (scene != null && !scene.isBlank()) {
            String sceneBackendId = definition.sceneBackends().get(scene);
            if (sceneBackendId != null && !sceneBackendId.isBlank()) {
                backendId = sceneBackendId;
                sceneMatched = true;
            }
        }
        BackendEndpoint backend = registry.requireBackend(backendId);
        BackendEndpoint fallback = null;
        String fallbackId = definition.fallbackBackendId();
        if (fallbackId != null && !fallbackId.isBlank() && !fallbackId.equals(backendId)) {
            fallback = registry.requireBackend(fallbackId);
        }
        return new RoutingDecision(logicalModel, scene, sceneMatched, backend, fallback);
    }
}
