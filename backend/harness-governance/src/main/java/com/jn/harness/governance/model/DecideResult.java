package com.jn.harness.governance.model;

import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.governance.credential.IssuedCredential;

import java.util.List;

/** 判定结果：效应、推导动作、命中的环与规则、诊断依据、凭据与审批任务。 */
public record DecideResult(
        Effect effect,
        ToolAction derivedAction,
        RiskLevel riskLevel,
        String reason,
        String hitRing,
        String hitRuleId,
        String denyRuleId,
        List<String> ringTrace,
        IssuedCredential credential,
        String approvalTaskId,
        boolean visible,
        ErrorCode errorCode) {

    public DecideResult {
        ringTrace = ringTrace == null ? List.of() : List.copyOf(ringTrace);
    }

    public boolean allowed() {
        return effect == Effect.ALLOW;
    }

    public boolean denied() {
        return effect == Effect.DENY;
    }

    public boolean requiresApproval() {
        return effect == Effect.REQUIRE_APPROVAL;
    }
}
