package com.jn.harness.governance.model;

/**
 * 判定四要素之上下文：变更窗口、污点、工单、配额与审批任务标识。
 * declaredAction 仅用于审计对比，判定内核强制忽略模型自行声明的动作。
 */
public record DecisionContext(
        boolean changeWindowFrozen,
        boolean tainted,
        String ticketId,
        long quotaRemaining,
        String approvalTaskId,
        String declaredAction,
        String expectedToolFingerprint) {

    public static DecisionContext standard() {
        return new DecisionContext(false, false, null, 100_000, null, null, null);
    }

    public static DecisionContext standard(String declaredAction) {
        return new DecisionContext(false, false, null, 100_000, null, declaredAction, null);
    }

    public DecisionContext withDeclaredAction(String action) {
        return new DecisionContext(changeWindowFrozen, tainted, ticketId, quotaRemaining, approvalTaskId,
                action, expectedToolFingerprint);
    }

    public DecisionContext withFrozenWindow(boolean frozen) {
        return new DecisionContext(frozen, tainted, ticketId, quotaRemaining, approvalTaskId,
                declaredAction, expectedToolFingerprint);
    }

    public DecisionContext withTainted(boolean tainted) {
        return new DecisionContext(changeWindowFrozen, tainted, ticketId, quotaRemaining, approvalTaskId,
                declaredAction, expectedToolFingerprint);
    }

    public DecisionContext withTicket(String ticketId) {
        return new DecisionContext(changeWindowFrozen, tainted, ticketId, quotaRemaining, approvalTaskId,
                declaredAction, expectedToolFingerprint);
    }

    public DecisionContext withQuota(long quotaRemaining) {
        return new DecisionContext(changeWindowFrozen, tainted, ticketId, quotaRemaining, approvalTaskId,
                declaredAction, expectedToolFingerprint);
    }

    public DecisionContext withApprovalTask(String approvalTaskId) {
        return new DecisionContext(changeWindowFrozen, tainted, ticketId, quotaRemaining, approvalTaskId,
                declaredAction, expectedToolFingerprint);
    }

    public DecisionContext withExpectedFingerprint(String fingerprint) {
        return new DecisionContext(changeWindowFrozen, tainted, ticketId, quotaRemaining, approvalTaskId,
                declaredAction, fingerprint);
    }
}
