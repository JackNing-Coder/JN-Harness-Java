package com.jn.harness.skill.model;

import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.error.HarnessException;

import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

/**
 * 技能访问上下文：租户、Agent、Agent 允许的业务域集合、主体权限集合与可选的显式指定技能集合。
 * 三级访问拦截依次基于显式指定 > 业务域匹配 > 权限校验生效。
 */
public record SkillAccessContext(
        String tenantId,
        String agentId,
        Set<String> allowedDomains,
        Set<String> permissions,
        Set<String> explicitSkillIds) {

    public SkillAccessContext {
        if (tenantId == null || tenantId.isBlank()) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "技能访问上下文缺少租户标识",
                    Map.<String, Object>of("field", "tenantId"));
        }
        tenantId = tenantId.trim();
        agentId = trimToNull(agentId);
        allowedDomains = normalize(allowedDomains);
        permissions = normalize(permissions);
        explicitSkillIds = normalize(explicitSkillIds);
    }

    public static SkillAccessContext of(String tenantId, String agentId,
                                        Set<String> allowedDomains, Set<String> permissions) {
        return new SkillAccessContext(tenantId, agentId, allowedDomains, permissions, Set.of());
    }

    public static Builder builder() {
        return new Builder();
    }

    public SkillAccessContext withExplicitSkills(Set<String> explicit) {
        return new SkillAccessContext(tenantId, agentId, allowedDomains, permissions, explicit);
    }

    public boolean hasPermission(String permission) {
        if (permission == null) {
            return false;
        }
        return permissions.contains("*") || permissions.contains(permission);
    }

    public Set<String> missingPermissions(SkillArtifact artifact) {
        if (artifact == null || artifact.requiredPermissions().isEmpty()) {
            return Set.of();
        }
        LinkedHashSet<String> missing = new LinkedHashSet<>();
        for (String required : artifact.requiredPermissions()) {
            if (!hasPermission(required)) {
                missing.add(required);
            }
        }
        return Collections.unmodifiableSet(missing);
    }

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private static Set<String> normalize(Set<String> raw) {
        if (raw == null || raw.isEmpty()) {
            return Set.of();
        }
        LinkedHashSet<String> set = new LinkedHashSet<>();
        for (String item : raw) {
            if (item != null && !item.isBlank()) {
                set.add(item.trim());
            }
        }
        return Collections.unmodifiableSet(set);
    }

    public static final class Builder {
        private String tenantId;
        private String agentId;
        private Set<String> allowedDomains = Set.of();
        private Set<String> permissions = Set.of();
        private Set<String> explicitSkillIds = Set.of();

        public Builder tenantId(String value) { this.tenantId = value; return this; }
        public Builder agentId(String value) { this.agentId = value; return this; }
        public Builder allowedDomains(Set<String> value) { this.allowedDomains = value; return this; }
        public Builder permissions(Set<String> value) { this.permissions = value; return this; }
        public Builder explicitSkillIds(Set<String> value) { this.explicitSkillIds = value; return this; }

        public SkillAccessContext build() {
            return new SkillAccessContext(tenantId, agentId, allowedDomains, permissions, explicitSkillIds);
        }
    }
}
