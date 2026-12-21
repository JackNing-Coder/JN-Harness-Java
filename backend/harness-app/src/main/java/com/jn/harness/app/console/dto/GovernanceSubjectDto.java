package com.jn.harness.app.console.dto;

import com.jn.harness.app.console.journal.SubjectSnapshot;
import com.jn.harness.governance.model.Subject;

import java.util.Set;

/** 判定主体只读视图：用户、Agent、租户、角色、链路、链深、权限、可用工具与预算。 */
public record GovernanceSubjectDto(
        String userId,
        String agentId,
        String tenantId,
        String role,
        String chainId,
        int depth,
        Set<String> permissions,
        Set<String> allowedTools,
        long budget) {

    public static GovernanceSubjectDto from(SubjectSnapshot snapshot) {
        if (snapshot == null) {
            return null;
        }
        return new GovernanceSubjectDto(snapshot.userId(), snapshot.agentId(), snapshot.tenantId(),
                snapshot.role() == null ? null : snapshot.role().name(), snapshot.chainId(), snapshot.depth(),
                snapshot.permissions(), snapshot.allowedTools(), snapshot.budget());
    }

    public static GovernanceSubjectDto from(Subject subject) {
        if (subject == null) {
            return null;
        }
        return new GovernanceSubjectDto(subject.userId(), subject.agentId(), subject.tenantId(),
                subject.role() == null ? null : subject.role().name(), subject.chainId(), subject.depth(),
                subject.permissions(), subject.allowedTools(), subject.budget());
    }
}
