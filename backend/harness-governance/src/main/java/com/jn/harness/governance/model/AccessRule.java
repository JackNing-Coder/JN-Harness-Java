package com.jn.harness.governance.model;

import java.util.Set;

/**
 * 策略规则：按角色、风险等级、工具与链深匹配。
 * maxDepth 表示允许的最大链深（含）；minDepth 表示触发的最小链深（含）。
 */
public record AccessRule(
        String id,
        RuleEffect effect,
        Set<ActorRoleView> roles,
        Set<RiskLevel> riskLevels,
        Set<String> tools,
        Integer maxDepth,
        Integer minDepth) {

    public AccessRule {
        roles = roles == null ? Set.of() : Set.copyOf(roles);
        riskLevels = riskLevels == null ? Set.of() : Set.copyOf(riskLevels);
        tools = tools == null ? Set.of() : Set.copyOf(tools);
    }

    public boolean matches(Subject subject, RiskLevel risk, String toolId) {
        if (!roles.isEmpty() && !roles.contains(ActorRoleView.from(subject.role()))) {
            return false;
        }
        if (!riskLevels.isEmpty() && !riskLevels.contains(risk)) {
            return false;
        }
        if (!tools.isEmpty() && !tools.contains("*") && !tools.contains(toolId)) {
            return false;
        }
        if (maxDepth != null && subject.depth() > maxDepth) {
            return false;
        }
        if (minDepth != null && subject.depth() < minDepth) {
            return false;
        }
        return true;
    }

    /** JSON 策略包用的角色视图，避免直接依赖运行时枚举的序列化细节。 */
    public enum ActorRoleView {
        TENANT_USER,
        TENANT_ADMIN,
        PLATFORM_AUDITOR;

        public static ActorRoleView from(com.jn.harness.common.context.ActorRole role) {
            if (role == null) {
                return TENANT_USER;
            }
            return switch (role) {
                case TENANT_USER -> TENANT_USER;
                case TENANT_ADMIN -> TENANT_ADMIN;
                case PLATFORM_AUDITOR -> PLATFORM_AUDITOR;
            };
        }
    }
}
