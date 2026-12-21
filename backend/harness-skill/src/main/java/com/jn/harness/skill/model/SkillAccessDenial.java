package com.jn.harness.skill.model;

import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Set;

/** 技能访问被拦截记录：记录技能标识、业务域、拦截原因与缺失权限，便于诊断与审计。 */
public record SkillAccessDenial(String skillId, String domain, String reason, Set<String> missingPermissions) {

    public static final String REASON_CROSS_DOMAIN = "CROSS_DOMAIN";
    public static final String REASON_PERMISSION_DENIED = "PERMISSION_DENIED";
    public static final String REASON_NOT_IN_GRAYSCALE = "NOT_IN_GRAYSCALE";

    public SkillAccessDenial {
        skillId = skillId == null ? "" : skillId.trim();
        domain = domain == null ? "" : domain.trim();
        reason = reason == null || reason.isBlank() ? "DENIED" : reason.trim();
        missingPermissions = normalize(missingPermissions);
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
