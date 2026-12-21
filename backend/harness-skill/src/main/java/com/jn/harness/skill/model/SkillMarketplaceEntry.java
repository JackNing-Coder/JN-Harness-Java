package com.jn.harness.skill.model;

import java.time.Instant;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Set;

/** 技能市场条目：返回已发布技能的版本、适用域、原子引用与启用状态（全量或灰度）。 */
public record SkillMarketplaceEntry(
        String skillId,
        String name,
        String description,
        String domain,
        int version,
        String refId,
        String contentHash,
        Set<String> requiredPermissions,
        boolean enabled,
        String enablementStatus,
        Set<String> enabledTenants,
        Set<String> enabledDomains,
        Instant publishedAt) {

    public static final String STATUS_FULL = "FULL";
    public static final String STATUS_GRAYSCALE = "GRAYSCALE";

    public SkillMarketplaceEntry {
        enablementStatus = enablementStatus == null || enablementStatus.isBlank()
                ? STATUS_FULL : enablementStatus.trim();
        requiredPermissions = normalize(requiredPermissions);
        enabledTenants = normalize(enabledTenants);
        enabledDomains = normalize(enabledDomains);
        publishedAt = publishedAt == null ? Instant.now() : publishedAt;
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
}
