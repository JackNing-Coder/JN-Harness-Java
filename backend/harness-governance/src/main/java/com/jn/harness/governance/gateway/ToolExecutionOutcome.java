package com.jn.harness.governance.gateway;

import com.jn.harness.governance.approval.ApprovalTask;
import com.jn.harness.governance.credential.CredentialClaims;
import com.jn.harness.governance.model.DecideResult;
import com.jn.harness.governance.model.Effect;

/** 经执行网关的调用结果：含判定结果、业务返回、下游上下文与审批/凭据核销信息。 */
public record ToolExecutionOutcome(
        Effect effect,
        DecideResult decision,
        Object result,
        DownstreamContext downstreamContext,
        ApprovalTask approvalTask,
        CredentialClaims claims,
        String approver,
        String approvalDecision) {
}
