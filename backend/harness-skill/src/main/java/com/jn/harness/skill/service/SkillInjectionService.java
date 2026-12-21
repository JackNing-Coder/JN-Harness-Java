package com.jn.harness.skill.service;

import com.jn.harness.skill.model.SkillAccessContext;
import com.jn.harness.skill.model.SkillAccessResolution;
import com.jn.harness.skill.model.SkillArtifact;
import com.jn.harness.skill.model.SkillInjectionContext;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/**
 * 执行前技能注入服务：将当前执行可见技能的描述拼装为可追加到系统提示词的片段，
 * 仅暴露技能标识、版本、名称、描述与业务域，完整内容需经 read_skill 按需读取。
 */
public class SkillInjectionService {

    public static final String HEADER = "【可用技能】";
    public static final String USAGE_HINT = "可通过 read_skill 读取技能完整内容，或通过 search_skill 按关键词检索。";
    public static final int DEFAULT_MAX_CHARS = 1600;

    private final SkillAccessService accessService;
    private final int maxChars;
    private final Clock clock;

    public SkillInjectionService(SkillAccessService accessService) {
        this(accessService, DEFAULT_MAX_CHARS, Clock.systemUTC());
    }

    public SkillInjectionService(SkillAccessService accessService, int maxChars, Clock clock) {
        if (accessService == null) {
            throw new IllegalArgumentException("技能注入服务缺少技能访问服务");
        }
        this.accessService = accessService;
        this.maxChars = maxChars <= 0 ? DEFAULT_MAX_CHARS : maxChars;
        this.clock = clock == null ? Clock.systemUTC() : clock;
    }

    public SkillAccessService accessService() {
        return accessService;
    }

    public int maxChars() {
        return maxChars;
    }

    public SkillInjectionContext compose(SkillAccessContext context) {
        return compose(context, null);
    }

    /** 基于执行钉住快照（未钉住时取当前快照）组合技能注入片段；无可见技能时返回空片段。 */
    public SkillInjectionContext compose(SkillAccessContext context, String executionId) {
        SkillAccessResolution resolution = accessService.resolve(context, executionId);
        Instant generatedAt = Instant.now(clock);
        if (resolution.skills().isEmpty()) {
            return new SkillInjectionContext("", List.of(), resolution.snapshotGeneration(), generatedAt);
        }
        StringBuilder builder = new StringBuilder(HEADER).append('\n').append(USAGE_HINT);
        List<SkillArtifact> injected = new ArrayList<>();
        for (SkillArtifact artifact : resolution.skills()) {
            String line = line(artifact);
            int before = builder.length();
            boolean complete = appendLine(builder, line, maxChars);
            if (builder.length() > before) {
                injected.add(artifact);
            }
            if (!complete) {
                break;
            }
        }
        if (injected.isEmpty()) {
            return new SkillInjectionContext("", List.of(), resolution.snapshotGeneration(), generatedAt);
        }
        return new SkillInjectionContext(builder.toString(), injected, resolution.snapshotGeneration(), generatedAt);
    }

    private static String line(SkillArtifact artifact) {
        StringBuilder line = new StringBuilder();
        line.append("- [").append(artifact.skillId()).append("@v").append(artifact.version()).append("] ")
                .append(artifact.name());
        if (artifact.description() != null && !artifact.description().isBlank()) {
            line.append("：").append(artifact.description());
        }
        line.append("（业务域: ").append(artifact.domain()).append("）");
        return line.toString();
    }

    /** 在字符预算内追加一行，返回是否完整追加（预算耗尽返回 false）。 */
    private static boolean appendLine(StringBuilder builder, String line, int limit) {
        if (builder.length() >= limit) {
            return false;
        }
        int remaining = limit - builder.length() - 1;
        if (remaining <= 0) {
            return false;
        }
        String content = line.length() <= remaining ? line : line.substring(0, remaining);
        builder.append('\n').append(content);
        return content.length() == line.length();
    }
}
