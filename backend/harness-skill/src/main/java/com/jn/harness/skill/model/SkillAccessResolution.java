package com.jn.harness.skill.model;

import java.util.List;

/** 技能访问判定结果：访问模式、对当前执行可见的技能列表、被拦截记录与所使用快照代次。 */
public record SkillAccessResolution(
        String tenantId,
        String agentId,
        String mode,
        List<SkillArtifact> skills,
        List<SkillAccessDenial> denied,
        long snapshotGeneration) {

    public static final String MODE_EXPLICIT = "EXPLICIT";
    public static final String MODE_DOMAIN = "DOMAIN";

    public SkillAccessResolution {
        mode = mode == null || mode.isBlank() ? MODE_DOMAIN : mode;
        skills = skills == null ? List.of() : List.copyOf(skills);
        denied = denied == null ? List.of() : List.copyOf(denied);
        snapshotGeneration = Math.max(0L, snapshotGeneration);
    }

    public List<String> skillIds() {
        return skills.stream().map(SkillArtifact::skillId).toList();
    }

    public List<String> deniedSkillIds() {
        return denied.stream().map(SkillAccessDenial::skillId).toList();
    }
}
