package com.jn.harness.app.console.journal;

import com.jn.harness.common.context.ActorRole;
import com.jn.harness.governance.model.Subject;

import java.util.Set;

/**
 * 判定主体只读快照：记录判定或凭据签发时的用户、Agent、租户、角色、链路与预算。
 * 用于判定日志回放与凭据核销时重建受众（aud = tenantId:agentId）。
 */
public record SubjectSnapshot(
        String userId,
        String agentId,
        String tenantId,
        ActorRole role,
        String chainId,
        int depth,
        Set<String> permissions,
        Set<String> allowedTools,
        long budget) {

    public SubjectSnapshot {
        permissions = permissions == null ? Set.of() : Set.copyOf(permissions);
        allowedTools = allowedTools == null ? Set.of("*") : Set.copyOf(allowedTools);
    }

    public static SubjectSnapshot from(Subject subject) {
        return new SubjectSnapshot(
                subject.userId(),
                subject.agentId(),
                subject.tenantId(),
                subject.role(),
                subject.chainId(),
                subject.depth(),
                subject.permissions(),
                subject.allowedTools(),
                subject.budget());
    }
}
