package com.jn.harness.skill.model;

import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.error.HarnessException;
import com.jn.harness.common.util.HashUtils;

import java.time.Instant;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

/**
 * 技能不可变原子引用：记录技能标识、版本、业务域、权限要求、完整内容与内容哈希。
 * 引用由业务域、技能标识、版本与内容哈希共同确定，发布后不可变更，历史版本可按引用随时装载。
 */
public record SkillArtifact(
        String refId,
        String skillId,
        String name,
        String description,
        String domain,
        int version,
        String content,
        String contentHash,
        Set<String> requiredPermissions,
        Instant publishedAt) {

    public SkillArtifact {
        skillId = requireText(skillId, "skillId", "技能标识");
        name = requireText(name, "name", "技能名称");
        description = description == null ? "" : description.trim();
        domain = requireText(domain, "domain", "技能业务域");
        if (version < 1) {
            throw validation("version", "技能版本必须大于等于 1: " + skillId, "skillId", skillId);
        }
        content = requireText(content, "content", "技能内容");
        String computedHash = HashUtils.sha256Hex(content);
        if (contentHash != null && !contentHash.isBlank() && !computedHash.equalsIgnoreCase(contentHash.trim())) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "技能内容哈希与内容不匹配: " + skillId,
                    details("field", "contentHash", "skillId", skillId));
        }
        contentHash = computedHash;
        String expectedRef = refIdOf(domain, skillId, version, contentHash);
        if (refId != null && !refId.isBlank() && !expectedRef.equals(refId.trim())) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "技能原子引用与元数据不匹配: " + skillId,
                    details("field", "refId", "skillId", skillId));
        }
        refId = expectedRef;
        requiredPermissions = normalize(requiredPermissions);
        publishedAt = publishedAt == null ? Instant.now() : publishedAt;
    }

    /** 根据技能元数据与内容生成新的不可变原子引用。 */
    public static SkillArtifact create(String skillId, String name, String description, String domain,
                                       int version, String content, Set<String> requiredPermissions,
                                       Instant publishedAt) {
        return new SkillArtifact(null, skillId, name, description, domain, version, content,
                null, requiredPermissions, publishedAt);
    }

    public static String refIdOf(String domain, String skillId, int version, String contentHash) {
        return "skill://" + domain + "/" + skillId + "@v" + version + "#" + contentHash;
    }

    private static String requireText(String value, String field, String label) {
        if (value == null || value.isBlank()) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, label + "不能为空",
                    Map.<String, Object>of("field", field));
        }
        return value.trim();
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

    private static HarnessException validation(String field, String message, String key, String value) {
        return new HarnessException(ErrorCode.VALIDATION_ERROR, message,
                Map.<String, Object>of("field", field, key, value));
    }

    private static Map<String, Object> details(String key1, Object value1, String key2, Object value2) {
        java.util.LinkedHashMap<String, Object> map = new java.util.LinkedHashMap<>();
        map.put(key1, value1);
        if (key2 != null && value2 != null) {
            map.put(key2, value2);
        }
        return Collections.unmodifiableMap(map);
    }
}
