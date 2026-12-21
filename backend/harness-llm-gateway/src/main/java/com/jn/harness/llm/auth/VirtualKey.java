package com.jn.harness.llm.auth;

import java.time.Instant;
import java.util.Set;

/** 租户虚拟 Key 映射：绑定租户与允许访问的逻辑模型集合。 */
public record VirtualKey(
        String keyId,
        String tenantId,
        String apiKey,
        Set<String> allowedLogicalModels,
        boolean enabled,
        Instant createdAt) {

    public VirtualKey {
        allowedLogicalModels = allowedLogicalModels == null ? Set.of() : Set.copyOf(allowedLogicalModels);
    }

    public boolean allowsLogicalModel(String logicalModel) {
        if (logicalModel == null) {
            return false;
        }
        return allowedLogicalModels.contains("*") || allowedLogicalModels.contains(logicalModel);
    }

    public VirtualKey withEnabled(boolean newEnabled) {
        return new VirtualKey(keyId, tenantId, apiKey, allowedLogicalModels, newEnabled, createdAt);
    }
}
