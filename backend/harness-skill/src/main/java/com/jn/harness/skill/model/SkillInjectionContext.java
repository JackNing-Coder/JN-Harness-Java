package com.jn.harness.skill.model;

import java.time.Instant;
import java.util.List;

/** 执行前技能注入结果：可追加到系统提示词的技能描述片段、对应技能列表与快照代次。 */
public record SkillInjectionContext(
        String fragment,
        List<SkillArtifact> skills,
        long snapshotGeneration,
        Instant generatedAt) {

    public SkillInjectionContext {
        fragment = fragment == null ? "" : fragment;
        skills = skills == null ? List.of() : List.copyOf(skills);
        snapshotGeneration = Math.max(0L, snapshotGeneration);
        generatedAt = generatedAt == null ? Instant.now() : generatedAt;
    }

    public boolean hasSkills() {
        return !skills.isEmpty();
    }

    public boolean isEmpty() {
        return fragment.isBlank();
    }
}
