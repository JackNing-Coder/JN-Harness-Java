package com.jn.harness.skill.model;

import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.error.HarnessException;

import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

/**
 * 技能发布请求：skillId、名称、描述、业务域、可选版本（未指定时自动取下一版本）、内容与所需权限。
 */
public final class SkillPublishRequest {

    private final String skillId;
    private final String name;
    private final String description;
    private final String domain;
    private final int version;
    private final String content;
    private final Set<String> requiredPermissions;

    private SkillPublishRequest(Builder builder) {
        this.skillId = trimToNull(builder.skillId);
        this.name = trimToNull(builder.name);
        this.description = builder.description == null ? "" : builder.description.trim();
        this.domain = trimToNull(builder.domain);
        this.version = Math.max(0, builder.version);
        this.content = builder.content;
        this.requiredPermissions = normalize(builder.requiredPermissions);
    }

    public static Builder builder() {
        return new Builder();
    }

    public String skillId() { return skillId; }
    public String name() { return name; }
    public String description() { return description; }
    public String domain() { return domain; }
    /** 显式版本；0 表示由注册表自动分配下一版本。 */
    public int version() { return version; }
    public String content() { return content; }
    public Set<String> requiredPermissions() { return requiredPermissions; }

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
        private String skillId;
        private String name;
        private String description;
        private String domain;
        private int version;
        private String content;
        private Set<String> requiredPermissions = Set.of();

        public Builder skillId(String value) { this.skillId = value; return this; }
        public Builder name(String value) { this.name = value; return this; }
        public Builder description(String value) { this.description = value; return this; }
        public Builder domain(String value) { this.domain = value; return this; }
        public Builder version(int value) { this.version = value; return this; }
        public Builder content(String value) { this.content = value; return this; }
        public Builder requiredPermissions(Set<String> value) { this.requiredPermissions = value; return this; }

        public SkillPublishRequest build() {
            if (skillId == null || skillId.isBlank()) {
                throw new HarnessException(ErrorCode.VALIDATION_ERROR, "技能发布缺少技能标识",
                        Map.<String, Object>of("field", "skillId"));
            }
            if (name == null || name.isBlank()) {
                throw new HarnessException(ErrorCode.VALIDATION_ERROR, "技能发布缺少技能名称",
                        Map.<String, Object>of("field", "name"));
            }
            if (domain == null || domain.isBlank()) {
                throw new HarnessException(ErrorCode.VALIDATION_ERROR, "技能发布缺少业务域",
                        Map.<String, Object>of("field", "domain"));
            }
            if (content == null || content.isBlank()) {
                throw new HarnessException(ErrorCode.VALIDATION_ERROR, "技能发布缺少技能内容",
                        Map.<String, Object>of("field", "content"));
            }
            return new SkillPublishRequest(this);
        }
    }
}
