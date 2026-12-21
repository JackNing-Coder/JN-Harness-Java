package com.jn.harness.app.console.dto;

import com.jn.harness.app.console.journal.ConsoleDecisionJournal.ContextSnapshot;

/** 判定上下文只读视图：变更窗口、污点、工单、配额与审批任务标识。 */
public record GovernanceContextDto(
        boolean changeWindowFrozen,
        boolean tainted,
        String ticketId,
        long quotaRemaining,
        String approvalTaskId,
        String declaredAction,
        String expectedToolFingerprint) {

    public static GovernanceContextDto from(ContextSnapshot snapshot) {
        if (snapshot == null) {
            return null;
        }
        return new GovernanceContextDto(snapshot.changeWindowFrozen(), snapshot.tainted(), snapshot.ticketId(),
                snapshot.quotaRemaining(), snapshot.approvalTaskId(), snapshot.declaredAction(),
                snapshot.expectedToolFingerprint());
    }
}
