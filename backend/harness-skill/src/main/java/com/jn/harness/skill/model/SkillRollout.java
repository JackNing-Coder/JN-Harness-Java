package com.jn.harness.skill.model;

import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Set;

/**
 * 技能灰度启用范围：可按租户集合与业务域集合收窄可见范围。
 * 某一维度为空集合表示该维度不限制；两个维度均非空时必须同时命中。
 */
public record SkillRollout(Set<String> tenantIds, Set<String> domains) {

    /** 全量启用：不限制租户与业务域。 */
    public static final SkillRollout ALL = new SkillRollout(Set.of(), Set.of());

    public SkillRollout {
        tenantIds = normalize(tenantIds);
        domains = normalize(domains);
    }

    public static SkillRollout of(Set<String> tenantIds, Set<String> domains) {
        return new SkillRollout(tenantIds, domains);
    }

    public boolean unrestricted() {
        return tenantIds.isEmpty() && domains.isEmpty();
    }

    public boolean matches(String tenantId, String domain) {
        boolean tenantOk = tenantIds.isEmpty() || (tenantId != null && tenantIds.contains(tenantId));
        boolean domainOk = domains.isEmpty() || (domain != null && domains.contains(domain));
        return tenantOk && domainOk;
    }

    public boolean matchesTenant(String tenantId) {
        return tenantIds.isEmpty() || (tenantId != null && tenantIds.contains(tenantId));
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
