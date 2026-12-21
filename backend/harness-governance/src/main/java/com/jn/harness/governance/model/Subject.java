package com.jn.harness.governance.model;

import com.jn.harness.common.context.ActorRole;

import java.util.Set;

/** 判定四要素之主体：原始用户、Agent、租户、链路与链深、权限集合、任务预算。 */
public record Subject(
        String userId,
        String agentId,
        String tenantId,
        ActorRole role,
        String chainId,
        int depth,
        Set<String> permissions,
        Set<String> allowedTools,
        long budget) {

    public Subject {
        role = role == null ? ActorRole.TENANT_USER : role;
        chainId = chainId == null || chainId.isBlank() ? "chain-" + (agentId == null ? "root" : agentId) : chainId;
        permissions = permissions == null ? Set.of() : Set.copyOf(permissions);
        allowedTools = allowedTools == null ? Set.of("*") : Set.copyOf(allowedTools);
        budget = Math.max(0, budget);
    }

    public boolean hasPermission(String permission) {
        return permissions.contains("*") || permissions.contains(permission);
    }

    public boolean allowsTool(String toolId) {
        return allowedTools.contains("*") || allowedTools.contains(toolId);
    }
}
