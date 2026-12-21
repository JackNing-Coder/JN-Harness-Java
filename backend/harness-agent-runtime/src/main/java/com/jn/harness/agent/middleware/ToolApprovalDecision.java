package com.jn.harness.agent.middleware;

/** 工具审批拦截决策：APPROVED 时中间件重入网关并执行真实工具，其余决策返回结构化失败观察。 */
public record ToolApprovalDecision(Action action, String approver, String reason) {

    public enum Action {
        APPROVED,
        REJECTED,
        TIMEOUT,
        INTERRUPTED
    }

    public static ToolApprovalDecision approved(String approver) {
        return new ToolApprovalDecision(Action.APPROVED, approver, "人工审批通过");
    }

    public static ToolApprovalDecision rejected(String approver, String reason) {
        return new ToolApprovalDecision(Action.REJECTED, approver,
                reason == null ? "人工审批被拒绝" : reason);
    }

    public static ToolApprovalDecision timeout(String reason) {
        return new ToolApprovalDecision(Action.TIMEOUT, null,
                reason == null ? "人工审批等待超时" : reason);
    }

    public static ToolApprovalDecision interrupted(String reason) {
        return new ToolApprovalDecision(Action.INTERRUPTED, null,
                reason == null ? "执行被人工中断" : reason);
    }
}
