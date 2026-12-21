package com.jn.harness.skill.tools;

import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.error.HarnessException;
import com.jn.harness.skill.model.SkillAccessContext;

import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

/**
 * 技能工具调用上下文：租户为必填，同时携带当前 Agent 允许的业务域、主体权限、
 * 显式指定技能集合与执行标识（用于读取执行钉住的技能快照）。
 */
public record SkillToolCall(
        String tenantId,
        String userId,
        String agentId,
        Set<String> allowedDomains,
        Set<String> permissions,
        Set<String> explicitSkillIds,
        String executionId,
        String traceId) {

    public SkillToolCall {
        if (tenantId == null || tenantId.isBlank()) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "技能工具调用缺少租户标识",
                    Map.<String, Object>of("field", "tenantId"));
        }
        tenantId = tenantId.trim();
        userId = trimToNull(userId);
        agentId = trimToNull(agentId);
        allowedDomains = normalize(allowedDomains);
        permissions = normalize(permissions);
        explicitSkillIds = normalize(explicitSkillIds);
        executionId = trimToNull(executionId);
        traceId = trimToNull(traceId);
    }

    public static Builder builder() {
        return new Builder();
    }

    /** 转换为技能访问上下文，复用同一套三级访问拦截逻辑。 */
    public SkillAccessContext toAccessContext() {
        return SkillAccessContext.builder()
                .tenantId(tenantId)
                .agentId(agentId)
                .allowedDomains(allowedDomains)
                .permissions(permissions)
                .explicitSkillIds(explicitSkillIds)
                .build();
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
        private String userId;
        private String agentId;
        private Set<String> allowedDomains = Set.of();
        private Set<String> permissions = Set.of();
        private Set<String> explicitSkillIds = Set.of();
        private String executionId;
        private String traceId;

        public Builder tenantId(String value) { this.tenantId = value; return this; }
        public Builder userId(String value) { this.userId = value; return this; }
        public Builder agentId(String value) { this.agentId = value; return this; }
        public Builder allowedDomains(Set<String> value) { this.allowedDomains = value; return this; }
        public Builder permissions(Set<String> value) { this.permissions = value; return this; }
        public Builder explicitSkillIds(Set<String> value) { this.explicitSkillIds = value; return this; }
        public Builder executionId(String value) { this.executionId = value; return this; }
        public Builder traceId(String value) { this.traceId = value; return this; }

        public SkillToolCall build() {
            return new SkillToolCall(tenantId, userId, agentId, allowedDomains, permissions,
                    explicitSkillIds, executionId, traceId);
        }
    }
}
